package us.tractat.kuilt.heddle

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece

/**
 * An admin's config file, decoded in whatever format the app reads, becomes a checked
 * [Topology], or a list of every problem in it, each with an address a config page can show.
 */
@Suppress("unused")
internal fun sampleTopologyFromDocument() {
    // As decoded from the file: names and weight text, nothing checked yet.
    val written = TopologyDocument(
        root = "pool",
        children = listOf(
            TopologyDocument.Group(
                name = "acme",
                weight = "3",
                children = listOf(
                    TopologyDocument.Lane("interactive", weight = "3/2"),
                    TopologyDocument.Lane("batch"),
                ),
            ),
            // A template: the app attaches children here while running, each at weight 1.
            TopologyDocument.Group(name = "tenants", template = TopologyDocument.ChildTemplate()),
        ),
    )
    val parsed = Topology.from(written)
    check(parsed is TopologyParse.Valid)
    check(parsed.topology.children.first().weight == Weight.of(3))

    // A typo is reported, not thrown: the second child of `acme` reuses a name.
    val typo = written.copy(
        children = listOf(
            TopologyDocument.Group("acme", children = listOf(TopologyDocument.Lane("batch"), TopologyDocument.Lane("batch"))),
        ),
    )
    val problem = (Topology.from(typo) as TopologyParse.Invalid).problems.single()
    // Addressed by child indices: the root's first child, then that child's second.
    check(problem.path == listOf(0, 1) && problem.names == listOf("pool", "acme", "batch"))
    check(problem.kind == TopologyProblem.Kind.DUPLICATE_NAME)
}

/**
 * A tree written in code: [draft] builds the same checked [Topology] the constructor would, and a
 * mistake throws [TopologyException] naming every problem in the tree.
 */
@Suppress("unused")
internal fun sampleTopologyDraft() {
    val fairness = draft("pool") {
        group("acme", Weight.of(3)) {
            lane("interactive", Weight.of(3, 2))
            // A ceiling: never more than two batch jobs at once, however idle the pool is.
            lane("batch", maxConcurrent = 2)
        }
        group("tenants") { template() }
    }
    check(fairness.children.map { it.name } == listOf("acme", "tenants"))
    check((fairness.children[0] as Topology.Group).children.map { it.maxConcurrent } == listOf(null, 2L))

    // A repeated lane is not built: the whole tree is refused, with every problem in it.
    val refused = try {
        draft("pool") {
            group("acme") {
                lane("batch")
                lane("batch")
            }
        }
        null
    } catch (e: TopologyException) {
        e
    }
    check(refused?.problems?.single()?.kind == TopologyProblem.Kind.DUPLICATE_NAME)
}

/**
 * A reload: [Topology.diff] reads which edges the tree already has from the ledger itself, not
 * from the tree it had before, and lists the steps to the new one in the order they must run.
 */
@Suppress("unused")
internal fun sampleTopologyDiff() {
    val before = draft("pool") {
        group("acme", Weight.of(3)) { lane("batch") }
    }
    // A ledger with supply and no edges yet: the diff prepares the whole tree, then activates it.
    var ledger = EntitlementLedger.bootstrap(before.groupId(), mapOf(ReplicaId("me") to 100L), "boot")
    for (step in Topology.diff(before, ledger, generation = 0)) {
        val patch = when (step) {
            is TopologyStep.Prepare -> ledger.prepare(step.record)
            is TopologyStep.Activate -> ledger.activate(step.edge)
            else -> error("a new tree is only prepared and activated, not $step")
        }
        ledger = ledger.piece(checkNotNull(patch))
    }
    check(Topology.diff(before, ledger, generation = 0).isEmpty())

    // A new weight is a new edge: prepare it, close and retire the old one, then activate.
    val after = draft("pool") {
        group("acme", Weight.of(4)) { lane("batch") }
    }
    val acme = after.groupId("acme")
    val steps = Topology.diff(after, ledger, generation = 1)
    check(
        steps == listOf(
            TopologyStep.Prepare(AttachmentRecord(AttachmentId("pool/acme@4:1#1"), after.groupId(), acme, Weight.of(4))),
            TopologyStep.Close(AttachmentId("pool/acme@3:1#0"), acme),
            TopologyStep.Retire(AttachmentId("pool/acme@3:1#0"), acme),
            TopologyStep.Activate(AttachmentId("pool/acme@4:1#1"), acme),
        ),
    )
}

