@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.heddle

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * The tree you write in a config file: who shares the pool, and in what proportions.
 *
 * A `Topology` names a [root] group and nests [Group]s and [Lane]s beneath it, each with a
 * [Weight] relative to its siblings — `acme` gets three parts to `hobby`'s one, and inside `acme`
 * the interactive lane gets three halves of the batch lane's share. Lanes are where work is
 * charged; groups only divide their slice between their children.
 *
 * A `Topology` that exists is valid. Every construction path — the constructor, `copy`, and a
 * decode through the generated serializer — runs the same check, and throws [TopologyException]
 * naming every problem at once. Because the tree is nested, it cannot express a cycle or a child
 * with two parents. What remains to check is that every name is non-empty and unique among its siblings,
 * that every group has a child to give its share to, and that no ceiling is negative.
 *
 * The check runs once, at construction, against the lists you pass. Pass lists you will not mutate
 * afterwards: a list changed after the check is a tree nothing has checked.
 *
 * When the tree comes from an admin, decode a [TopologyDocument] instead and call [from]: that path
 * never throws, and returns every problem with an address a config page can point at.
 *
 * **A rename or a move is a delete plus an add.** A child is identified by its name and its place
 * in the tree, so renaming one, or moving it under another group, retires the old child and starts
 * a new one. The new child begins with no fairness history.
 *
 * The same name may appear at different depths: `acme/batch` and `hobby/batch` are different
 * children.
 *
 * Its encoded shape, [Node] and [ChildTemplate] included, is part of [LocalHeddleSnapshot]'s
 * format 1, which stores the topology an engine last applied: a field added here takes a default,
 * and any other change needs a frozen surrogate there first. [Group.template] is stored as
 * `template`, the key a config uses too (#3454 review); v0.7.4 stored `runtimeChildren`, in its
 * own layout this release does not read.
 *
 * @property root the name of the group at the top of the tree.
 * @property children the root's children, in the order written.
 * @sample us.tractat.kuilt.heddle.sampleTopologyFromDocument
 */
@Serializable
public data class Topology(public val root: String, public val children: List<Node>) {

    init {
        val problems = problems(root, children)
        if (problems.isNotEmpty()) throw TopologyException(problems)
    }

    /**
     * This tree written back out as a document, with no app settings in it: the form an editor
     * starts from when its app keeps nothing in `appSettings`. An app that uses `appSettings` starts
     * from the document it stored instead, and keeps as `startedFrom` the topology
     * `Topology.from(stored)` checks.
     *
     * The two forms are exact inverses on a valid tree: `Topology.from(t.toDocument())` is
     * [TopologyParse.Valid] with a topology equal to `t`. Every weight is written as the text
     * [from] reads — `"3"` for a whole number, `"3/2"` for a ratio, always in lowest terms — and
     * every child, template and ceiling is kept, in the order written.
     *
     * **It writes no app settings.** A [Topology] never holds a document's `appSettings`
     * ([Topology.from] ignores them), so a document that goes to a [Topology] and back has lost
     * them. That is why such an app does not start from this one.
     *
     * @sample us.tractat.kuilt.heddle.sampleTopologyToDocument
     */
    public fun toDocument(): TopologyDocument = TopologyDocument(root, children.map { it.written() })

    /** A child of a group: another [Group], or a [Lane] that work is charged to. */
    @Serializable
    public sealed interface Node {
        /** The child's name, unique among its siblings. */
        public val name: String

        /** The child's share relative to its siblings. */
        public val weight: Weight

        /**
         * The most leases that may be open beneath this child at once, or `null` for no ceiling.
         * `0` pauses it: nothing beneath it is picked. Never negative. A [LocalHeddle] running this
         * topology picks nothing beneath a child whose open leases have reached it, and keeps the
         * child demanding at its parent, so it holds its ceiling while it has work; it refuses no charge for work already
         * running there. [LocalHeddle.explain] tells a leaf waiting on it
         * [WaitExplanation.AtCeiling].
         *
         * @sample us.tractat.kuilt.heddle.sampleConcurrencyCeiling
         */
        public val maxConcurrent: Long?
    }

    /**
     * A group of children that divide its slice between them.
     *
     * @property children the children declared in the config, in the order written.
     * @property template set when the consumer attaches children to this group while running, and
     *   what each attached child gets; `null` when the group has only its declared [children]. A
     *   group with a template may declare none. An attached child is a leaf unless the template
     *   carries a [template][ChildTemplate.template] of its own: then it is a group, and the consumer
     *   attaches children beneath it in turn ([GroupPath.Nested]). Everything below an attached
     *   child is attached.
     * @property maxConcurrent the most leases open beneath this group at once, counted across all
     *   its children; `null` for no ceiling, `0` to pause it.
     */
    @Serializable
    @SerialName("group")
    public data class Group(
        override val name: String,
        @Serializable(with = TopologyWeightSerializer::class) override val weight: Weight,
        public val children: List<Node>,
        public val template: ChildTemplate? = null,
        override val maxConcurrent: Long? = null,
    ) : Node

    /**
     * A leaf of the tree: work is charged here.
     *
     * @property maxConcurrent the most leases open on this lane at once; `null` for no ceiling,
     *   `0` to pause it.
     */
    @Serializable
    @SerialName("lane")
    public data class Lane(
        override val name: String,
        @Serializable(with = TopologyWeightSerializer::class) override val weight: Weight = Weight.ONE,
        @IntroducedAt("0.7.5") override val maxConcurrent: Long? = null,
    ) : Node

    /**
     * A group's template for the children the consumer attaches to it while running
     * ([LocalHeddle.attach]). Every attached child gets [weight] and [maxConcurrent]. Its name is
     * an opaque string the consumer chooses: heddle attaches no meaning to it.
     *
     * With a [template] of its own, each attached child is a group: the consumer attaches children
     * beneath it, each getting what that template gives, and the attached child itself is never
     * leased. Templates nest as deep as the consumer's tree does: `kind → repository → author` is a
     * declared `kind` whose template's template is the authors'. Weights are per template, so every
     * repository weighs the same beside its siblings, and every author beside the other authors of
     * its repository.
     *
     * @property weight each attached child's share relative to its siblings, declared or attached.
     * @property maxConcurrent the most leases open on **each** attached child at once, not on all
     *   of them together; `null` for no ceiling, `0` to pause every one. Never negative. The
     *   group's own [Group.maxConcurrent] caps them all together. On a template with a [template],
     *   it caps all the leases beneath each attached child together.
     * @property template what each child attached beneath an attached child gets, or `null` when
     *   every attached child is a leaf. A snapshot written before this field existed decodes as
     *   `null`, and a `null` one is left out of the encoding, so those bytes do not change.
     * @sample us.tractat.kuilt.heddle.sampleTemplateCeiling
     * @sample us.tractat.kuilt.heddle.sampleNestedAttach
     */
    @Serializable
    public data class ChildTemplate(
        // No default on weight: `encodeDefaults = false` would then drop `"weight":"1"`, and the
        // snapshot goldens always carry it.
        @Serializable(with = TopologyWeightSerializer::class) public val weight: Weight,
        public val maxConcurrent: Long? = null,
        @IntroducedAt("0.7.7") public val template: ChildTemplate? = null,
    )

    public companion object {

        /**
         * Checks an admin's [document]. Never throws: returns the [Topology] it describes, or
         * every problem in it, in the order a reader meets them walking the tree top to bottom.
         *
         * Every subtree is walked, including one beneath a child whose own name is empty or a
         * duplicate: a [TopologyProblem] is addressed by child indices, which stay unique when the
         * names do not.
         */
        public fun from(document: TopologyDocument): TopologyParse {
            val problems = documentProblems(document.root, document.children)
            return if (problems.isEmpty()) {
                TopologyParse.Valid(Topology(document.root, document.children.map { it.checked() }))
            } else {
                TopologyParse.Invalid(problems)
            }
        }

        /**
         * The problems a [Topology] with this [root] and these [children] would have; empty when it
         * is valid. The same walk, in the same order, as [from].
         */
        public fun problems(root: String, children: List<Node>): List<TopologyProblem> =
            documentProblems(root, children.map { it.written() })
    }
}

/** The outcome of [Topology.from]: a checked tree, or everything wrong with the document. */
public sealed interface TopologyParse {

    /** The document was valid. */
    public data class Valid(public val topology: Topology) : TopologyParse

    /**
     * The document had at least one problem; [problems] lists every one, in walk order.
     */
    public data class Invalid(public val problems: List<TopologyProblem>) : TopologyParse
}

/**
 * One thing wrong with a topology, addressed so a config page can show it beside the right line.
 *
 * The address is [path]: the child indices from the root down to the node the problem concerns,
 * counted from zero in the order written. `[]` is the root itself and `[0, 2]` is the third child
 * of the root's first child. Indices are unique among siblings, so two children with the same name,
 * or with no name at all, still have different addresses, and a child literally named `#3` or
 * `a/b` can never be mistaken for an index or for two levels.
 *
 * A problem about a child's name or weight and a problem about that same child as a group (an empty
 * group, a bad weight in its template) share its path; problems at one path are told apart by [kind] and [detail].
 *
 * @property path the child indices from the root to the node this problem concerns; `[]` is the
 *   root. Every index is `>= 0`.
 * @property names the names along [path] for display, starting with the root's, so it always holds
 *   one more entry than [path]. A name may be `""` or repeat a sibling's: use [path], never
 *   [names], to identify the node.
 * @property kind what kind of problem this is.
 * @property detail a sentence for a person, naming the offending text.
 */
public data class TopologyProblem(
    public val path: List<Int>,
    public val names: List<String>,
    public val kind: Kind,
    public val detail: String,
) {
    init {
        require(path.all { it >= 0 }) { "a child index is never negative: $path" }
        require(names.size == path.size + 1) { "names holds the root's plus one per index: $names for $path" }
    }

    /**
     * The kinds of problem a topology can have: the kinds [Topology.from] finds, and [CONSUMER] for
     * the app's own.
     */
    public enum class Kind {
        /** A name is the empty string. */
        EMPTY_NAME,

        /** A name is already used by an earlier sibling. */
        DUPLICATE_NAME,

        /** A group has no children and no template to attach any by. */
        EMPTY_GROUP,

        /** A weight is not a positive whole number or ratio, such as `"3"` or `"3/2"`. */
        INVALID_WEIGHT,

        /**
         * A `maxConcurrent` ceiling is negative. `0` is not a problem: it pauses the node. Reported
         * at the node's own path, or at the group's path for the ceiling in its template or in a
         * template nested in it.
         */
        NEGATIVE_MAX_CONCURRENT,

        /**
         * A problem the app found in its own settings for a node, kept in the same file as the
         * tree, so that one list holds everything wrong with the file. Heddle never reports this
         * kind: the app builds the problem with the node's [TopologyProblem.path] and puts it in the list itself.
         *
         * @sample us.tractat.kuilt.heddle.sampleConsumerProblems
         */
        CONSUMER,
    }

    /** One line: the address, the kind and the detail. */
    internal fun render(): String {
        val shown = names.joinToString(" / ") { quoted(it) }
        return "$path ($shown): $kind: $detail"
    }
}

/** Thrown when a [Topology] would hold [problems]; its message lists every one, one per line. */
public class TopologyException(public val problems: List<TopologyProblem>) :
    IllegalArgumentException(problems.joinToString("\n") { it.render() })

/**
 * Writes a [Weight] as the text an admin writes: `"3"` for a whole number, `"3/2"` for a ratio.
 *
 * Decoding accepts exactly what [Topology.from] accepts — digits, optionally `/` and more digits,
 * naming a positive ratio — and reduces it, so `"2/4"` reads as `1/2`. Anything else is a
 * [SerializationException].
 */
public object TopologyWeightSerializer : KSerializer<Weight> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("us.tractat.kuilt.heddle.TopologyWeight", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Weight) {
        encoder.encodeString(value.text())
    }

    override fun deserialize(decoder: Decoder): Weight {
        val text = decoder.decodeString()
        return parseWeightText(text) ?: throw SerializationException("Not a weight: ${quoted(text)}")
    }
}

