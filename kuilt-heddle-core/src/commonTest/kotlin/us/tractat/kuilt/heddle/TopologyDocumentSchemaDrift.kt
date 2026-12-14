package us.tractat.kuilt.heddle

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementDescriptors
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Every place a JSON Schema and a serializable model disagree about a document's shape, walked from
 * the model's [SerialDescriptor] — so a field the model gains, loses or renames, a field that turns
 * optional or nullable, and a class nobody wrote a definition for each come back as a line.
 *
 * It reads the schema's shape, not its prose: keys, `required`, `additionalProperties: false`,
 * whether `null` is admitted, the JSON type of each value, and which `definitions` entry each
 * `$ref` lands on. A class is expected under `definitions` by its serial name's last segment,
 * capitalised (`group` → `Group`, `…TopologyDocument.ChildTemplate` → `ChildTemplate`), a sealed
 * subclass with its discriminator as `"type": {"const": <serial name>}`. A descriptor kind with no
 * rule here is itself reported, so a field of a new kind cannot pass unchecked.
 *
 * **The vocabulary is closed.** A keyword outside [SHAPE_KEYWORDS] is reported wherever it appears,
 * because the walk above reads only those: a `minLength` or a `minimum` would make the schema refuse
 * values the decoder reads (`name: ""`, `maxConcurrent: -1`) while every structural check stays
 * green. A keyword that earns its place is added to the list deliberately, with the decoder check
 * that shows it refuses nothing the decoder accepts.
 */
@OptIn(ExperimentalSerializationApi::class)
internal class TopologyDocumentSchemaDrift private constructor(private val schema: JsonObject) {
    private val definitions = schema["definitions"]?.jsonObject ?: JsonObject(emptyMap())
    private val problems = mutableListOf<String>()
    private val visited = mutableSetOf<String>()

    private fun walk(root: SerialDescriptor): List<String> {
        checkVocabulary("#", schema, SHAPE_KEYWORDS + ROOT_KEYWORDS)
        checkObject("the root", schema, root, discriminator = null)
        (definitions.keys - visited).sorted().forEach { problems += "$it: a definition the model has no class for" }
        return problems
    }

