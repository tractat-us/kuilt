@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import us.tractat.kuilt.core.ChosenHostId
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// not wire vectors: frames of builds from before the floor, which this one refuses

/**
 * A joiner too old to read a chosen id, refused by a room hosted as one, is told so and fails at once
 * rather than waiting out its admit deadline (#3954, 5b).
 *
 * The old joiner here is this build's room over a plain [NamedMux], whose link never says it reads a
 * room's id, exactly as no client older than hub protocol 16 can. What it does with the refusal is
 * what every released joiner from `v0.7.1` on does; only `v0.7.0` ignores it and waits out its
 * deadline. That an old one can also *decode* it is pinned against the `v0.7.8` field set, which
 * `v0.7.7` shares, in [theRefusalDecodesUnderTheOldestFieldSet].
 */
class OldJoinerRefusalTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    private suspend fun TestScope.factory(
        loom: us.tractat.kuilt.core.Loom,
        device: Int,
        actAs: suspend (DeviceKeyStore) -> ActAs = { ActAs.Device },
    ): SeamRoomFactory {
        val store = fakeKeyStore(device)
        val acting = actAs(store)
        return SeamRoomFactory(
            loom,
            backgroundScope,
            clock,
            store,
            actAs = { acting },
            deviceId = { "device-$device" },
            admitTimeout = ADMIT_TIMEOUT,
        )
    }

    /** A freshly minted persona of [store]'s device, so a room it hosts presents a chosen id. */
    private suspend fun persona(store: DeviceKeyStore): ActAs.Persona {
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        return ActAs.Persona(personas.mint(Random(7)), personas)
    }

    /**
     * The old joiner's link carries two rooms: one hosted as the server's own id, which admits it, and
     * one hosted as a chosen id, which refuses it. The refused join ends `Rejected(ProtocolMismatch)`
     * well inside its admit deadline, and the other room keeps it, over the same link.
     */
    @Test
    fun anOldJoinerFailsAtOnceAndKeepsItsOtherRoom() = runTest {
        val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test context" }
        val fabric = InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0L))
        val hosting = factory(fabric.serverLoom, device = 0)
        val lobby = hosting.host(Pattern(LOBBY), admission = open)
        val tableSeam = fabric.serverLoom.weave(Rendezvous.New(Pattern(TABLE), OldJoinerRefusal.hostAs(CHOSEN)))
        val table = hosting.adopt(tableSeam, AdoptRole.Host(open))
        val link = fabric.clientSeam(PeerId("ada"), Random(1L))
        val mux = NamedMux(link, backgroundScope)
        val joining = factory(fabric.serverLoom, device = 1)

        val inLobby = joining.adopt(mux.channel(LOBBY), AdoptRole.Joiner)
        lobby.roster.first { it.size == 1 }
        val askedAt = testScheduler.currentTime
        val atTable = joining.adopt(mux.channel(TABLE), AdoptRole.Joiner)
        val failed = atTable.events.first { it is MembershipEvent.AdmissionFailed } as MembershipEvent.AdmissionFailed
        val waited = (testScheduler.currentTime - askedAt).milliseconds

        assertAll(
            { assertEquals(CHOSEN, tableSeam.selfId, "rig: the table is hosted as the chosen id") },
            {
                val reason = assertIs<AdmissionFailure.Rejected>(failed.reason, "refused, not timed out")
                assertEquals(RejectCode.ProtocolMismatch, reason.code)
            },
            { assertTrue(waited < ADMIT_TIMEOUT, "failed after $waited, inside the $ADMIT_TIMEOUT admit deadline") },
            { assertEquals(emptySet(), table.roster.value, "the table admitted nobody") },
            { assertEquals(1, lobby.roster.value.size, "the lobby still has the joiner") },
            { assertEquals(SeamState.Woven, link.state.value, "over a link that is still up") },
        )
        inLobby.leave()
        lobby.leave()
        table.leave()
    }

    /**
     * A room a persona hosts through the factory ([SeamRoomFactory.host]) presents the persona's
     * derived id, so it refuses an old joiner, and the factory makes it say so: the joiner ends
     * `Rejected(ProtocolMismatch)` inside its admit deadline. Told nothing, it would time out instead.
     */
    @Test
    fun aRoomAPersonaHostsThroughTheFactoryRefusesAnOldJoinerAtOnce() = runTest {
        val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test context" }
        val fabric = InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0L))
        lateinit var hostAs: ActAs.Persona
        val hosting = factory(fabric.serverLoom, device = 0) { store -> persona(store).also { hostAs = it } }
        val table = hosting.host(Pattern(TABLE), admission = open)
        val mux = NamedMux(fabric.clientSeam(PeerId("ada"), Random(1L)), backgroundScope)
        val joining = factory(fabric.serverLoom, device = 1)

        val askedAt = testScheduler.currentTime
        val atTable = joining.adopt(mux.channel(TABLE), AdoptRole.Joiner)
        val failed = atTable.events.first { it is MembershipEvent.AdmissionFailed } as MembershipEvent.AdmissionFailed
        val waited = (testScheduler.currentTime - askedAt).milliseconds

        assertAll(
            { assertNotNull(SeamRoomFactory.derivedPeerId(hostAs, Pattern(TABLE), fabric.serverLoom), "rig: a persona host chooses an id") },
            {
                val reason = assertIs<AdmissionFailure.Rejected>(failed.reason, "refused, not timed out")
                assertEquals(RejectCode.ProtocolMismatch, reason.code)
            },
            { assertTrue(waited < ADMIT_TIMEOUT, "failed after $waited, inside the $ADMIT_TIMEOUT admit deadline") },
            { assertEquals(emptySet(), table.roster.value, "the table admitted nobody") },
        )
        table.leave()
    }

    /**
     * A lobby a persona elects through the factory ([SeamRoomFactory.electLobby]) is woven as the
     * persona's derived id, so an old spoke dialling it is sent the refusal on the lobby's channel.
     * Told nothing, the spoke would receive no frame at all, and the bounded wait would fail.
     */
    @Test
    fun aLobbyAPersonaElectsThroughTheFactorySendsAnOldSpokeTheRefusal() = runTest {
        val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test context" }
        val fabric = InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0L))
        val lobby = factory(fabric.serverLoom, device = 0, actAs = { store -> persona(store) }).electLobby(Pattern(TABLE), priority = 0)
        val channel = NamedMux(fabric.clientSeam(PeerId("ada"), Random(1L)), backgroundScope).channel(TABLE)

        channel.broadcast(byteArrayOf(1))
        val told = withTimeoutOrNull(ADMIT_TIMEOUT) { channel.incoming.first() }

        assertAll(
            { assertNotEquals(PeerId("server"), lobby.selfId, "rig: the lobby is woven as a chosen id") },
            { assertEquals(AdmitMessage.encode(OldJoinerRefusal.reject).toHex(), told?.toByteArray()?.toHex(), "the refusal, on the lobby's channel") },
        )
        lobby.leave()
    }

    /**
     * The refusal's bytes, pinned, and decoded with the field set of `v0.7.8`: `AdmitMessage`'s prefix
     * `0x61`, its CBOR settings, and `Reject`'s five fields under the same names. `v0.7.7` declares the
     * same fields and takes a Reject the same way, and `v0.7.1` to `v0.7.6` fail admission on any
     * Reject they can decode, so these bytes refuse every release from `v0.7.1`. Only `v0.7.0` ignores
     * a Reject, and waits out its deadline as it would have untold. A change to [AdmitMessage.Reject]
     * an old joiner cannot read, or a refusal whose code or answers it would not take as the host's,
     * reds here.
     */
    @Test
    fun theRefusalDecodesUnderTheOldestFieldSet() {
        val bytes = AdmitMessage.encode(OldJoinerRefusal.reject)
        val chosen = OldJoinerRefusal.hostAs(CHOSEN)
        val decoded = v078Cbor.decodeFromByteArray<V078AdmitMessage>(bytes.copyOfRange(1, bytes.size))

        assertAll(
            { assertEquals(GOLDEN_HEX, bytes.toHex(), "the refusal's bytes") },
            {
                val refuse = assertIs<ChosenHostId.OldClients.Refuse>(chosen.oldClients, "a chosen host id from session refuses")
                assertEquals(bytes.toHex(), refuse.payload.toHex(), "and carries exactly these bytes")
            },
            { assertEquals(0x61.toByte(), bytes[0], "v0.7.8's admit prefix") },
            {
                val reject = assertIs<V078AdmitMessage.Reject>(decoded)
                assertEquals("protocol-mismatch", reject.codeId, "v0.7.8's ProtocolMismatch id")
            },
            { assertNull((decoded as? V078AdmitMessage.Reject)?.answers, "answers no Hello, so a joiner before admission takes it") },
            { assertEquals(false, (decoded as? V078AdmitMessage.Reject)?.retryable, "terminal") },
        )
    }

    /** `AdmitMessage` as `v0.7.8` declared it, cut to the one subtype read here. */
    @Serializable
    private sealed interface V078AdmitMessage {
        @Serializable
        @SerialName("reject")
        class Reject(
            val reason: String,
            @SerialName("code") val codeId: String? = null,
            val answers: ByteArray? = null,
            val supersededBy: String? = null,
            val retryable: Boolean? = null,
        ) : V078AdmitMessage
    }

    private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private companion object {
        val CHOSEN = PeerId("kp-table")
        const val LOBBY = "lobby"
        const val TABLE = "table"
        val ADMIT_TIMEOUT = 30.seconds

        /** `v0.7.8`'s admit codec settings. */
        val v078Cbor = Cbor {
            ignoreUnknownKeys = true
            alwaysUseByteString = true
        }

        /**
         * `61` the admit prefix, then CBOR: an indefinite array of `"reject"` and an indefinite map
         * holding `reason` (108 bytes of text), `code` `"protocol-mismatch"` and `retryable` `false`.
         * `answers` is absent, which decodes as `null`.
         */
        const val GOLDEN_HEX =
            "619f6672656a656374bf66726561736f6e786c" +
                "70726f746f636f6c2d6d69736d617463683a207468697320726f6f6d20697320686f7374656420617320612063686f73656e" +
                "2069642c207768696368206120636c69656e74206f6c646572207468616e206875622070726f746f636f6c2031362063616e" +
                "6e6f742072656164" +
                "64636f6465" + "7170726f746f636f6c2d6d69736d61746368" +
                "69726574727961626c65" + "f4" +
                "ffff"
    }
}
