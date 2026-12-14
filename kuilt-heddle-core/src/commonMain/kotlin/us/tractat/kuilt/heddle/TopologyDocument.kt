@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.heddle

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The fair-share tree exactly as an admin wrote it, before anything is checked.
 *
 * This is the form a config file decodes into, in whatever format the consumer reads. It checks no
 * values, so a wrong value — an empty or repeated name, bad weight text, an empty group — never
 * fails the decode. A config page reads one, hands it to [Topology.from], and gets either a checked
 * [Topology] or every problem at once, each with an address it can point at.
 *
 * Weights are text, as written: a whole number (`"3"`) or a ratio (`"3/2"`). Keeping them as text
 * here is what lets a bad weight be reported beside the other problems instead of aborting the
 * decode.
 *
 * Whether a document of the wrong *shape* decodes is up to the consumer's format, not to heddle.
 * Under a default `Json`, a weight written as a bare number (`"weight": 3`) and a misspelt key
 * (`"weigth"`) both throw before [Topology.from] runs. In JSON, quote weights, or decode with
 * `Json { isLenient = true }`, which reads a bare `3` as the text `"3"`.
 *
 * **An app's own settings ride along.** [Group], [Lane] and [ChildTemplate] each carry
 * `appSettings`, a string map that heddle stores and never reads: the place for whatever the app
 * keeps per node, such as the rule that routes work to a lane or the key a template splits by. The
 * edits carry it with the node ([setAppSettings] sets it), [Topology.from] ignores it, and
 * [appSettingsChangesTo] lists what changed in it between two documents. The root has none; keep
 * tree-wide keys in the app's own file around the document.
 *
 * An empty map is never encoded, even under `encodeDefaults = true`, so a document with no settings
 * reads and writes exactly as it did before they existed. A non-empty one does not reach an older
 * kuilt intact: a strict decode refuses the unknown `appSettings` key, and one with
 * `ignoreUnknownKeys` drops the settings silently, so a document written back from there has lost
 * them.
 *
 * @property root the name of the group at the top of the tree.
 * @property children the root's children, in the order written.
 * @sample us.tractat.kuilt.heddle.sampleTopologyFromDocument
 * @sample us.tractat.kuilt.heddle.sampleAppSettings
 */
@Serializable
public data class TopologyDocument(public val root: String, public val children: List<Node>) {

    public companion object {
        /**
         * A JSON Schema (draft-07) for a document's file form, for editor completion and validation
         * before the file is deployed. It reads YAML as well as JSON, since the tree is the same.
         *
         * It describes the tree alone, so a host's own schema embeds it under its own key with
         * `$ref`. Each release's copy is the file `kuilt-heddle-core/schema/topology-document.schema.json`
         * at that release's tag, which is the stable URL to point a `$ref` at:
         *
         * `https://raw.githubusercontent.com/tractat-us/kuilt/v<version>/kuilt-heddle-core/schema/topology-document.schema.json`
         *
         * This property is the same text, for a host that writes the schema out itself or checks a
         * file at runtime; the build fails while the two differ.
         *
         * **The shape is the strict decoder's.** It accepts exactly the keys a default `Json` decodes,
         * with a node's kind in `type` (`"group"` or `"lane"`), and refuses any other key, as a strict
         * decode does. Schema and decoder agree on a document's shape with two deliberate
         * differences, both on `maxConcurrent`. A default `Json` also takes a quoted number (`"8"`),
         * which the schema refuses. And the schema takes a number written with a decimal point
         * (`8.0`, `1.5e1`), which a default `Json` refuses: draft-07 has no keyword for how a number
         * is written. Write it as a plain integer and both accept it. Like the decoder, the schema
         * checks no values: a repeated name or bad weight text passes it, and [Topology.from]
         * reports those at their addresses. Weights are strings, so quote them in YAML too
         * (`weight: "3"`), or an editor marks a bare `3`.
         *
         * Decoding with `ignoreUnknownKeys`, `isLenient` or another `classDiscriminator` changes the
         * shape this schema describes.
         *
         * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentJsonSchema
         */
        public val JSON_SCHEMA: String = TOPOLOGY_DOCUMENT_JSON_SCHEMA
    }