/**
 * Children the app attaches while running: [Topology.attach] names one by any string and lists the
 * steps that add it, at the weight the group's template gives, and a reload that keeps the template
 * keeps the child.
 */
@Suppress("unused")
internal fun sampleAttachedChildren() {
    val pool = draft("pool") {
        group("tenants") {
            lane("x")
            template(Weight.of(2))
        }
    }
    var ledger = EntitlementLedger.bootstrap(pool.groupId(), mapOf(ReplicaId("me") to 100L), "boot")
    fun apply(steps: List<TopologyStep>) {
        for (step in steps) {
            val patch = when (step) {
                is TopologyStep.Prepare -> ledger.prepare(step.record)
                is TopologyStep.Activate -> ledger.activate(step.edge)
                is TopologyStep.Close -> ledger.close(step.edge)
                is TopologyStep.Retire -> ledger.retire(step.edge)
                is TopologyStep.Reconcile -> error("nothing here carried work")
            }
            ledger = ledger.piece(checkNotNull(patch))
        }
    }
    apply(Topology.diff(pool, ledger, generation = 0))

    // Named like the declared lane `x`, and still its own child: attached names have their own namespace.
    val tenant = pool.attachedChildId(listOf("tenants"), "x")
    check(tenant != pool.groupId("tenants", "x"))
    val attach = pool.attach(listOf("tenants"), "x", ledger, generation = 0)
    check(attach.map { it::class } == listOf(TopologyStep.Prepare::class, TopologyStep.Activate::class))
    check((attach.first() as TopologyStep.Prepare).record.weight == Weight.of(2))
    apply(attach)
    // Asking again is harmless, and a reload that keeps the template keeps the child.
    check(pool.attach(listOf("tenants"), "x", ledger, generation = 0).isEmpty())
    check(Topology.diff(pool, ledger, generation = 0).isEmpty())

    // Detached, it is closed and retired; attached again, it gets a fresh edge.
    apply(pool.detach(listOf("tenants"), "x", ledger))
    check(ledger.lineageOf(tenant) == null)
    check(pool.attach(listOf("tenants"), "x", ledger, generation = 0).first() is TopologyStep.Prepare)
}

/**
 * A group's template in a config file: `maxConcurrent` beside the group caps all its attached
 * children together, and `maxConcurrent` inside the template caps each one on its own.
 */
@Suppress("unused")
internal fun sampleChildTemplateDocument() {
    val text = """
        {"root": "pool", "children": [
          {"type": "group", "name": "repos", "maxConcurrent": 8, "template": {"maxConcurrent": 2}}
        ]}
    """
    val written = Json.decodeFromString<TopologyDocument>(text)
    val repos = (Topology.from(written) as TopologyParse.Valid).topology.children.single() as Topology.Group
    check(repos.maxConcurrent == 8L)
    check(repos.template == Topology.ChildTemplate(Weight.ONE, maxConcurrent = 2L))
}

/**
 * A ledger id read back into the names a config file uses, and those names turned into an id,
 * without a lookup table of your own: [Topology.findPath] and [Topology.findGroupId] are exact
 * inverses, and neither throws.
 */
@Suppress("unused")
internal fun sampleGroupPathRoundTrip() {
    val pool = draft("pool") {
        group("tenants") {
            lane("x")
            template()
        }
    }
    // A declared lane and an attached child share the name `x`, and their paths stay apart.
    val lane = GroupPath.Declared(listOf("tenants", "x"))
    val tenant = GroupPath.Attached(group = listOf("tenants"), name = "x")
    val laneId = checkNotNull(pool.findGroupId(lane))
    val tenantId = checkNotNull(pool.findGroupId(tenant))
    check(laneId == pool.groupId("tenants", "x") && tenantId == pool.attachedChildId(listOf("tenants"), "x"))
    check(laneId != tenantId)

    // Back from an id: the arm says whether the last name is an attached child's.
    check(pool.findPath(laneId) == lane && pool.findPath(tenantId) == tenant)
    check(pool.findPath(tenantId)?.names == listOf("tenants", "x"))
    check(pool.findPath(pool.groupId()) == GroupPath.Declared(emptyList()))

    // Not in this topology: `null`, never an exception.
    check(pool.findGroupId(GroupPath.Declared(listOf("tenants", "y"))) == null)
    check(pool.findGroupId(GroupPath.Attached(listOf("tenants", "x"), "y")) == null)
    check(pool.findPath(GroupId("elsewhere/tenants")) == null)
}

