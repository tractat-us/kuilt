package us.tractat.kuilt.crdt

/**
 * A plain value in a [JsonCrdt]: a text, a number, true or false, or `null`. Objects and lists are [JsonContent].
 *
 * A later version may add another kind, so give a `when` over this an `else` if it has to go on compiling.
 */
public sealed class JsonValue {
    public data object Null : JsonValue()
    public data class Bool(public val value: Boolean) : JsonValue()

    /** Every number is a [Double], as in JavaScript. So a whole number is exact up to 2^53. */
    public data class Num(public val value: Double) : JsonValue() {
        // There are many NaNs. A data class compares their bits on native, and on the JVM it takes them for one.
        override fun equals(other: Any?): Boolean = other is Num && value.toBits() == other.value.toBits()
        override fun hashCode(): Int = value.toBits().hashCode()
    }
    public data class Str(public val value: String) : JsonValue()

    /**
     * A value of a kind that this version of kuilt does not know. Somebody with a newer version wrote it.
     *
     * An app can tell that it is there and show something in its place, such as "update to see this". It can write it to another
     * place as it is, and replace or remove it as any other value. It cannot look inside or make one.
     *
     * Nothing is lost meanwhile: this version keeps the value, merges it and passes it on, and a newer one can read it.
     */
    public class Newer internal constructor(
        internal val kind: Long,
        internal val numbers: List<Long>,
        internal val texts: List<String>,
    ) : JsonValue() {
        override fun equals(other: Any?): Boolean =
            other is Newer && kind == other.kind && numbers == other.numbers && texts == other.texts

        override fun hashCode(): Int = 31 * (31 * kind.hashCode() + numbers.hashCode()) + texts.hashCode()
        override fun toString(): String = "Newer(kind=$kind)"
    }
}