    /** A child of a group: another [Group], or a [Lane] that work is charged to. */
    @Serializable
    public sealed interface Node {
        /** The child's name, unique among its siblings once checked. */
        public val name: String

        /** The child's share relative to its siblings, as text: `"3"` or `"3/2"`. */
        public val weight: String

        /** The most leases open beneath this child at once, or `null` for no ceiling; see [Topology.Node.maxConcurrent]. */
        public val maxConcurrent: Long?

        /** The app's own settings for this child, which heddle never reads; empty for none. See [TopologyDocument]. */
        public val appSettings: Map<String, String>
    }

    /**
     * A group of children that share its slice between them.
     *
     * @property template what each child the consumer attaches while running gets, or `null` when
     *   the group has only the [children] written here. A group with a template may declare no
     *   children of its own. `template: {}` attaches children at weight 1 with no ceiling.
     *   **Migrating from v0.7.4:** `runtimeChildren: "1"` is now `template: { weight: "1" }`. A
     *   strict decode refuses the old key; a lenient one (`ignoreUnknownKeys`) drops it silently,
     *   and a group that also declares children then loses its attached children without a
     *   problem, so decode strictly.
     * @property maxConcurrent the group's ceiling, over all its children together; `null` for none.
     * @property appSettings the app's own settings for this group, which heddle never reads. See
     *   [TopologyDocument].
     * @sample us.tractat.kuilt.heddle.sampleChildTemplateDocument
     */
    @Serializable
    @SerialName("group")
    public data class Group(
        override val name: String,
        override val weight: String = "1",
        public val children: List<Node> = emptyList(),
        public val template: ChildTemplate? = null,
        override val maxConcurrent: Long? = null,
        @IntroducedAt("0.7.8") @EncodeDefault(EncodeDefault.Mode.NEVER) override val appSettings: Map<String, String> = emptyMap(),
    ) : Node

    /**
     * A group's template for its attached children, as written; see [Topology.ChildTemplate].
     *
     * @property weight each attached child's share, as text: `"3"` or `"3/2"`.
     * @property maxConcurrent the ceiling on **each** attached child, not on all of them together;
     *   `null` for none. The group's own [Group.maxConcurrent] caps them all together.
     * @property template what each child attached beneath an attached child gets, or `null` when
     *   every attached child is a leaf: `template: { weight: "2", template: { weight: "1" } }`
     *   attaches repositories at weight 2 and authors beneath each at weight 1. A problem in it is
     *   reported at the group's path, as one in this template is. See [Topology.ChildTemplate.template].
     * @property appSettings the app's own settings for each child attached at this level, which
     *   heddle never reads: where a split key sits, since an attached child is not in the document.
     *   [appSettingsChangesTo] reports a change here at the group's path, at this level's depth.
     */
    @Serializable
    public data class ChildTemplate(
        public val weight: String = "1",
        public val maxConcurrent: Long? = null,
        @IntroducedAt("0.7.7") public val template: ChildTemplate? = null,
        @IntroducedAt("0.7.8") @EncodeDefault(EncodeDefault.Mode.NEVER) public val appSettings: Map<String, String> = emptyMap(),
    )

    /**
     * A leaf of the tree: work is charged here.
     *
     * @property maxConcurrent the lane's ceiling; `null` for none.
     * @property appSettings the app's own settings for this lane, which heddle never reads. See
     *   [TopologyDocument].
     */
    @Serializable
    @SerialName("lane")
    public data class Lane(
        override val name: String,
        override val weight: String = "1",
        @IntroducedAt("0.7.5") override val maxConcurrent: Long? = null,
        @IntroducedAt("0.7.8") @EncodeDefault(EncodeDefault.Mode.NEVER) override val appSettings: Map<String, String> = emptyMap(),
    ) : Node
}
