package us.tractat.kuilt.session

import us.tractat.kuilt.session.admit.AdmitMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Spec § Crypto agility A9's enforcer: every field of the direct `Welcome`, as its serializer puts it
 * on the wire, is either one a version-2 `HostWelcome` signs or one left unsigned on purpose, with
 * the reason written here. A new `Welcome` field fails this until someone decides which. The same
 * holds for a roster copy and a burst's member `Welcome`, against the roster entry (#4123).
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
            "is not checked as one and admits it to nothing, and is checked as a roster entry instead, " +
            "which it carries none of (#4123)",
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
        "rosterEntry" to "a roster entry's signature, which the joiner does not read on its own direct Welcome",
    )

    /**
     * The `Welcome` fields a [us.tractat.kuilt.identity.HostRosterEntry] signs on a roster copy or a
     * burst's member `Welcome` (#4123), by the name of the signed field each is checked against
     * ([us.tractat.kuilt.session.admit.KeyAdmission.checkRosterEntry]).
     */
    private val rosterSigned = mapOf(
        "assignedPeerId" to "peer id",
        "displayName" to "display name",
        "sessionId" to "session id",
        "key" to "member key",
        "deviceId" to "device id",
        "roomId" to "room id, or none beside it",
        "returnKind" to "returning",
        "previousPeerId" to "previous peer id",
        "persona" to "member persona",
    )

    /** The fields a roster entry leaves unsigned, each with why it is left so and what a rewrite of it gains. */
    private val rosterUnsigned = mapOf(
        "answers" to
            "it says which admission burst a member Welcome belongs to (#3615), and a rewrite does gain " +
            "something: stripped, a bootstrap Welcome reads as a fan-out copy, so a new joiner hears a " +
            "long-seated member join now, marked returning if it was admitted so, and a stale burst's " +
            "Welcome escapes the #3615 filter. It changes no identity, only when a member is said to " +
            "arrive, the same class as a replayed entry; binding it waits on the entry freshness #4425 asks for",
        "membership" to "read only on the direct Welcome naming this member",
        "grant" to "read only on the direct Welcome naming this member",
        "hostWelcome" to "read only on the direct Welcome naming this member",
        "hostPersonaStatements" to "read only on the direct Welcome naming this member",
        "rosterEntry" to "the signature itself",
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

    @Test
    fun everyRosterCopyFieldIsSignedOrLeftUnsignedForAWrittenReason() {
        val descriptor = AdmitMessage.Welcome.serializer().descriptor
        val onTheWire = (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }.toSet()
        val decided = rosterSigned.keys + rosterUnsigned.keys
        assertEquals(
            decided,
            onTheWire,
            "a Welcome field is neither signed by a roster entry nor listed as unsigned with a reason " +
                "(#4123): new ${onTheWire - decided}, gone ${decided - onTheWire}",
        )
        assertTrue(rosterSigned.keys.none { it in rosterUnsigned }, "a field is listed both signed and unsigned")
        assertTrue(rosterUnsigned.values.all { it.isNotBlank() }, "every unsigned field gives its reason")
    }
}
