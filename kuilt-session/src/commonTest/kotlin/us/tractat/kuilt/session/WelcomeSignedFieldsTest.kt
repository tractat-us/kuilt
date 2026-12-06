package us.tractat.kuilt.session

import us.tractat.kuilt.session.admit.AdmitMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Spec § Crypto agility A9's enforcer: every field of the direct `Welcome`, as its serializer puts it
 * on the wire, is either one a version-2 `HostWelcome` signs or one left unsigned on purpose, with
 * the reason written here. A new `Welcome` field fails this until someone decides which.
 *
 * It reads the serializer the wire uses, so a renamed or `@SerialName`d field is seen as the wire
 * sees it, which a text scan of the source would not.
 */
class WelcomeSignedFieldsTest {
    /**
     * The `Welcome` fields a version-2 `HostWelcome` signs, by the name of the signed field each is
     * checked against ([us.tractat.kuilt.session.admit.KeyAdmission.checkWelcome] refuses a `Welcome`
     * whose field differs from it).
     */
    private val signed = mapOf(
        "roomId" to "room id",
        "key" to "joiner key",
        "persona" to "joiner persona",
        "answers" to "joiner nonce",
        "membership" to "membership",
        "returnKind" to "return kind",
        "previousPeerId" to "previous peer id",
        "grant" to "grant digest",
    )

    /** The fields left unsigned, each with why a rewrite of it on the path gains an attacker nothing. */
    private val unsigned = mapOf(
        "assignedPeerId" to
            "it says which Welcome this is: rewritten, the frame stops being this joiner's direct Welcome, " +
            "is not checked as one and admits it to nothing, and claims no more than an unsigned roster " +
            "copy on the same link can",
        "displayName" to
            "an echo of the joiner's own Hello; the joiner already holds the true value, and no admission, " +
            "seat or pass decision reads the echo",
        "sessionId" to
            "an echo of the joiner's own Hello; the joiner already holds the true value, and no admission, " +
            "seat or pass decision reads the echo",
        "deviceId" to
            "an echo of the joiner's own Hello; admission binds the signed joiner key, never this id",
        "hostWelcome" to "the signature itself",
        "hostPersonaStatements" to
            "statements that each carry their own signatures and link by hash back to the persona the " +
            "HostWelcome signs, so a rewritten one fails its own check",
    )

    @Test
    fun everyWelcomeFieldIsSignedOrLeftUnsignedForAWrittenReason() {
        val descriptor = AdmitMessage.Welcome.serializer().descriptor
        val onTheWire = (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }.toSet()
        val decided = signed.keys + unsigned.keys
        assertEquals(
            decided,
            onTheWire,
            "a Welcome field is neither signed by HostWelcome version 2 nor listed as unsigned with a reason " +
                "(spec § A9): new ${onTheWire - decided}, gone ${decided - onTheWire}",
        )
        assertTrue(signed.keys.none { it in unsigned }, "a field is listed both signed and unsigned")
        assertTrue(unsigned.values.all { it.isNotBlank() }, "every unsigned field gives its reason")
    }
}
