package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalRoster
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.gossip.hostedOverlay
import us.tractat.kuilt.identity.DeviceProofGate
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.ProofNonces
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.withoutJobOrHandler
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.WIRE_BASE64
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock

/**
 * [LinkAdmission.keyed] end to end (#3781): a [hostedOverlay] hub on `testApplication`, attesting
 * each upgrade with [KtorDeviceProof.principal], and spokes that are [KtorMeshClientLoom]s proving
 * their keys through a [DeviceProofDialer] weft. The unit rows over in-memory links are
 * `KeyedLinkAdmissionTest`; this one runs the real upgrade, the real proof and the real accept pump.
 *
 * Both devices hold a valid pass from the hub, so each upgrade is attested with its own key and
 * `newcomer` is never asked. Ada dials under a [KeyedPeerId] of her own key. Mallory then dials
 * under Ada's id with a nonce made to win the hub's duplicate-link tiebreak
 * ([controlUnderAcceptAllTheSameDialTakesAdasIdAndHerTraffic] proves it wins).
 *
 * Every admission decision is recorded, so each arm can see that Mallory's link reached the policy
 * attested as Mallory's key: the refusal is the keyed check, not a proof that never arrived.
 */
class KeyedHostedOverlayTest {

    @Test
    fun aProvenKeysDialJoinsAndAnotherKeysDialUnderItsIdIsRefused() =
        testApplication {
            val rig = Rig.create(this, LinkAdmission.keyed())
            try {
                val ada = rig.dialAsAda()
                val adaRoster = rig.awaitAdaOnTheRoster()
                rig.dialAsMallory()
                val malloryDecision = withTimeout(TIMEOUT_MS) { rig.malloryDecided.await() }

                // Read before the send below, so a displaced Ada shows as a roster change, not a hang.
                val peersAfter = rig.hub.peers.value
                val rosterAfter = rig.roster.attestedPrincipals.value
                val adaGot = rig.sendToAdasId(ada)

                assertAll(
                    { assertEquals(Principal(rig.adaKey.value), adaRoster[rig.adaId], "Ada's proven key is her link's principal") },
                    { assertEquals(Principal(rig.malloryKey.value), malloryDecision.principal, "rig: Mallory's link reached the policy attested as her own key") },
                    { assertEquals(rig.adaId, malloryDecision.remoteId, "rig: Mallory's link announced Ada's id") },
                    { assertEquals(false, malloryDecision.admitted, "the keyed policy refuses an id under another key") },
                    { assertEquals(setOf(HUB_ID, rig.adaId), peersAfter, "Mallory never joins the hub") },
                    { assertEquals(mapOf(rig.adaId to Principal(rig.adaKey.value)), rosterAfter, "Ada's id stays her key's") },
                    { assertContentEquals(PAYLOAD, adaGot, "Ada's link survives and keeps her traffic") },
                    { assertEquals(emptyList<DidKey>(), rig.newcomers, "rig: both devices held a valid pass") },
                )
                rig.assertNoneEscaped()
            } finally {
                rig.close()
            }
        }

    /**
     * The control for [aProvenKeysDialJoinsAndAnotherKeysDialUnderItsIdIsRefused]: the same hub
     * under [LinkAdmission.AcceptAll], the same dials and the same nonces. Mallory's link takes Ada's
     * id and the traffic sent to it, so the refusal above is the keyed check, not Mallory losing the
     * tiebreak.
     */
    @Test
    fun controlUnderAcceptAllTheSameDialTakesAdasIdAndHerTraffic() =
        testApplication {
            val rig = Rig.create(this, LinkAdmission.AcceptAll)
            try {
                rig.dialAsAda()
                rig.awaitAdaOnTheRoster()
                val mallory = withTimeout(TIMEOUT_MS) { rig.dialAsMallory().await() }
                val malloryDecision = withTimeout(TIMEOUT_MS) { rig.malloryDecided.await() }
                val rosterAfter = withTimeout(TIMEOUT_MS) {
                    rig.roster.attestedPrincipals.first { it[rig.adaId] == Principal(rig.malloryKey.value) }
                }
                val malloryGot = rig.sendToAdasId(mallory)

                assertAll(
                    { assertEquals(true, malloryDecision.admitted, "rig: accept-all admits Mallory's link") },
                    { assertEquals(Principal(rig.malloryKey.value), rosterAfter[rig.adaId], "Mallory's link holds Ada's id") },
                    { assertContentEquals(PAYLOAD, malloryGot, "Mallory's link takes the traffic sent to Ada's id") },
                )
                rig.assertNoneEscaped()
            } finally {
                rig.close()
            }
        }

    /** One admission decision: the principal a link was attested as, the id it announced, the verdict. */
    private data class Decision(val principal: Principal?, val remoteId: PeerId, val admitted: Boolean)

