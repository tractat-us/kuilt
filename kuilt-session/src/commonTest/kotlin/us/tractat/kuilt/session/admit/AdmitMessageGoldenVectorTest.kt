@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.elementNames
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.VersionRange
import us.tractat.kuilt.session.assertUnknownFieldsAreSkipped
import us.tractat.kuilt.session.fieldsLeftOut
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// not wire vectors: made up for a test, or broken on purpose

/**
 * The committed bytes of every [AdmitMessage], with every field set (#2557), written and read by
 * [AdmitMessage.encode] and [AdmitMessage.decode].
 *
 * `ActAsDeviceWireTest` pins the four frames of a plain admission, which leaves out `Goodbye`,
 * `Notice`, `GrantRenewal` and every field a persona, a delegation, a returning device or a typed
 * refusal adds. The statements inside are opaque here. Their bytes are pinned in `:kuilt-identity`.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a peer on the
 * last release does with the new bytes, and what this build does with that release's. If they can
 * no longer read each other, the wire needs a new [ProtocolVersion] or the change needs another
 * shape. Only then write the new vector, and keep the old bytes in the test beside it: as a form
 * this build still reads, or as one it refuses.
 */
class AdmitMessageGoldenVectorTest {

    @Test
    fun everyMessageEncodesToItsCommittedBytes() = runTest {
        assertAll(
            *(full() + short()).map { (hex, message) ->
                { assertEquals(hex, AdmitMessage.encode(message).toHexString(), "$message") }
            }.toTypedArray(),
        )
    }

    @Test
    fun everyCommittedMessageDecodesToTheMessageThatWroteIt() = runTest {
        assertAll(
            *(full() + short()).map { (hex, message) ->
                { assertEquals(message, AdmitMessage.decode(hex.hexToByteArray()), "$message") }
            }.toTypedArray(),
        )
    }

    /** A Hello from before the range still decodes, and states none, which every host refuses by name (#4572). */
    @Test
    fun aHelloWithOneNumberDecodesAndStatesNoRange() {
        val hello = assertIs<AdmitMessage.Hello>(AdmitMessage.decode(ONE_NUMBER_HELLO.hexToByteArray()))
        assertAll(
            { assertEquals(22, hello.protocolVersion) },
            { assertNull(hello.versions) },
        )
    }

    /**
     * What a change from the floor on may not be (`docs/architecture/session.md`): a value an older member does
     * not know. That member loses the whole `Welcome`, and with it its admission. A field it does not know only
     * goes unread. The two frames are the committed ones, edited by hand as a newer host would write them.
     */
    @Test
    fun anUnknownReturnKindLosesTheWholeWelcome() {
        val unknownKind = RESTORED_WELCOME.replace("restored".encodeToByteArray().toHexString(), "replaced".encodeToByteArray().toHexString())
        val unknownField = SHORT_WELCOME.removeSuffix("ffff") + "636e657701" + "ffff" // "new": 1
        assertAll(
            { assertNotEquals(RESTORED_WELCOME, unknownKind, "rig: the kind is another one") },
            { assertNull(AdmitMessage.decode(unknownKind.hexToByteArray()), "a kind this build does not know") },
            { assertNotNull(AdmitMessage.decode(RESTORED_WELCOME.hexToByteArray()), "control: the same frame with one it knows") },
            { assertEquals(AdmitMessage.decode(SHORT_WELCOME.hexToByteArray()), AdmitMessage.decode(unknownField.hexToByteArray()), "control: an unknown field is skipped") },
        )
    }

    /** A new variant or field needs a vector, including a field whose default leaves the bytes alone. */
    @Test
    fun theVectorsWriteEveryFieldOfEveryMessage() = runTest {
        val full = full()
        val short = short()
        assertAll(
            {
                assertEquals(
                    AdmitMessage.serializer().descriptor.getElementDescriptor(1).elementNames.toSet(),
                    full.keys.map { it.hexToByteArray().leadingTag() }.toSet(),
                    "one vector for each variant",
                )
            },
            {
                assertEquals(
                    ReturnKind.entries.toSet(),
                    (full + short).values.filterIsInstance<AdmitMessage.Welcome>().mapNotNull { it.returnKind }.toSet(),
                    "one Welcome for each return kind",
                )
            },
            *full.values.map { message ->
                { assertEquals(emptyList(), fieldsLeftOut(AdmitMessage.serializer(), message), "$message") }
            }.toTypedArray(),
        )
    }