// ── A consumer's own settings in the same file ──────────────────────────────────────────────────

/** The consumer's file: heddle's fields, plus its own `rules` on every node. */
@Serializable
internal data class PoolFile(val root: String, val children: List<PoolNode>)

/** A node of the consumer's file: heddle's shape, plus the consumer's own `rules`. */
@Serializable
internal sealed interface PoolNode {
    val name: String
    val weight: String
    val rules: List<String>
}

@Serializable
@SerialName("group")
internal data class PoolGroup(
    override val name: String,
    override val weight: String = "1",
    val children: List<PoolNode> = emptyList(),
    val template: TopologyDocument.ChildTemplate? = null,
    override val rules: List<String> = emptyList(),
) : PoolNode

@Serializable
@SerialName("lane")
internal data class PoolLane(
    override val name: String,
    override val weight: String = "1",
    override val rules: List<String> = emptyList(),
) : PoolNode

/**
 * A file that carries the consumer's own settings beside the tree: decode it once, strictly, into
 * the consumer's own type, build the [TopologyDocument] from it, and report the consumer's
 * problems in the same list as heddle's, under [TopologyProblem.Kind.CONSUMER].
 */
@Suppress("unused")
internal fun sampleConsumerProblems() {
    val text = """
        {"root": "pool", "children": [
          {"type": "group", "name": "acme", "weight": "3", "children": [
            {"type": "lane", "name": "batch", "rules": ["nightly"]},
            {"type": "lane", "name": "batch", "rules": ["hourly"]}
          ]}
        ]}
    """
    // One decode, under a default `Json`: a key neither heddle nor the app knows is an error.
    val file = Json.decodeFromString<PoolFile>(text)

    fun PoolNode.document(): TopologyDocument.Node = when (this) {
        is PoolGroup -> TopologyDocument.Group(name, weight, children.map { it.document() }, template)
        is PoolLane -> TopologyDocument.Lane(name, weight)
    }
    val document = TopologyDocument(file.root, file.children.map { it.document() })

    // The app's own check, addressed the same way: child indices from the root, in written order.
    fun MutableList<TopologyProblem>.checkRules(nodes: List<PoolNode>, path: List<Int>, names: List<String>) {
        nodes.forEachIndexed { index, node ->
            node.rules.filter { it !in listOf("nightly", "weekly") }.forEach { rule ->
                add(TopologyProblem(path + index, names + node.name, TopologyProblem.Kind.CONSUMER, "no rule is called \"$rule\""))
            }
            if (node is PoolGroup) checkRules(node.children, path + index, names + node.name)
        }
    }
    val ours = buildList { checkRules(file.children, emptyList(), listOf(file.root)) }
    val heddles = (Topology.from(document) as? TopologyParse.Invalid)?.problems.orEmpty()
    val problems = heddles + ours
    // One list, one addressing: the second `batch` is both a duplicate and has an unknown rule.
    check(problems.map { it.path to it.kind } == listOf(listOf(0, 1) to TopologyProblem.Kind.DUPLICATE_NAME, listOf(0, 1) to TopologyProblem.Kind.CONSUMER))

    // Why one strict decode and not two lenient ones: to decode the same file into heddle's type,
    // the app's `rules` key must be ignored, and so is a misspelt `weigth`, which then reads as "1".
    val typo = """{"root": "pool", "children": [{"type": "lane", "name": "batch", "weigth": "3"}]}"""
    check(Json { ignoreUnknownKeys = true }.decodeFromString<TopologyDocument>(typo).children.single().weight == "1")
    val refused = try {
        Json.decodeFromString<PoolFile>(typo)
        null
    } catch (e: SerializationException) {
        e
    }
    check(refused != null)
}

