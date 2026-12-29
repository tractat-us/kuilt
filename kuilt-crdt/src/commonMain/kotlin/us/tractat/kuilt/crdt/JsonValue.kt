package us.tractat.kuilt.crdt

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A JSON scalar value held by a [JsonNode.Leaf].
 *
 * Models the four primitive JSON types: null, boolean, number, and string.
 * Structured types (object, array) are represented as [JsonNode.Object] and
 * [JsonNode.Array] — not as [JsonValue] — so the type lattice stays clean.
 */
@Serializable
public sealed class JsonValue {

    @Serializable
    @SerialName("null")
    public data object Null : JsonValue()

    @Serializable
    @SerialName("bool")
    public data class Bool(public val value: Boolean) : JsonValue()

    @Serializable
    @SerialName("num")
    public data class Num(public val value: Double) : JsonValue()

    @Serializable
    @SerialName("str")
    public data class Str(public val value: String) : JsonValue()

    /**
     * A value of a kind that this version of kuilt does not know. Somebody with a newer version wrote it.
     *
     * An app can tell that it is there and show something in its place, such as "update to see this". It can write it to another
     * place as it is, and replace or remove it as any other value. It cannot look inside or make one.
     *
     * Nothing is lost meanwhile: this version keeps the value, merges it and passes it on, and a newer one can read it.
     */
    @Serializable
    @SerialName("newer")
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
