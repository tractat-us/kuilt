package us.tractat.kuilt.heddle

import io.github.optimumcode.json.schema.ErrorCollector
import io.github.optimumcode.json.schema.JsonSchema
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.jsonObject
import us.tractat.kuilt.heddle.TopologyDocument.ChildTemplate
import us.tractat.kuilt.heddle.TopologyDocument.Group
import us.tractat.kuilt.heddle.TopologyDocument.Lane
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [TopologyDocument.JSON_SCHEMA] stays in step with the model it describes, two ways.
 *
 * **By structure.** [TopologyDocumentSchemaDrift] walks the model's serial descriptor and reports
 * every field the schema does not know, every key it has that the model lost, and every change of
 * optionality, nullability or type. That is the half that reds when the model changes and the
 * schema does not: a new field with a default decodes fine, so no document a test already holds
 * would notice it. The two controls below prove the walk sees a model that gained, renamed and lost
 * a field, and a schema edited the same three ways.
 *
 * **By behaviour.** A real validator and the strict decoder (a default [Json]) are run over every
 * document the model writes and over every one-step mutation of those documents, and must give the
 * same verdict. That is the half that catches a schema whose shape is right but whose keyword is
 * wrong — a `oneOf` that two kinds match, a `const` misspelt.
 */
class TopologyDocumentSchemaTest {

    private val schemaJson = Json.parseToJsonElement(TopologyDocument.JSON_SCHEMA).jsonObject
    private val validator = JsonSchema.fromDefinition(TopologyDocument.JSON_SCHEMA)

    @Test
    fun theSchemaKnowsEveryFieldOfTheModel() {
        assertEquals(emptyList(), TopologyDocumentSchemaDrift.between(schemaJson, TopologyDocument.serializer().descriptor))
    }

    /** The positive control for the model side: a model one release on, checked against today's schema. */
    @Test
    fun aModelThatGainedRenamedOrLostAFieldReds() {
        assertEquals(
            setOf(
                "Lane: the model has `priority`, the schema does not",
                "Group: the model has `ceiling`, the schema does not",
                "Group: the schema has `maxConcurrent`, the model does not",
                "Group: the schema has `appSettings`, the model does not",
            ),
            TopologyDocumentSchemaDrift.between(schemaJson, DriftedDocument.serializer().descriptor).toSet(),
        )
    }

    /** The positive control for the schema side: today's model, checked against a hand-edited schema. */
    @Test
    fun aSchemaThatLostAKeyOrLoosenedReds() {
        val lostAppSettings = schemaJson.editDefinition("Lane") { lane ->
            JsonObject(lane + ("properties" to JsonObject(lane.getValue("properties").jsonObject - "appSettings")))
        }
        val admitsUnknownKeys = schemaJson.editDefinition("ChildTemplate") { JsonObject(it + ("additionalProperties" to JsonPrimitive(true))) }
        val refusesNull = schemaJson.editDefinition("Group") { group ->
            val properties = group.getValue("properties").jsonObject
            JsonObject(group + ("properties" to JsonObject(properties + ("maxConcurrent" to JsonObject(mapOf("type" to JsonPrimitive("integer")))))))
        }
        val model = TopologyDocument.serializer().descriptor
        assertAll(
            { assertEquals(listOf("Lane: the model has `appSettings`, the schema does not"), TopologyDocumentSchemaDrift.between(lostAppSettings, model)) },
            { assertEquals(listOf("ChildTemplate: admits unknown keys, which a strict decode refuses"), TopologyDocumentSchemaDrift.between(admitsUnknownKeys, model)) },
            { assertEquals(listOf("Group.maxConcurrent: the schema refuses null, the model admits it"), TopologyDocumentSchemaDrift.between(refusesNull, model)) },
        )
    }