    /** What a later build may add to any message, as long as this one can do without it (#4572). */
    @Test
    fun aFieldNobodyKnowsIsSkippedInEveryMessage() = runTest {
        assertUnknownFieldsAreSkipped(
            AdmitMessage.serializer(),
            (full() + short()).keys.map { it.hexToByteArray().withoutPrefix() },
            strict = Cbor { alwaysUseByteString = true },
            reread = { AdmitMessage.encode(assertNotNull(AdmitMessage.decode(byteArrayOf(AdmitMessage.PREFIX_BYTE) + it))).withoutPrefix() },
        )
    }

    private fun ByteArray.withoutPrefix() = copyOfRange(1, size)

    /** Every field of every message away from its default. */
    private suspend fun full(): Map<String, AdmitMessage> = mapOf(
        HELLO to AdmitMessage.Hello(
            displayName = "Ada",
            sessionId = "s-1",
            key = DidKey.parse(KEY),
            joinerNonce = nonce,
            deviceId = "d-1",
            targetRoom = "room-7",
            versions = VersionRange(21, 22),
        ),
        WELCOME to AdmitMessage.Welcome(
            assignedPeerId = "peer-1",
            displayName = "Ada",
            sessionId = "s-1",
            key = DidKey.parse(KEY),
            deviceId = "d-1",
            roomId = "room-7",
            returnKind = ReturnKind.Returning,
            answers = nonce,
            grant = statement,
            previousPeerId = "peer-0",
            persona = "persona-1",
            hostWelcome = byteArrayOf(1),
            hostPersonaStatements = listOf(byteArrayOf(2), byteArrayOf(3)),
            rosterEntry = byteArrayOf(4),
        ),
        REJECT to AdmitMessage.Reject.superseded(notice = statement, answers = nonce),
        GOODBYE to AdmitMessage.Goodbye(statement),
        NOTICE to AdmitMessage.Notice(statement),
        CHALLENGE to AdmitMessage.Challenge(statement),
        PROOF to AdmitMessage.Proof(
            statement = statement,
            grants = listOf(byteArrayOf(1), byteArrayOf(2)),
            personaStatements = listOf(byteArrayOf(3)),
            delegation = byteArrayOf(4),
            delegationStatements = listOf(byteArrayOf(5)),
            revocations = byteArrayOf(6),
        ),
        GRANT_RENEWAL to AdmitMessage.GrantRenewal(statement),
    )

    /** A Welcome and a Proof without their optional fields, and a Welcome with the other return kind. */
    private suspend fun short(): Map<String, AdmitMessage> = mapOf(
        SHORT_WELCOME to AdmitMessage.Welcome(
            assignedPeerId = "peer-1",
            displayName = "Ada",
            sessionId = "s-1",
            key = DidKey.parse(KEY),
        ),
        RESTORED_WELCOME to AdmitMessage.Welcome(
            assignedPeerId = "peer-1",
            displayName = "Ada",
            sessionId = "s-1",
            key = DidKey.parse(KEY),
            returnKind = ReturnKind.Restored,
        ),
        SHORT_PROOF to AdmitMessage.Proof(statement),
    )

    /** The room's prefix byte, `9f`, then the tag as a CBOR text string of under 24 bytes. */
    private fun ByteArray.leadingTag(): String = decodeToString(3, 3 + (this[2] - 0x60))

