package us.tractat.kuilt.websocket

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.GrantPresenter
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [HubPrincipal]'s one form for a proven device, the key or the persona and the key, and
 * [LinkAdmission.keyed] reading it: the id binds to the key in either form, never to the persona.
 */
class HubPrincipalTest {

    /** A device's principal is the `did:key` a hub put on a device's link before personas, byte for byte. */
    @Test
    fun aDevicesPrincipalIsItsKeyAsBefore() = runTest {
        val key = DidKey.parse(KEY_A)

        val principal = HubPrincipal.of(GrantPresenter.Key(key))
        val parsed = HubPrincipal.parse(principal)

        assertAll(
            { assertEquals(Principal(KEY_A), principal) },
            { assertEquals(GrantPresenter.Key(key), parsed) },
        )
    }

    @Test
    fun aPersonaDevicesPrincipalIsThePersonaThenTheKeyAndParsesBack() = runTest {
        val key = DidKey.parse(KEY_A)
        val persona = assertNotNull(PersonaId.parse(PERSONA_P))

        val principal = HubPrincipal.of(GrantPresenter.PersonaKey(key, persona))
        val parsed = HubPrincipal.parse(principal)

        assertAll(
            { assertEquals(Principal("$PERSONA_P/$KEY_A"), principal) },
            { assertEquals(GrantPresenter.PersonaKey(key, persona), parsed) },
        )
    }

    /**
     * Every string [HubPrincipal.of] would not write is `null`: an app's own principal, a name out of
     * order or doubled, an empty part, a space, a key off by one character. The control row is the
     * one form that parses, so a parse that refused everything fails it.
     */
    @Test
    fun parseIsStrictAndAnswersNullForAForeignString() = runTest {
        val foreign = listOf(
            "",
            "user-alice",
            "/",
            PERSONA_P, // a persona with no key
            "$PERSONA_P/", // and an empty key
            "/$KEY_A", // an empty persona
            "$KEY_A/$PERSONA_P", // the right names in the wrong order
            "$PERSONA_P/$KEY_A/tab-1", // a keyed peer id is not a principal
            "$PERSONA_P/$PERSONA_Q", // two personas
            "$KEY_A/$KEY_B", // two keys
            "$PERSONA_P/$KEY_A ", // a trailing space
            " $KEY_A", // a leading space
            "${KEY_A.dropLast(1)}0", // `0` is not base58
            "${PERSONA_P}0/$KEY_A", // `0` is not base58 in the persona either
            "${PERSONA_P.replace("persona:z", "persona:Z")}/$KEY_A", // another multibase
        )

        val parsed = foreign.map { it to HubPrincipal.parse(Principal(it)) }
        val control = HubPrincipal.parse(Principal("$PERSONA_P/$KEY_A"))

        assertAll(
            { assertNotNull(control, "control: the one form parses") },
            *parsed.map { (value, presenter) -> { assertNull(presenter, "'$value' is not a hub principal") } }.toTypedArray(),
        )
    }

    /**
     * The keyed admission binds an id to the KEY in a persona principal: the persona's own device
     * under its own key joins, under as many labels as it likes, and a sibling device of the same
     * persona cannot take that id.
     */
    @Test
    fun keyedBindsAPersonaLinksIdToItsKeyNotItsPersona() = runTest {
        val keyA = DidKey.parse(KEY_A)
        val keyB = DidKey.parse(KEY_B)
        val persona = assertNotNull(PersonaId.parse(PERSONA_P))
        val admission = LinkAdmission.keyed()
        val tabOfA = KeyedPeerId(keyA, "tab-1").peerId

        val ownKey = admission.admit(HubPrincipal.of(GrantPresenter.PersonaKey(keyA, persona)), tabOfA)
        val siblingDevice = admission.admit(HubPrincipal.of(GrantPresenter.PersonaKey(keyB, persona)), tabOfA)
        val asDevice = admission.admit(HubPrincipal.of(GrantPresenter.Key(keyA)), tabOfA)
        val bareKeyOfB = admission.admit(HubPrincipal.of(GrantPresenter.Key(keyB)), tabOfA)
        val foreign = admission.admit(Principal("$KEY_A "), tabOfA)
        val unkeyedId = admission.admit(HubPrincipal.of(GrantPresenter.PersonaKey(keyA, persona)), PeerId("tab-1"))
        val secondLabel = admission.admit(HubPrincipal.of(GrantPresenter.PersonaKey(keyA, persona)), KeyedPeerId(keyA, "tab-2").peerId)

        assertAll(
            { assertTrue(ownKey, "a persona device under its own key joins") },
            { assertTrue(secondLabel, "and joins again under a second label of the same key") },
            { assertFalse(siblingDevice, "another device of the same persona cannot take the id") },
            { assertTrue(asDevice, "control: the same key as a device joins, as before personas") },
            { assertFalse(bareKeyOfB, "control: another key as a device is refused, as before personas") },
            { assertFalse(foreign, "a principal the hub did not write is no proven key") },
            { assertFalse(unkeyedId, "an id under no key is refused for a persona principal too") },
        )
    }

    private companion object {
        /** Base58btc of the bytes 1 to 32: a well-formed persona id, whether or not such a persona exists. */
        const val PERSONA_P = "persona:z4wBqpZM9xaSheZzJSMawUKKwhdpChKbZ5eu5ky4Vigw"

        /** Base58btc of the bytes 33 to 64. */
        const val PERSONA_Q = "persona:z3ELeRTTg5W5hAYaEFznzFV1jknNFkjHqS8ytwvQEQP1Z"
    }
}