// ── one walk, shared by both forms ──────────────────────────────────────────────────────────────

private fun Weight.text(): String = if (denominator == 1L) "$numerator" else "$numerator/$denominator"

/** The weight [text] names, or `null`: digits, optionally `/` and digits, a positive ratio. */
internal fun parseWeightText(text: String): Weight? {
    val parts = text.split('/')
    if (parts.size > 2 || parts.any { part -> part.isEmpty() || part.any { it !in '0'..'9' } }) return null
    val numerator = parts[0].toLongOrNull() ?: return null
    val denominator = if (parts.size == 2) parts[1].toLongOrNull() ?: return null else 1L
    return if (numerator > 0L && denominator > 0L) Weight.of(numerator, denominator) else null
}

/** A name for a one-line message: quoted, with line breaks escaped so one problem stays one line. */
private fun quoted(name: String): String =
    "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""

private fun Topology.Node.written(): TopologyDocument.Node = when (this) {
    is Topology.Group -> TopologyDocument.Group(
        name,
        weight.text(),
        children.map { it.written() },
        template?.written(),
        maxConcurrent,
    )
    is Topology.Lane -> TopologyDocument.Lane(name, weight.text(), maxConcurrent)
}

private fun Topology.ChildTemplate.written(): TopologyDocument.ChildTemplate =
    TopologyDocument.ChildTemplate(weight.text(), maxConcurrent, template?.written())