    /**
     * The positive control for the closed vocabulary: a keyword that checks a value makes the schema
     * refuse what the decoder reads, so it is reported even though every key and type still matches.
     */
    @Test
    fun aSchemaThatChecksAValueReds() {
        fun withKeyword(definition: String, property: String, keyword: String, value: JsonElement) =
            schemaJson.editDefinition(definition) { def ->
                val properties = def.getValue("properties").jsonObject
                val edited = JsonObject(properties.getValue(property).jsonObject + (keyword to value))
                JsonObject(def + ("properties" to JsonObject(properties + (property to edited))))
            }
        val nonEmptyName = withKeyword("Lane", "name", "minLength", JsonPrimitive(1))
        val nonNegativeCeiling = withKeyword("Group", "maxConcurrent", "minimum", JsonPrimitive(0))
        val model = TopologyDocument.serializer().descriptor
        assertAll(
            {
                assertEquals(
                    listOf("#/definitions/Lane/properties/name: `minLength` is outside the shape-only vocabulary"),
                    TopologyDocumentSchemaDrift.between(nonEmptyName, model),
                )
            },
            {
                assertEquals(
                    listOf("#/definitions/Group/properties/maxConcurrent: `minimum` is outside the shape-only vocabulary"),
                    TopologyDocumentSchemaDrift.between(nonNegativeCeiling, model),
                )
            },
            // The rig: the edited schema really refuses a document the decoder reads.
            { assertTrue(decodes(EMPTY_LANE_NAME) && validates(EMPTY_LANE_NAME), "the real schema accepts an empty name") },
            { assertTrue(!JsonSchema.fromJsonElement(nonEmptyName).validate(Json.parseToJsonElement(EMPTY_LANE_NAME), ErrorCollector.EMPTY)) },
        )
    }

    @Test
    fun everyDocumentTheModelWritesValidates() {
        val refused = writtenDocuments().filterNot { validates(it) }
        assertEquals(emptyList(), refused)
    }

    /**
     * Every one-step mutation of every written document — a key added, removed or renamed, or a
     * value replaced by each JSON type — gets the same verdict from the schema and the decoder,
     * with two differences the schema keeps on purpose, both on `maxConcurrent`. A default [Json]
     * reads a quoted integer (`"7"`) as a number, and the schema asks for the number. And draft-07's
     * `integer` takes any number with no fractional part (`7.0`, `1.5e1`), where a default [Json]
     * refuses a decimal point in a `Long`; the schema has no keyword for how a number is written.
     */
    @Test
    fun theSchemaAndTheStrictDecoderAgree() {
        val mutants = writtenDocuments().flatMap { mutantsOf(Json.parseToJsonElement(it)) }
        val verdicts = mutants.map { (what, document) ->
            val text = document.toString()
            Verdict(what, schema = validates(text), decoder = decodes(text))
        }
        val disagreements = verdicts.filter { it.schema != it.decoder }
        val quotedCeilings = disagreements.filter { it.what.endsWith(".maxConcurrent = \"7\"") && it.decoder && !it.schema }
        val pointedCeilings = disagreements.filter {
            (it.what.endsWith(".maxConcurrent = 7.0") || it.what.endsWith(".maxConcurrent = 1.5e1")) && it.schema && !it.decoder
        }
        assertAll(
            // The rig: enough mutants, and both verdicts reached, so agreement is not agreement on one answer.
            { assertTrue(mutants.size > 500, "only ${mutants.size} mutants") },
            { assertTrue(verdicts.count { it.decoder } > 50, "the decoder accepted ${verdicts.count { it.decoder }}") },
            { assertTrue(verdicts.count { !it.decoder } > 200, "the decoder refused ${verdicts.count { !it.decoder }}") },
            { assertTrue(quotedCeilings.isNotEmpty(), "the quoted-integer difference never arose") },
            { assertTrue(pointedCeilings.any { it.what.endsWith("7.0") }, "the decimal-point difference never arose") },
            { assertTrue(pointedCeilings.any { it.what.endsWith("1.5e1") }, "the exponent difference never arose") },
            { assertEquals(emptyList(), disagreements - (quotedCeilings + pointedCeilings).toSet()) },
        )
    }

    private data class Verdict(val what: String, val schema: Boolean, val decoder: Boolean)

    private fun validates(text: String): Boolean = validator.validate(Json.parseToJsonElement(text), ErrorCollector.EMPTY)

    private fun decodes(text: String): Boolean = try {
        Json.decodeFromString(TopologyDocument.serializer(), text)
        true
    } catch (_: IllegalArgumentException) {
        // kotlinx.serialization's SerializationException is an IllegalArgumentException.
        false
    }

