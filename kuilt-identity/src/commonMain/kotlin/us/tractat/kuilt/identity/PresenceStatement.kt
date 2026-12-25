package us.tractat.kuilt.identity

/**
 * A device's signed word that it is here: "I am [author], on the board named [scope], and you may
 * show me for [leaseMillis] from when you hear this." A [leaseMillis] of 0 says the author has left.
 *
 * Any device may pass one on, and none can change it: every byte is signed except the signature, so
 * a relay cannot stretch the lease, rewrite the [value], move it to another board or turn it into a
 * departure. What a signature cannot show is *when* it was made, so a recorded statement still
 * verifies later. Presence is a hint, never a gate: admit nobody on one.
 *
 * Its [wire] form is the signed bytes themselves — the layout below, then the 64-byte signature:
 *
 * ```
 * Layout tag "kuilt/presence", version 1, five fields in this order:
 *   scope (UTF-8) ‖ author key (33-byte compressed point) ‖ counter (8 bytes, big-endian) ‖
 *   lease in milliseconds (4 bytes, big-endian) ‖ value (the app's bytes; empty when the lease is 0)
 * ```
 *
 * That is 136 bytes plus the scope and the value.
 *
 * **Tell two statements apart by [author] and [counter], never by their bytes.** ECDSA lets anyone
 * turn one valid signature into a second valid one without the key, so one statement can arrive as
 * two different [wire]s that both verify. That is why this type, unlike [AdmissionProof], defines no
 * equality of its own.
 *
 * [decode] reads the form only; [isSignedByAuthor] checks the signature.
 *
 * @throws IllegalArgumentException when [counter] or [leaseMillis] is negative, or [leaseMillis] is 0
 *   and [value] is not empty.
 */
@IdentityInternalApi
public class PresenceStatement internal constructor(
    /** The board this is for, such as `chess/lobby`. A reader refuses one that names another board. */
    public val scope: String,
    /** The key that signed this, and the device it speaks for. */
    public val author: DidKey,
    /** Rises with each statement the author signs, which is how a new one is told from a repeat. Never negative. */
    public val counter: Long,
    /** How long the author may be shown after a reader first hears this, or 0 when the author has left. Never negative. */
    public val leaseMillis: Int,
    value: ByteArray,
    wire: ByteArray,
) {
    private val valueBytes = value.copyOf()
    private val wireBytes = wire.copyOf()

    init {
        val problem = problemWith(counter, leaseMillis, valueBytes)
        require(problem == null) { "not a presence statement: $problem" }
    }

    /** What the author says about itself, in the app's own bytes: a copy. Empty when [leaseMillis] is 0. */
    public val value: ByteArray get() = valueBytes.copyOf()

    /** The layout followed by the author's signature: what is sent, and what a relay passes on. A copy. */
    public val wire: ByteArray get() = wireBytes.copyOf()

    /**
     * Whether the signature on [wire] is [author]'s over the layout, checked in [scheme]: the reader's
     * own [DeviceKeyStore.keyScheme], never one the statement chose. `false`, never a throw, for a bad
     * signature or an [author] whose point is not on the curve.
     *
     * @throws IllegalStateException when this platform's cryptographic provider cannot run here.
     */
    public suspend fun isSignedByAuthor(scheme: KeyScheme): Boolean = StatementCodec.isSignedBy(wireBytes, author, scheme)

    /** Gives the value's size only, since the value is the app's. */
    override fun toString(): String =
        "PresenceStatement(scope=$scope, author=${author.value}, counter=$counter, leaseMillis=$leaseMillis, value=${valueBytes.size} bytes)"

    public companion object {
        private const val TAG = "kuilt/presence"
        private const val VERSION = 1
        private const val FIELD_COUNT = 5

        /**
         * The statement [author] signs for [scope]. A departure is a [leaseMillis] of 0 with an empty
         * [value]. Everything is checked before the key is asked to sign.
         *
         * @throws IllegalArgumentException when [counter] or [leaseMillis] is negative, [leaseMillis]
         *   is 0 and [value] is not empty, [scope]'s UTF-8 or [value] is longer than a layout field
         *   can carry (65 535 bytes), or [scope] holds an unpaired surrogate.
         * @throws IllegalStateException when [author] cannot sign here.
         */
        public suspend fun sign(
            author: DeviceKey,
            scope: String,
            counter: Long,
            leaseMillis: Int,
            value: ByteArray,
        ): PresenceStatement {
            val problem = problemWith(counter, leaseMillis, value)
            require(problem == null) { "not a presence statement: $problem" }
            val layout = Layout.encode(
                TAG,
                VERSION,
                listOf(
                    StatementCodec.text(scope),
                    StatementCodec.key(author.id),
                    StatementCodec.int64(counter),
                    StatementCodec.int32(leaseMillis),
                    value,
                ),
            )
            // Read back through decode, so a signed statement and a received one are built one way.
            return checkNotNull(decode(StatementCodec.signed(author, layout))) {
                "kuilt-identity: a presence statement just signed does not decode"
            }
        }

        /**
         * The statement [wire] holds, or `null` when [wire] is not exactly a version-1
         * `kuilt/presence` layout followed by 64 bytes, with every field in range. Checks the form and
         * not the signature: that is [isSignedByAuthor]. Never throws.
         *
         * A [value] may be as long as a layout field carries, 65 535 bytes. A reader that wants less
         * compares its size with its own limit before it spends a signature check.
         */
        public fun decode(wire: ByteArray): PresenceStatement? {
            val (layout, _) = Layout.split(wire) ?: return null
            val (scope, author, counter, lease, value) = Layout.decode(layout, TAG, VERSION, FIELD_COUNT) ?: return null
            val counterValue = StatementCodec.int64OrNull(counter) ?: return null
            val leaseMillis = StatementCodec.int32OrNull(lease) ?: return null
            if (problemWith(counterValue, leaseMillis, value) != null) return null
            return PresenceStatement(
                scope = StatementCodec.textOrNull(scope) ?: return null,
                author = StatementCodec.keyOrNull(author) ?: return null,
                counter = counterValue,
                leaseMillis = leaseMillis,
                value = value,
                wire = wire,
            )
        }

        /** The one statement of the limits: `init` and [sign] throw it, and [decode] answers `null` for it. */
        private fun problemWith(counter: Long, leaseMillis: Int, value: ByteArray): String? = when {
            counter < 0 -> "the counter is $counter, and is never negative"
            leaseMillis < 0 -> "the lease is $leaseMillis ms, and is never negative"
            leaseMillis == 0 && value.isNotEmpty() -> "a lease of 0 means the author left, so its value is empty, not ${value.size} bytes"
            else -> null
        }
    }
}