/** Only called once [documentProblems] is empty, so every weight text parses. */
private fun TopologyDocument.Node.checked(): Topology.Node = when (this) {
    is TopologyDocument.Group -> Topology.Group(
        name,
        checkedWeight(weight),
        children.map { it.checked() },
        template?.checked(),
        maxConcurrent,
    )
    is TopologyDocument.Lane -> Topology.Lane(name, checkedWeight(weight), maxConcurrent)
}

private fun TopologyDocument.ChildTemplate.checked(): Topology.ChildTemplate =
    Topology.ChildTemplate(checkedWeight(weight), maxConcurrent, template?.checked())

private fun checkedWeight(text: String): Weight =
    checkNotNull(parseWeightText(text)) { "weight ${quoted(text)} passed the check but does not parse" }

private fun documentProblems(root: String, children: List<TopologyDocument.Node>): List<TopologyProblem> =
    buildList {
        val at = Address(emptyList(), listOf(root))
        if (root.isEmpty()) add(at.problem(TopologyProblem.Kind.EMPTY_NAME, "the root has no name"))
        walkGroup(at, children, template = null)
    }

/**
 * Where a node sits: its child indices from the root, and the names along the way for display. The
 * one addressing [TopologyProblem] and [TopologyChange] share.
 */
internal class Address(val path: List<Int>, val names: List<String>) {
    fun child(index: Int, name: String): Address = Address(path + index, names + name)
    fun problem(kind: TopologyProblem.Kind, detail: String): TopologyProblem = TopologyProblem(path, names, kind, detail)
}