    /** One document using every field at least once, nested templates included, written both ways a host might. */
    private fun writtenDocuments(): List<String> {
        val everyField = TopologyDocument(
            root = "pool",
            children = listOf(
                Group(
                    name = "ci",
                    weight = "3",
                    children = listOf(
                        Lane("main", weight = "3/2", maxConcurrent = 0, appSettings = mapOf("match" to "branch:main")),
                        Lane("pr"),
                    ),
                    template = ChildTemplate(
                        weight = "2",
                        maxConcurrent = 4,
                        template = ChildTemplate(maxConcurrent = 1, appSettings = mapOf("split" to "author")),
                        appSettings = mapOf("split" to "repository"),
                    ),
                    maxConcurrent = 8,
                    appSettings = mapOf("match" to "repo:*"),
                ),
                Group("idle", template = ChildTemplate()),
                Group("nested", children = listOf(Group("inner", children = listOf(Lane("leaf"))))),
            ),
        )
        return listOf(
            Json.encodeToString(TopologyDocument.serializer(), everyField),
            Json { encodeDefaults = true }.encodeToString(TopologyDocument.serializer(), everyField),
        )
    }

    private fun mutantsOf(document: JsonElement): List<Pair<String, JsonElement>> = buildList {
        fun visit(path: String, element: JsonElement, replace: (JsonElement) -> JsonElement) {
            when (element) {
                is JsonObject -> {
                    add("$path + unknown" to replace(JsonObject(element + ("unknown" to JsonPrimitive("x")))))
                    element.forEach { (key, value) ->
                        add("$path - $key" to replace(JsonObject(element - key)))
                        add("$path.$key renamed" to replace(JsonObject((element - key) + ("${key}x" to value))))
                        REPLACEMENTS.forEach { r -> add("$path.$key = $r" to replace(JsonObject(element + (key to r)))) }
                        visit("$path.$key", value) { replace(JsonObject(element + (key to it))) }
                    }
                }
                is JsonArray -> element.forEachIndexed { i, value ->
                    visit("$path[$i]", value) { replace(JsonArray(element.toMutableList().also { list -> list[i] = it })) }
                }
                else -> Unit
            }
        }
        visit("$", document) { it }
    }

    private companion object {
        const val EMPTY_LANE_NAME = """{"root":"pool","children":[{"type":"lane","name":""}]}"""

        @OptIn(ExperimentalSerializationApi::class)
        val REPLACEMENTS: List<JsonElement> = listOf(
            JsonNull,
            JsonPrimitive(7),
            JsonPrimitive("x"),
            JsonPrimitive("7"),
            JsonPrimitive(7.0),
            JsonUnquotedLiteral("1.5e1"),
            JsonPrimitive(true),
            JsonObject(emptyMap()),
            JsonArray(emptyList()),
        )

        fun JsonObject.editDefinition(name: String, edit: (JsonObject) -> JsonObject): JsonObject {
            val definitions = getValue("definitions").jsonObject
            return JsonObject(this + ("definitions" to JsonObject(definitions + (name to edit(definitions.getValue(name).jsonObject)))))
        }
    }
}

/**
 * [TopologyDocument] as a later release might write it: [DriftedLane] gained `priority`, and
 * [DriftedGroup] renamed `maxConcurrent` to `ceiling` and lost `appSettings`. Serial names match the
 * real model's, so only the fields differ.
 */
@Serializable
private data class DriftedDocument(val root: String, val children: List<DriftedNode>)

@Serializable
@SerialName("us.tractat.kuilt.heddle.TopologyDocument.Node")
private sealed interface DriftedNode

@Serializable
@SerialName("group")
private data class DriftedGroup(
    val name: String,
    val weight: String = "1",
    val children: List<DriftedNode> = emptyList(),
    val template: ChildTemplate? = null,
    val ceiling: Long? = null,
) : DriftedNode

@Serializable
@SerialName("lane")
private data class DriftedLane(
    val name: String,
    val weight: String = "1",
    val maxConcurrent: Long? = null,
    val appSettings: Map<String, String> = emptyMap(),
    val priority: String = "normal",
) : DriftedNode