/**
 * An admin page edits the tree that is running: [Topology.toDocument] writes it back out as the
 * document an editor starts from, and [Topology.from] reads the edited document back in.
 */
@Suppress("unused")
internal fun sampleTopologyToDocument() {
    val running = draft("pool") {
        group("acme", Weight.of(3)) {
            lane("interactive", Weight.of(3, 2))
            lane("batch", maxConcurrent = 2)
        }
    }
    val document = running.toDocument()
    // Weights are written the way an admin writes them: a whole number, or a ratio.
    val acme = document.children.single() as TopologyDocument.Group
    check(acme.weight == "3" && acme.children.first().weight == "3/2")
    // Reading it back gives the same tree.
    check(Topology.from(document) == TopologyParse.Valid(running))
}

/**
 * Before applying an edit, [Topology.changesTo] lists what it changes, for an admin to confirm:
 * each change names the node it is at, the way a [TopologyProblem] does.
 */
@Suppress("unused")
internal fun sampleTopologyChanges() {
    val running = draft("pool") {
        group("acme", Weight.of(3)) {
            lane("interactive")
            lane("batch")
        }
        group("hobby") { lane("batch") }
    }
    val edited = draft("pool") {
        group("acme", Weight.of(4)) {
            lane("interactive", maxConcurrent = 2)
        }
        group("hobby") {
            lane("batch")
            lane("nightly")
        }
    }
    check(
        running.changesTo(edited) == listOf(
            TopologyChange.WeightChanged(listOf(0), listOf("pool", "acme"), Weight.of(3), Weight.of(4)),
            TopologyChange.CeilingChanged(listOf(0, 0), listOf("pool", "acme", "interactive"), null, 2L),
            // A removed child is addressed where it was, in the running tree.
            TopologyChange.Removed(listOf(0, 1), listOf("pool", "acme", "batch"), Topology.Lane("batch")),
            TopologyChange.Added(listOf(1, 1), listOf("pool", "hobby", "nightly"), Topology.Lane("nightly")),
        ),
    )
    // Nothing changed, nothing listed.
    check(running.changesTo(running).isEmpty())
}

/**
 * Before saving, an editor warns about the changes that cost a group its history, and refuses a
 * renamed root, from [TopologyChange.saveEffect] rather than from its own list of which changes lose it.
 */
@Suppress("unused")
internal fun sampleTopologyChangeHistory() {
    val running = draft("pool") {
        group("acme", Weight.of(3)) {
            lane("interactive")
            lane("batch")
        }
        group("tenants") { template(Weight.of(2)) }
    }
    val edited = draft("pool") {
        group("acme", Weight.of(3)) {
            lane("interactive", maxConcurrent = 2)
            lane("nightly")
        }
        // A new template ceiling keeps the attached children's history; a new weight would not.
        group("tenants") { template(Weight.of(2), maxConcurrent = 4) }
    }
    val changes = running.changesTo(edited)
    check(changes.none { it.saveEffect == TopologyChange.SaveEffect.NEW_TREE })
    // Of four changes, only the removal of batch costs anyone their history.
    val warnings = changes.filter { it.saveEffect == TopologyChange.SaveEffect.LOST }
    check(changes.size == 4 && warnings.map { it.names } == listOf(listOf("pool", "acme", "batch")))

    // A renamed root is a new tree, which apply throws on, so the save is refused, not warned about.
    val renamed = draft("farm") { lane("batch") }
    check(running.changesTo(renamed).first().saveEffect == TopologyChange.SaveEffect.NEW_TREE)
}

/**
 * An admin page edits the running tree as a document, one path-addressed edit at a time, and
 * before saving warns with what the edited tree changes against the one it loaded.
 */
