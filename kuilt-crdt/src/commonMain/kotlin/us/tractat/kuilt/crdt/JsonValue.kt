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
    public data class Num(public val value: Double) : JsonValue()
    public data class Str(public val value: String) : JsonValue()
}
