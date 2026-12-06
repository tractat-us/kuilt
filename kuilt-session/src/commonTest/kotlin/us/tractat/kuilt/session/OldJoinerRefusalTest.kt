@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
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
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A joiner too old to read a chosen id, refused by a room hosted as one, is told so and fails at once
 * rather than waiting out its admit deadline (#3954, 5b).
 *
 * The old joiner here is this build's room over a plain [NamedMux], whose link never says it reads a
 * room's id, exactly as no client older than hub protocol 16 can. What it does with the refusal is
 * what every joiner since protocol 7 does; that an old one can also *decode* it is pinned against
 * the `v0.7.8` field set in [theRefusalDecodesUnderTheOldestFieldSet].
 */
class OldJoinerRefusalTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    private fun TestScope.factory(loom: us.tractat.kuilt.core.Loom, device: Int) = SeamRoomFactory(
        loom,
        backgroundScope,
        clock,
        fakeKeyStore(device),
        actAs = { ActAs.Device },
        deviceId = { "device-$device" },
        admitTimeout = ADMIT_TIMEOUT,
    )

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
     * The refusal's bytes, pinned, and decoded with the field set of `v0.7.8`, the oldest release a
     * joiner reads it from: `AdmitMessage`'s prefix `0x61`, its CBOR settings, and `Reject`'s five
     * fields under the same names. A change to [AdmitMessage.Reject] an old joiner cannot read, or a
     * refusal whose code or answers it would not take as the host's, reds here.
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