@Suppress("unused")
internal fun sampleTopologyDocumentEdits() {
    val running = draft("pool") {
        group("acme", Weight.of(3)) {
            lane("interactive")
            lane("batch")
        }
        group("hobby") { lane("batch") }
    }
    var document = running.toDocument()

    // A path is child indices, as on a TopologyProblem: [0, 1] is acme's batch lane.
    val reweighted = document.setWeight(listOf(0, 1), "2")
    check(reweighted is TopologyEdit.Edited && reweighted.history == TopologyEdit.History.SHARE_RESTARTS)
    document = reweighted.document

    // history is what one edit does: a rename replaces hobby, and so does renaming it back.
    val renamed = document.rename(listOf(1), "hobbyists")
    check(renamed is TopologyEdit.Edited && renamed.history == TopologyEdit.History.REPLACED)
    val back = renamed.document.rename(listOf(1), "hobby")
    check(back is TopologyEdit.Edited && back.history == TopologyEdit.History.REPLACED)
    document = back.document

    // A template lets the app attach children to hobby while it runs, here two levels deep.
    // Adding one costs nobody history; removing it later would drain the attached children.
    val attaching = document.setTemplate(listOf(1), TopologyDocument.ChildTemplate("2", template = TopologyDocument.ChildTemplate()))
    check(attaching is TopologyEdit.Edited && attaching.history == TopologyEdit.History.KEPT)
    document = attaching.document

    // An edit that would give two siblings one name is refused, naming the sibling that has it.
    val refused = document.addChild(listOf(0), TopologyDocument.Lane("batch"))
    check(refused == TopologyEdit.DuplicateName(listOf(0, 1), "batch"))

    // Dragging interactive below batch reorders acme's children, which costs nobody history.
    // The index counts them with interactive taken out, so 1 is the end.
    val dragged = document.move(listOf(0, 0), parent = listOf(0), index = 1)
    check(dragged is TopologyEdit.Edited && dragged.path == listOf(0, 1) && dragged.history == TopologyEdit.History.KEPT)

    // The warning before saving compares with the tree the editor loaded: the round trip is gone.
    val candidate = Topology.from(document)
    check(candidate is TopologyParse.Valid)
    val attached = Topology.ChildTemplate(Weight.of(2), template = Topology.ChildTemplate(Weight.ONE))
    check(
        running.changesTo(candidate.topology) ==
            listOf(
                TopologyChange.WeightChanged(listOf(0, 1), listOf("pool", "acme", "batch"), Weight.ONE, Weight.of(2)),
                TopologyChange.TemplateAdded(listOf(1), listOf("pool", "hobby"), attached),
            ),
    )
}

/**
 * An app keeps its own settings on each node, such as the rule that routes work to a lane and the
 * key a template splits by. The edits carry them with the node, heddle never reads them, and
 * [appSettingsChangesTo] lists what the edits did to them.
 */
@Suppress("unused")
internal fun sampleAppSettings() {
    val text = """
        {"root": "pool", "children": [
          {"type": "group", "name": "ci", "appSettings": {"match": "push"},
           "template": {"weight": "2", "appSettings": {"split": "repository"}}, "children": [
            {"type": "lane", "name": "main", "appSettings": {"match": "branch:main"}}
          ]},
          {"type": "group", "name": "hobby", "children": [{"type": "lane", "name": "nightly"}]}
        ]}
    """
    val stored = Json.decodeFromString<TopologyDocument>(text)

    // A move takes main's match rule along, and a new rule is one more edit that costs no history.
    val moved = stored.move(listOf(0, 0), listOf(1), 0)
    check(moved is TopologyEdit.Edited)
    val ruled = moved.document.setAppSettings(listOf(1, 1), mapOf("match" to "cron"))
    check(ruled is TopologyEdit.Edited && ruled.history == TopologyEdit.History.KEPT)
    val edited = ruled.document
    check((edited.children[1] as TopologyDocument.Group).children[0] == TopologyDocument.Lane("main", appSettings = mapOf("match" to "branch:main")))

    // heddle reads none of it: the checked tree holds no settings, so toDocument writes none.
    // An editor starts from the document it stored.
    val running = Topology.from(edited)
    check(running is TopologyParse.Valid)
    check(running.topology.toDocument().children[0] == TopologyDocument.Group("ci", template = TopologyDocument.ChildTemplate("2")))

    // Nodes are matched by their names from the root, as changesTo matches them: main moved, so
    // its rule is removed where it was and added where it is. The list is in document order, ci's
    // before hobby's. A template's settings would come back at its group's path, at depth 1.
    check(
        stored.appSettingsChangesTo(edited) == listOf(
            AppSettingsChange.Removed(listOf(0, 0), listOf("pool", "ci", "main"), 0, "match", "branch:main"),
            AppSettingsChange.Added(listOf(1, 0), listOf("pool", "hobby", "main"), 0, "match", "branch:main"),
            AppSettingsChange.Added(listOf(1, 1), listOf("pool", "hobby", "nightly"), 0, "match", "cron"),
        ),
    )
}

