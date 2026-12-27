package us.tractat.kuilt.identity

/**
 * A persona a [DeviceKeyStore.forget] keeps while it erases the device: the persona, this device's
 * keys for it ([handles]), and every key its statements name ([keys]).
 *
 * The forget keeps the persona keys under [handles] with their heads, and every pass that
 * [DeviceKeyStore.forgetGrants] would erase for [persona] and [keys]: those naming the persona or one
 * of its keys, as the subject they let back in or as their issuer. The store knows handles and passes,
 * never personas, so the caller says which is whose. [PersonaStore.forgetAll] fills one in for each
 * persona the app keeps, from what it holds; an app calls that, not [DeviceKeyStore.forget] directly.
 *
 * @property persona the persona kept.
 * @property handles this device's keys for [persona], each generation's. A handle the store does not
 *   hold is ignored.
 * @property keys every device key [persona] has had, as its graph names them: the keys a pass to or
 *   from it can name. One of them can be a key this device uses for another persona, since anyone who
 *   knows a key can endorse it: [PersonaStore] leaves such a key out of the erase of a persona's passes
 *   ([DeviceKeyStore.forgetGrants]) but names it here, where a key too many keeps a pass, never loses one.
 */
public class KeptPersona(
    public val persona: PersonaId,
    public val handles: Set<PersonaKeyHandle>,
    public val keys: Set<DidKey>,
) {
    override fun toString(): String = "KeptPersona(${persona.value}, ${handles.size} handles, ${keys.size} keys)"
}