    private companion object {
        /** A P-256 `did:key` from the W3C did:key test vectors. */
        const val KEY = "did:key:zDnaerx9CtbPJ1q36T5Ln5wYt3MQYeGRG5ehnPAmxcf5mDZpv"

        /** Both sides of the range CBOR writes in one byte, so byte-string framing shows. */
        val statement = byteArrayOf(0x00, 0x17, 0x18, 0x7F, 0x80.toByte(), 0xFF.toByte())
        val nonce = ByteArray(AdmitMessage.Hello.JOINER_NONCE_SIZE) { it.toByte() }

        // wire vectors: the messages of an admission
        const val HELLO =
            "619f6568656c6c6fbf6b646973706c61794e616d65634164616973657373696f6e496463732d31686465766963654964" +
                "63642d316a746172676574526f6f6d66726f6f6d2d376f70726f746f636f6c56657273696f6e16636b65797839646964" +
                "3a6b65793a7a446e6165727839437462504a3171333654354c6e35775974334d5159654752473565686e50416d786366" +
                "356d445a70766b6a6f696e65724e6f6e636550000102030405060708090a0b0c0d0e0f" +
                "6d6f6c6465737456657273696f6e15ffff"

        /** [HELLO] as builds before the range wrote it, with 22 alone (#4572). Read, so that the host can refuse it. */
        const val ONE_NUMBER_HELLO =
            "619f6568656c6c6fbf6b646973706c61794e616d65634164616973657373696f6e496463732d31686465766963654964" +
                "63642d316a746172676574526f6f6d66726f6f6d2d376f70726f746f636f6c56657273696f6e16636b65797839646964" +
                "3a6b65793a7a446e6165727839437462504a3171333654354c6e35775974334d5159654752473565686e50416d786366" +
                "356d445a70766b6a6f696e65724e6f6e636550000102030405060708090a0b0c0d0e0fffff"
        const val WELCOME =
            "619f6777656c636f6d65bf6e61737369676e656450656572496466706565722d316b646973706c61794e616d65634164" +
                "616973657373696f6e496463732d31636b657978396469643a6b65793a7a446e6165727839437462504a317133365435" +
                "4c6e35775974334d5159654752473565686e50416d786366356d445a707668646576696365496463642d3166726f6f6d" +
                "496466726f6f6d2d376a72657475726e4b696e646972657475726e696e6767616e737765727350000102030405060708" +
                "090a0b0c0d0e0f656772616e74460017187f80ff6e70726576696f757350656572496466706565722d3067706572736f" +
                "6e6169706572736f6e612d316b686f737457656c636f6d65410175686f7374506572736f6e6153746174656d656e7473" +
                "9f41024103ff6b726f73746572456e7472794104ffff"
        const val REJECT =
            "619f6672656a656374bf66726561736f6e7839737570657273656465643a20616e6f746865722070726f63657373206f" +
                "6620746869732064657669636520686f6c647320746865207365617464636f64656a7375706572736564656467616e73" +
                "7765727350000102030405060708090a0b0c0d0e0f666e6f74696365460017187f80ff69726574727961626c65f4ffff"
        const val GOODBYE = "619f67676f6f64627965bf6973746174656d656e74460017187f80ffffff"
        const val NOTICE = "619f666e6f74696365bf6973746174656d656e74460017187f80ffffff"
        const val CHALLENGE = "619f696368616c6c656e6765bf6973746174656d656e74460017187f80ffffff"
        const val PROOF =
            "619f6570726f6f66bf6973746174656d656e74460017187f80ff666772616e74739f41014102ff71706572736f6e6153" +
                "746174656d656e74739f4103ff6a64656c65676174696f6e41047464656c65676174696f6e53746174656d656e74739f" +
                "4105ff6b7265766f636174696f6e734106ffff"
        const val GRANT_RENEWAL = "619f6d6772616e742d72656e6577616cbf656772616e74460017187f80ffffff"
        const val SHORT_WELCOME =
            "619f6777656c636f6d65bf6e61737369676e656450656572496466706565722d316b646973706c61794e616d65634164" +
                "616973657373696f6e496463732d31636b657978396469643a6b65793a7a446e6165727839437462504a317133365435" +
                "4c6e35775974334d5159654752473565686e50416d786366356d445a7076ffff"
        const val RESTORED_WELCOME =
            "619f6777656c636f6d65bf6e61737369676e656450656572496466706565722d316b646973706c61794e616d65634164" +
                "616973657373696f6e496463732d31636b657978396469643a6b65793a7a446e6165727839437462504a317133365435" +
                "4c6e35775974334d5159654752473565686e50416d786366356d445a70766a72657475726e4b696e6468726573746f72" +
                "6564ffff"
        const val SHORT_PROOF = "619f6570726f6f66bf6973746174656d656e74460017187f80ffffff"
        // not wire vectors: made up for a test, or broken on purpose
    }
}
