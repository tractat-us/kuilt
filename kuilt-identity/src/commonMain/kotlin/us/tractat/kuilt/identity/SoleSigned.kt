package us.tractat.kuilt.identity

/**
 * A layout signed by one key that the layout itself names: the form of every statement a host makes to
 * its members, and of a member's [MemberGoodbye]. Each of those is a typed reading of one of these.
 *
 * The [wire] form is the layout, then a signer list in the shape a [PersonaStatement] carries: a `u16`
 * count, which is always one here, then the signer's 33-byte point, a kind byte and a
 * `u16`-length-prefixed value. A value's width is its kind's to say, not the layout's.
 *
 * Only a [Form] makes one, and a [Form] reads one tag and one version, so bytes signed as one statement
 * are never read as another. Equal when the wires are.
 */
@OptIn(IdentityInternalApi::class)
internal class SoleSigned private constructor(
    /** The layout's fields, in order. */
    val fields: List<ByteArray>,
    /** The one signature, by the key the layout names. */
    val signature: StatementSignature,
    private val layout: ByteArray,
    private val wireBytes: ByteArray,
) {
    /** The layout followed by the signer list: what is sent. A copy. */
    val wire: ByteArray get() = wireBytes.copyOf()

    /**
     * Whether [signature] is its signer's over the layout, checked in [scheme]. `false`, never a throw,
     * for a bad signature, a key whose point is not on the curve, or a passkey's assertion: a device
     * signs these, and a passkey only recovers a persona.
     */
    suspend fun isSigned(scheme: KeyScheme): Boolean = when (val value = signature.parsed) {
        is ParsedSignature.RawP256 -> scheme.verify(signature.signer, layout, value.rs)
        is ParsedSignature.Assertion -> false
    }

    override fun equals(other: Any?): Boolean = other is SoleSigned && wireBytes.contentEquals(other.wireBytes)

    override fun hashCode(): Int = wireBytes.contentHashCode()

    /** One statement's [tag], [version] and [fieldCount], and which field names the key that signs it. */
    class Form(private val tag: String, private val version: Int, private val fieldCount: Int, private val signerField: Int) {
        /**
         * [fields] signed by [signer], whose key the signer field must hold.
         *
         * @throws IllegalArgumentException when a field is longer than a layout field.
         * @throws IllegalStateException when [signer] cannot sign here, or returns a signature that is not
         *   64 bytes.
         */
        suspend fun sign(signer: DeviceKey, fields: List<ByteArray>): SoleSigned {
            val layout = Layout.encode(tag, version, fields)
            val raw = signer.sign(layout)
            check(raw.size == Layout.SIGNATURE_SIZE) {
                "kuilt-identity: a DeviceKey returned a ${raw.size}-byte signature; raw r‖s for P-256 is ${Layout.SIGNATURE_SIZE}"
            }
            val wire = PersonaStatementCodec.wire(layout, listOf(StatementSignature(signer.id, SignatureKind.P256, raw)))
            // Read back, so a signed statement and a received one are built one way.
            return checkNotNull(readOrNull(wire)) { "kuilt-identity: a $tag statement just signed does not read back" }
        }

        /**
         * What [wire] holds, or `null` unless it is exactly this form's layout and one well-formed
         * signature by the key the layout names. Checks neither the other fields nor the signature
         * ([isSigned]). Never throws.
         */
        fun readOrNull(wire: ByteArray): SoleSigned? {
            // One copy, taken first: what is read is what is kept, whatever the caller does to [wire] after.
            val bytes = wire.copyOf()
            val end = Layout.prefixLength(bytes, fieldCount) ?: return null
            val layout = bytes.copyOfRange(0, end)
            val fields = Layout.decode(layout, tag, version, fieldCount) ?: return null
            val signer = StatementCodec.keyOrNull(fields[signerField]) ?: return null
            // Read totally: these statements have no typed refusal, so an unknown signature kind or key
            // tag is a refusal like any other.
            val signature = PersonaStatementCodec.readTotally {
                PersonaStatementCodec.signaturesOrNull(bytes, end, proposer = signer)?.singleOrNull()
            }.orNull() ?: return null
            return SoleSigned(fields, signature, layout, bytes)
        }
    }
}