    /**
     * A hub with a gate over its own key store, two devices holding its pass, and a spoke loom per
     * device. Ada's spoke loses the duplicate-link tiebreak and Mallory's wins it, whatever the hub
     * draws, because the canonical link nonce leads with the lower of the two ends' nonces.
     */
    private class Rig(
        private val builder: ApplicationTestBuilder,
        private val scope: RealThreadTestScope,
        private val dials: CoroutineScope,
        private val dispatcher: CoroutineDispatcher,
        private val serverKey: DidKey,
        private val ada: InMemoryDeviceKeyStore,
        private val mallory: InMemoryDeviceKeyStore,
        val adaKey: DidKey,
        val malloryKey: DidKey,
        val hub: Seam,
        val malloryDecided: CompletableDeferred<Decision>,
        val newcomers: MutableList<DidKey>,
    ) {
        val adaId: PeerId = KeyedPeerId(adaKey, "tab-1").peerId
        val roster: PrincipalRoster = assertIs<PrincipalRoster>(hub, "the hosted overlay exposes the hub's roster")

        /** Ada dials under her own keyed id; answers her spoke seam once the hub has answered. */
        suspend fun dialAsAda(): Seam = withTimeout(TIMEOUT_MS) { weave(spoke(ada, LOSES_DEDUP)) }

        /** Mallory dials under Ada's id, in the background: under the keyed policy the hub never answers her. */
        fun dialAsMallory() = dials.async { weave(spoke(mallory, WINS_DEDUP)) }

        suspend fun awaitAdaOnTheRoster(): Map<PeerId, Principal> =
            withTimeout(TIMEOUT_MS) { roster.attestedPrincipals.first { adaId in it } }

        /**
         * Send [PAYLOAD] from the hub to Ada's id, and what [spoke] received of it, or `null` if it
         * did not arrive in time. Other frames, such as the overlay's own, are skipped.
         */
        suspend fun sendToAdasId(spoke: Seam): ByteArray? {
            val received = dials.async {
                withTimeoutOrNull(RECEIVE_MS) {
                    spoke.incoming.first { it.toByteArray().contentEquals(PAYLOAD) }
                }
            }
            hub.sendTo(adaId, PAYLOAD)
            return received.await()?.let(Swatch::toByteArray)
        }

        fun close() {
            dials.cancel()
            scope.cancel()
        }

        fun assertNoneEscaped() = scope.assertNoneEscaped()

        private suspend fun weave(loom: KtorMeshClientLoom): Seam =
            loom.weave(Rendezvous.Existing(WebSocketAdvertisement(url = HUB_URL, serverPeerId = HUB_ID, sessionName = "spoke")))

        private fun spoke(device: InMemoryDeviceKeyStore, nonces: Random): KtorMeshClientLoom {
            val http = builder.createClient { install(ClientWebSockets) }
            val dialer = DeviceProofDialer(device, serverKey, ROOM) { fetchNonce(http) }
            return KtorMeshClientLoom(
                httpClient = http,
                dispatcher = dispatcher,
                selfPeerId = adaId,
                random = nonces,
                weft = { dialer.dialContext(HUB_URL) },
            )
        }

        private suspend fun fetchNonce(http: HttpClient): ByteArray =
            WIRE_BASE64.decode(http.get(KtorDeviceProof.NONCE_PATH).bodyAsText())

        companion object {
            suspend fun create(builder: ApplicationTestBuilder, policy: LinkAdmission): Rig {
                val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
                val server = InMemoryDeviceKeyStore()
                val serverKey = server.deviceKey().id
                val gate = DeviceProofGate(server, RevocationList.inMemory(), PersonaCache.inMemory(bound = 1), setOf(AUDIENCE), ProofNonces.create(), ROOM)
                val now = Clock.System.now().toEpochMilliseconds()
                suspend fun holdingAPass() = InMemoryDeviceKeyStore().also { device ->
                    device.keepGrant(
                        Grant.issue(server.deviceKey(), device.deviceKey().id, GrantScope.AnyRoomOfIssuer, issuedAt = now, notAfter = Grant.NO_EXPIRY),
                    )
                }
                val ada = holdingAPass()
                val mallory = holdingAPass()
                val malloryKey = mallory.deviceKey().id
                val malloryDecided = CompletableDeferred<Decision>()
                val recording = LinkAdmission { principal, remoteId ->
                    policy.admit(principal, remoteId).also { admitted ->
                        if (principal == Principal(malloryKey.value)) malloryDecided.complete(Decision(principal, remoteId, admitted))
                    }
                }
                val newcomers = mutableListOf<DidKey>()
                val source = KtorConnectionSource(
                    builder.application,
                    HUB_PATH,
                    principalExtractor = KtorDeviceProof.principal(gate, { newcomers += it; false }),
                )
                builder.application.routing { deviceProofNonce(gate) }
                val scope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
                val hub = scope.hostedOverlay(HUB_ID, source, dispatcher, Random(1L), { Clock.System.now() }, admission = recording)
                return Rig(
                    // Safe (#4423): only async runs on the second scope, and an async keeps its throw in its Deferred.
                    builder, scope, CoroutineScope(currentCoroutineContext() + SupervisorJob()), dispatcher, serverKey,
                    ada, mallory, ada.deviceKey().id, malloryKey, hub, malloryDecided, newcomers,
                )
            }
        }
    }

    /** A [Random] whose every bit is the sign of [word], so every nonce it draws is one constant. */
    private class ConstantRandom(private val word: Int) : Random() {
        override fun nextBits(bitCount: Int): Int = if (bitCount == 0) 0 else word ushr (32 - bitCount)
    }

    private companion object {
        const val ROOM = "board-1"
        const val AUDIENCE = "http://localhost"
        const val HUB_PATH = "/hub"
        const val HUB_URL = "ws://localhost$HUB_PATH"
        const val TIMEOUT_MS = 5_000L
        const val RECEIVE_MS = 2_000L
        val HUB_ID = PeerId("hub")
        val PAYLOAD = byteArrayOf(9, 8, 7)

        /** All-zero nonces: the lowest possible, so this spoke's link wins the hub's dedup tiebreak. */
        val WINS_DEDUP: Random get() = ConstantRandom(0)

        /** All-ones nonces: the highest possible, so this spoke's link loses the tiebreak. */
        val LOSES_DEDUP: Random get() = ConstantRandom(-1)
    }
}