    private fun checkObject(where: String, s: JsonObject, d: SerialDescriptor, discriminator: String?) {
        if (s["type"] != JsonPrimitive("object")) problems += "$where: not an object"
        if (s["additionalProperties"] != JsonPrimitive(false)) {
            problems += "$where: admits unknown keys, which a strict decode refuses"
        }
        val properties = s["properties"]?.jsonObject ?: JsonObject(emptyMap())
        val elements = (0 until d.elementsCount).associateBy(d::getElementName)
        val modelKeys = listOfNotNull(discriminator?.let { "type" }) + elements.keys
        (modelKeys - properties.keys).forEach { problems += "$where: the model has `$it`, the schema does not" }
        (properties.keys - modelKeys.toSet()).forEach { problems += "$where: the schema has `$it`, the model does not" }

        val modelRequired = listOfNotNull(discriminator?.let { "type" }).toSet() +
            elements.filterValues { !d.isElementOptional(it) }.keys
        val schemaRequired = s["required"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() ?: emptySet()
        if (modelRequired != schemaRequired) {
            problems += "$where: the schema requires ${schemaRequired.sorted()}, the model ${modelRequired.sorted()}"
        }
        if (discriminator != null && properties["type"] != JsonObject(mapOf("const" to JsonPrimitive(discriminator)))) {
            problems += "$where: `type` is not the constant \"$discriminator\""
        }
        elements.forEach { (name, index) ->
            properties[name]?.let { checkValue("$where.$name", it.jsonObject, d.getElementDescriptor(index)) }
        }
    }

    private fun checkValue(where: String, s: JsonObject, d: SerialDescriptor) {
        val admitsNull = s.admitsNull()
        if (admitsNull != d.isNullable) {
            problems += "$where: the schema ${if (admitsNull) "admits" else "refuses"} null, " +
                "the model ${if (d.isNullable) "admits" else "refuses"} it"
        }
        val value = s.withoutNull()
        when (d.kind) {
            PrimitiveKind.STRING -> expectType(where, value, "string")
            PrimitiveKind.LONG, PrimitiveKind.INT -> expectType(where, value, "integer")
            StructureKind.LIST -> {
                expectType(where, value, "array")
                value["items"]?.let { checkValue("$where[]", it.jsonObject, d.getElementDescriptor(0)) }
                    ?: run { problems += "$where: no `items`" }
            }
            StructureKind.MAP -> {
                expectType(where, value, "object")
                if (d.getElementDescriptor(0).kind != PrimitiveKind.STRING) problems += "$where: a map keyed by other than text"
                val values = value["additionalProperties"]
                if (values is JsonObject) checkValue("$where{}", values, d.getElementDescriptor(1)) else problems += "$where: no schema for the map's values"
            }
            StructureKind.CLASS -> definition(where, value, d)?.let { (name, def) ->
                if (visited.add(name)) checkObject(name, def, d, discriminator = null)
            }
            PolymorphicKind.SEALED -> definition(where, value, d)?.let { (name, def) -> checkSealed(name, def, d) }
            else -> problems += "$where: the model's ${d.kind} has no rule in this check"
        }
    }

    private fun checkSealed(name: String, def: JsonObject, d: SerialDescriptor) {
        if (!visited.add(name)) return
        val subclasses = d.getElementDescriptor(1).elementDescriptors.toList()
        val alternatives = def["oneOf"]?.jsonArray?.map { it.jsonObject.ref().toString() }?.toSet() ?: emptySet()
        val expected = subclasses.map { it.definitionName() }.toSet()
        if (alternatives != expected) problems += "$name: the schema's kinds are ${alternatives.sorted()}, the model's ${expected.sorted()}"
        subclasses.forEach { sub ->
            val subName = sub.definitionName()
            val subDef = definitions[subName]?.jsonObject
            if (subDef == null) {
                problems += "$name: no definition `$subName`"
            } else if (visited.add(subName)) {
                checkObject(subName, subDef, sub, discriminator = sub.serialName)
            }
        }
    }

    private fun definition(where: String, s: JsonObject, d: SerialDescriptor): Pair<String, JsonObject>? {
        val expected = d.definitionName()
        val ref = s.ref()
        if (ref != expected) {
            problems += "$where: refers to `$ref`, the model's class is `$expected`"
            return null
        }
        val def = definitions[expected]?.jsonObject
        if (def == null) problems += "$where: no definition `$expected`"
        return def?.let { expected to it }
    }

    /** Every keyword in [s] and the schemas beneath it is one this walk reads; [where] is a JSON pointer. */
    private fun checkVocabulary(where: String, s: JsonObject, allowed: Set<String>) {
        (s.keys - allowed).sorted().forEach { problems += "$where: `$it` is outside the shape-only vocabulary" }
        s.forEach { (keyword, value) ->
            when (keyword) {
                "properties", "definitions" -> value.jsonObject.forEach { (name, sub) ->
                    checkVocabulary("$where/$keyword/$name", sub.jsonObject, SHAPE_KEYWORDS)
                }
                "items" -> checkVocabulary("$where/items", value.jsonObject, SHAPE_KEYWORDS)
                "additionalProperties" -> if (value is JsonObject) checkVocabulary("$where/additionalProperties", value, SHAPE_KEYWORDS)
                "oneOf" -> value.jsonArray.forEachIndexed { i, sub -> checkVocabulary("$where/oneOf/$i", sub.jsonObject, SHAPE_KEYWORDS) }
                else -> Unit
            }
        }
    }

    private fun expectType(where: String, s: JsonObject, type: String) {
        if (s["type"] != JsonPrimitive(type)) problems += "$where: the schema's type is ${s["type"]}, the model's $type"
    }

    internal companion object {
        private val NULL = JsonObject(mapOf("type" to JsonPrimitive("null")))
        private const val REF_PREFIX = "#/definitions/"

        /** The keywords this walk reads, plus `description`, which constrains nothing. */
        val SHAPE_KEYWORDS = setOf("type", "properties", "required", "additionalProperties", "items", "const", "oneOf", "\$ref", "description")
        private val ROOT_KEYWORDS = setOf("\$schema", "title", "definitions")

        /** Every disagreement between [schema] and [model]; empty when they agree. */
        fun between(schema: JsonObject, model: SerialDescriptor): List<String> = TopologyDocumentSchemaDrift(schema).walk(model)

        private fun SerialDescriptor.definitionName(): String =
            serialName.removeSuffix("?").substringAfterLast('.').replaceFirstChar { it.uppercaseChar() }

        private fun JsonObject.ref(): String? = this["\$ref"]?.jsonPrimitive?.content?.removePrefix(REF_PREFIX)

        private fun JsonObject.admitsNull(): Boolean {
            val type = this["type"]
            return type == JsonPrimitive("null") ||
                (type is JsonArray && JsonPrimitive("null") in type) ||
                this["oneOf"]?.jsonArray?.contains(NULL) == true
        }

        /** This schema with its `null` alternative taken out, so the rest can be read as one type. */
        private fun JsonObject.withoutNull(): JsonObject {
            val type = this["type"]
            if (type is JsonArray) {
                val rest: List<JsonElement> = type - JsonPrimitive("null")
                return JsonObject(this + ("type" to (rest.singleOrNull() ?: JsonArray(rest))))
            }
            val oneOf = this["oneOf"]?.jsonArray ?: return this
            if (NULL !in oneOf) return this
            val rest = oneOf - NULL
            return rest.singleOrNull()?.jsonObject ?: JsonObject(this + ("oneOf" to JsonArray(rest)))
        }
    }
}