private fun MutableList<TopologyProblem>.walkGroup(
    group: Address,
    children: List<TopologyDocument.Node>,
    template: TopologyDocument.ChildTemplate?,
) {
    var level = 1
    var nested = template
    while (nested != null) {
        checkTemplate(group, nested, level)
        nested = nested.template
        level++
    }
    if (children.isEmpty() && template == null) {
        add(group.problem(TopologyProblem.Kind.EMPTY_GROUP, "the group has no children and no template to attach any by"))
    }
    // Looked up by name only; problems are emitted in index order, never in map order.
    val firstIndexOf = HashMap<String, Int>()
    children.forEachIndexed { index, child ->
        val at = group.child(index, child.name)
        if (child.name.isEmpty()) {
            add(at.problem(TopologyProblem.Kind.EMPTY_NAME, "the child has no name"))
        } else {
            val first = firstIndexOf.getOrPut(child.name) { index }
            if (first != index) {
                add(at.problem(TopologyProblem.Kind.DUPLICATE_NAME, "${quoted(child.name)} already names child $first"))
            }
        }
        if (parseWeightText(child.weight) == null) {
            add(at.problem(TopologyProblem.Kind.INVALID_WEIGHT, "weight ${quoted(child.weight)} $NOT_A_WEIGHT"))
        }
        val ceiling = child.maxConcurrent
        if (ceiling != null && ceiling < 0L) {
            add(at.problem(TopologyProblem.Kind.NEGATIVE_MAX_CONCURRENT, "maxConcurrent $ceiling $NEGATIVE_CEILING"))
        }
        if (child is TopologyDocument.Group) {
            walkGroup(at, child.children, child.template)
        }
    }
}

/**
 * The problems in one [template] of [group]'s chain, [level] `1` being the group's own, each reported
 * at the group's address: a nested template has no node of its own to point at.
 */
private fun MutableList<TopologyProblem>.checkTemplate(group: Address, template: TopologyDocument.ChildTemplate, level: Int) {
    val label = when (level) {
        1 -> "template"
        2 -> "nested template"
        else -> "nested template at level $level"
    }
    if (parseWeightText(template.weight) == null) {
        add(group.problem(TopologyProblem.Kind.INVALID_WEIGHT, "$label weight ${quoted(template.weight)} $NOT_A_WEIGHT"))
    }
    val ceiling = template.maxConcurrent
    if (ceiling != null && ceiling < 0L) {
        add(group.problem(TopologyProblem.Kind.NEGATIVE_MAX_CONCURRENT, "$label maxConcurrent $ceiling $NEGATIVE_CEILING"))
    }
}

private const val NOT_A_WEIGHT = "is not a positive whole number or ratio, such as \"3\" or \"3/2\""

private const val NEGATIVE_CEILING = "is negative; write 0 to pause, or leave it out for no ceiling"