/**
 * A tree editor turns a lane into a group and back, one edit each way, and the node keeps its
 * name, weight, ceiling, settings and history.
 */
@Suppress("unused")
internal fun sampleTopologyKindEdits() {
    val stored = TopologyDocument(
        "pool",
        listOf(TopologyDocument.Lane("ci", "2", maxConcurrent = 4L, appSettings = mapOf("match" to "push"))),
    )
    val running = Topology.from(stored)
    check(running is TopologyParse.Valid)

    // ci becomes a group with nothing in it yet, keeping everything the lane had.
    val grown = stored.laneToGroup(listOf(0))
    check(grown is TopologyEdit.Edited && grown.history == TopologyEdit.History.KEPT)
    check(grown.document.children[0] == TopologyDocument.Group("ci", "2", maxConcurrent = 4L, appSettings = mapOf("match" to "push")))

    // An empty group is a problem until a child or a template fills it; here, one per repository.
    val split = grown.document.setTemplate(listOf(0), TopologyDocument.ChildTemplate())
    check(split is TopologyEdit.Edited)
    val candidate = Topology.from(split.document)
    check(candidate is TopologyParse.Valid)
    // Saving it costs nobody history: ci keeps its edge and the share it has had.
    val changes = running.topology.changesTo(candidate.topology)
    check(
        changes == listOf(
            TopologyChange.LaneBecameGroup(listOf(0), listOf("pool", "ci")),
            TopologyChange.TemplateAdded(listOf(0), listOf("pool", "ci"), Topology.ChildTemplate(Weight.ONE)),
        ),
    )
    check(changes.all { it.saveEffect == TopologyChange.SaveEffect.KEPT })

    // Back to a lane only once it is empty again, so nothing beneath it goes unannounced.
    check(split.document.groupToLane(listOf(0)) == TopologyEdit.NotEmpty(listOf(0)))
    val emptied = split.document.setTemplate(listOf(0), null)
    check(emptied is TopologyEdit.Edited && emptied.history == TopologyEdit.History.DRAINS)
    val shrunk = emptied.document.groupToLane(listOf(0))
    check(shrunk is TopologyEdit.Edited && shrunk.document == stored)
}

/**
 * A host whose config file holds a heddle tree under its own key points its schema at heddle's, so
 * an editor completes and checks the tree before it is deployed.
 */
@Suppress("unused")
internal fun sampleTopologyDocumentJsonSchema() {
    // The host's schema: its own keys, and the tree under `scheduling`. The `$ref` names heddle's
    // schema as a document of its own, here a file written beside this one; the copy at a release's
    // tag works as well. Pasting the schema inline under the key would break its own references.
    val hostSchema = $$"""
        {
          "$schema": "http://json-schema.org/draft-07/schema#",
          "type": "object",
          "properties": {
            "region": {"type": "string"},
            "scheduling": {"$ref": "topology-document.schema.json"}
          }
        }
    """
    // The text to write to that file is the schema itself.
    val written = TopologyDocument.JSON_SCHEMA
    check(Json.parseToJsonElement(hostSchema).jsonObject.getValue("properties").jsonObject.containsKey("scheduling"))

    // It names the document's two keys and refuses any other, as a strict decode does.
    val schema = Json.parseToJsonElement(written).jsonObject
    check(schema.getValue("required") == JsonArray(listOf(JsonPrimitive("root"), JsonPrimitive("children"))))
    check(schema.getValue("additionalProperties") == JsonPrimitive(false))
}
