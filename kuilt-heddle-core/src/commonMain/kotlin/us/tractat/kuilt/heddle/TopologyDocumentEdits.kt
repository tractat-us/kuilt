package us.tractat.kuilt.heddle

import us.tractat.kuilt.heddle.TopologyDocument.Group
import us.tractat.kuilt.heddle.TopologyDocument.Lane
import us.tractat.kuilt.heddle.TopologyDocument.Node

/**
 * The outcome of one edit of a [TopologyDocument]: the edited document, or why the edit was
 * refused. An edit never throws, and a refused edit changes nothing.
 *
 * **Addressed the way [TopologyProblem] and [TopologyChange] are.** An edit names its node by
 * child indices from the root down, counted from zero in the order written: `[]` is the root and
 * `[0, 2]` is the third child of the root's first child. So the path a [Topology.from] problem
 * comes back with is the path to edit, with nothing to translate, and a document that is invalid
 * while it is being edited, with two children of one name or a child with none, still has an
 * address for every node.
 *
 * An index names a place, not a node, so a removal or a move shifts the later siblings of the
 * node it takes out. [Edited.path] says where the edited node is in the new document; read paths
 * afresh from the new document, or from a new [Topology.from], after every edit.
 *
 * **An app's settings follow the node.** Every edit rebuilds a node as a copy of itself, so a
 * node's `appSettings` stay with it through a new weight or ceiling, a rename, a move and a change
 * of kind, and go with it when it is removed. [setTemplate] replaces the template's settings with the template
 * passed in and keeps the group's own, and [setAppSettings] is the one edit that changes a node's.
 *
 * Edits check the tree's shape, never its values. A weight that is not a weight, an empty name,
 * a negative ceiling or a group left with no children all go into the document, as they would
 * from a file, and [Topology.from] reports them. The one value an edit refuses is a name a sibling
 * already has, since [Topology.from] would refuse the document for it anyway.
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentEdits
 */
public sealed interface TopologyEdit {

    /**
     * The edit applied.
     *
     * @property document the document after the edit. The one it was made from is unchanged.
     * @property path where the edit landed in [document]: the node edited, added, renamed or
     *   moved, or, for a removal, the parent the child was removed from.
     * @property history what this one edit does to the document it was applied to. It is not
     *   the warning to show before saving: edits add up and cancel out, so a rename and the
     *   rename back are [History.REPLACED] twice and change nothing. What a save will cost is
     *   `loaded.changesTo(candidate)` ([Topology.changesTo]), the tree the editor started from
     *   against the edited one read back with [Topology.from], each change saying through
     *   [TopologyChange.saveEffect] whether it loses history.
     */
    public data class Edited(
        public val document: TopologyDocument,
        public val path: List<Int>,
        public val history: History,
    ) : TopologyEdit

    /** Why an edit was refused. [path] is the address, in the document the edit was asked of, of the node to blame. */
    public sealed interface Refused : TopologyEdit {
        /** The address of the node the refusal is about, in the document the edit was asked of. */
        public val path: List<Int>
    }

    /**
     * No node is at [path]: an index is negative or past the last child, or the path runs on
     * below a lane.
     *
     * From the `move` that takes an index, [path] can also be the place the child was to land,
     * the parent's address plus that index, when the index is negative or past the end. No node is
     * there either, but the converse does not hold: the end itself, one past the last child once
     * the moved one is out, is where an append lands, and is not refused.
     */
    public data class NoSuchNode(override val path: List<Int>) : Refused

    /** [path] names a lane, and the edit needs a group: to put a child into, or to change. */
    public data class NotAGroup(override val path: List<Int>) : Refused

    /** [path] names a group, and the edit needs a lane: [laneToGroup] of a node that is a group already. */
    public data class NotALane(override val path: List<Int>) : Refused

    /**
     * [path] names a group that still has children or a template, and the edit needs an empty
     * one: [groupToLane], which would otherwise drop them. Remove the children and the template
     * first, each an edit whose [History] says what it costs.
     */
    public data class NotEmpty(override val path: List<Int>) : Refused

    /**
     * The edit would give a node [name], which the sibling at [path] already has. Siblings are
     * compared by exact name, the empty name included.
     */
    public data class DuplicateName(override val path: List<Int>, public val name: String) : Refused

    /**
     * The edit needs a node the root is not, and the path is `[]`. The root has no weight, no
     * ceiling and no template in a document, and no parent to be removed from or moved away from.
     */
    public data object AtRoot : Refused {
        override val path: List<Int> get() = emptyList()
    }

    /** A move of the node at [path] under [parent], which is that node or lies beneath it. */
    public data class IntoItself(override val path: List<Int>, public val parent: List<Int>) : Refused

    /**
     * What this one edit does to the document it was applied to, read as fairness history: what
     * [LocalHeddle.apply] would do were this edit the whole difference. A child is identified by
     * its names from the root down, so an edit that changes a name along the way makes a new
     * child (see [Topology]).
     *
     * **One edit, not a save.** An editor that chains edits cannot add these up into a warning:
     * a rename and the rename back, an add and then a remove, or a new weight and then the old one
     * are two edits each and no change at all. The warning before saving is
     * `loaded.changesTo(candidate)` ([Topology.changesTo]), which compares the tree the editor
     * started from with the one it is about to save, and whose every change answers
     * [TopologyChange.saveEffect]. Each value here is the shape [Topology.changesTo] gives for that
     * edit alone, between valid trees.
     */
    public enum class History {
        /**
         * Nothing loses history: a ceiling, an edit that changes nothing, a reorder among siblings,
         * a change of kind ([laneToGroup], [groupToLane]), or a template added, or changed in a
         * way that keeps every attached child's history ([setTemplate]).
         */
        KEPT,

        /**
         * The node keeps its name and its place, but its share restarts: a new weight is a new edge,
         * so the node rejoins its parent's front. What lies beneath it keeps its history.
         *
         * From [setTemplate], the nodes are the children attached at each level whose template
         * weight changed, each with a new edge at its level's new weight. The group keeps its own
         * share.
         */
        SHARE_RESTARTS,

        /** A new child, with no history. Nothing already in the tree loses any. */
        STARTS_EMPTY,

        /**
         * The child and everything beneath it drain and retire, and their history goes with them.
         *
         * From [setTemplate], the children are those attached under the template, or under the
         * nested template, that the edit takes away. The group and its declared children keep theirs.
         */
        DRAINS,

        /**
         * A rename, or a move to another parent: a delete plus an add. The old child, and
         * everything beneath it, drains under its old names, and the new one starts with no
         * history.
         */
        REPLACED,

        /**
         * The root was renamed. This is a new tree, not an edit of the running one: [LocalHeddle.apply]
         * and [Topology.diff] throw [IllegalArgumentException] for a tree with another root.
         */
        NEW_TREE,
    }
}

/**
 * Sets the weight of the child at [path] to [weight], written as text the way a file writes it:
 * `"3"` or `"3/2"`. The text is not checked here; [Topology.from] reports a bad one.
 *
 * [TopologyEdit.History.SHARE_RESTARTS] unless the weight is the same one, written the same or as
 * an equal ratio, which is [TopologyEdit.History.KEPT].
 *
 * Refused with [TopologyEdit.AtRoot] for `[]`, or [TopologyEdit.NoSuchNode].
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentEdits
 */
public fun TopologyDocument.setWeight(path: List<Int>, weight: String): TopologyEdit =
    editChild(path) { node ->
        node.with(weight = weight) to if (sameWeight(node.weight, weight)) TopologyEdit.History.KEPT else TopologyEdit.History.SHARE_RESTARTS
    }

/**
 * Sets the `maxConcurrent` ceiling of the child at [path]: a count, `0` to pause it, or `null` to
 * clear the ceiling. Not checked here; [Topology.from] reports a negative one. A group's
 * template ceiling is not this one: it is on [TopologyDocument.ChildTemplate].
 *
 * Always [TopologyEdit.History.KEPT]: a ceiling changes which leaf is picked, not anybody's share.
 *
 * Refused with [TopologyEdit.AtRoot] for `[]`, or [TopologyEdit.NoSuchNode].
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentEdits
 */
public fun TopologyDocument.setMaxConcurrent(path: List<Int>, maxConcurrent: Long?): TopologyEdit =
    editChild(path) { node -> node.with(maxConcurrent = maxConcurrent) to TopologyEdit.History.KEPT }

/**
 * Sets the app's own settings on the child at [path] to [settings], replacing every key it had;
 * an empty map clears them. heddle never reads them (see [TopologyDocument]), and nothing beneath
 * the child or in its template changes. A template's settings are set with [setTemplate], passing
 * a `copy` of the group's template.
 *
 * Always [TopologyEdit.History.KEPT]: settings are the app's, and cost nobody any history.
 *
 * Refused with [TopologyEdit.AtRoot] for `[]`, since a document's root carries no settings, or
 * [TopologyEdit.NoSuchNode].
 *
 * @sample us.tractat.kuilt.heddle.sampleAppSettings
 */
public fun TopologyDocument.setAppSettings(path: List<Int>, settings: Map<String, String>): TopologyEdit =
    editChild(path) { node -> node.with(appSettings = settings) to TopologyEdit.History.KEPT }

/**
 * Adds [child], a [TopologyDocument.Group] with anything beneath it or a [TopologyDocument.Lane],
 * as the last child of the group at [parent]; `[]` adds it to the root. Every existing address is
 * unchanged, and [TopologyEdit.Edited.path] is the new child's.
 *
 * Always [TopologyEdit.History.STARTS_EMPTY].
 *
 * Refused with [TopologyEdit.NoSuchNode], [TopologyEdit.NotAGroup] for a lane, or
 * [TopologyEdit.DuplicateName] naming the sibling that has [child]'s name. Nothing beneath
 * [child] is checked: [Topology.from] reports what is wrong there.
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentEdits
 */
public fun TopologyDocument.addChild(parent: List<Int>, child: Node): TopologyEdit {
    val siblings = when (val found = childrenOf(parent)) {
        is Siblings.Found -> found.children
        is Siblings.Refused -> return found.refusal
    }
    siblingNamed(parent, siblings, child.name, except = null)?.let { return it }
    return TopologyEdit.Edited(withChildren(parent) { it + child }, parent + siblings.size, TopologyEdit.History.STARTS_EMPTY)
}

/**
 * Removes the child at [path], with everything beneath it. Later siblings move up one index, and
 * [TopologyEdit.Edited.path] is the parent's. A group left with no children and no template is a
 * problem [Topology.from] reports.
 *
 * Always [TopologyEdit.History.DRAINS].
 *
 * Refused with [TopologyEdit.AtRoot] for `[]`, or [TopologyEdit.NoSuchNode].
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentEdits
 */
public fun TopologyDocument.remove(path: List<Int>): TopologyEdit {
    if (path.isEmpty()) return TopologyEdit.AtRoot
    if (nodeAt(path) == null) return TopologyEdit.NoSuchNode(path)
    return TopologyEdit.Edited(without(path), path.dropLast(1), TopologyEdit.History.DRAINS)
}

/**
 * Renames the node at [path] to [name], keeping everything else about it and everything beneath
 * it. `[]` renames the root. The name is not checked here; [Topology.from] reports an empty one.
 *
 * **A rename is a delete plus an add:** [TopologyEdit.History.REPLACED], since the old child and
 * everything beneath it drain and the new one starts with no history (see [LocalHeddle.apply]).
 * Renaming the root is [TopologyEdit.History.NEW_TREE]. The same name again is
 * [TopologyEdit.History.KEPT].
 *
 * Refused with [TopologyEdit.NoSuchNode], or [TopologyEdit.DuplicateName] naming another sibling
 * that has [name].
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentEdits
 */
public fun TopologyDocument.rename(path: List<Int>, name: String): TopologyEdit {
    if (path.isEmpty()) {
        val history = if (name == root) TopologyEdit.History.KEPT else TopologyEdit.History.NEW_TREE
        return TopologyEdit.Edited(copy(root = name), path, history)
    }
    val node = nodeAt(path) ?: return TopologyEdit.NoSuchNode(path)
    val parent = path.dropLast(1)
    val siblings = resolvedChildrenOf(parent)
    siblingNamed(parent, siblings, name, except = path.last())?.let { return it }
    val history = if (name == node.name) TopologyEdit.History.KEPT else TopologyEdit.History.REPLACED
    return TopologyEdit.Edited(replaced(path, node.with(name = name)), path, history)
}

/**
 * Moves the child at [path], with everything beneath it, to be the last child of the group at
 * [parent]; `[]` is the root. [parent] is an address in this document, before the move, and
 * [TopologyEdit.Edited.path] is where the child lands after it.
 *
 * **A move is a delete plus an add:** [TopologyEdit.History.REPLACED], since the child is
 * identified by its names from the root, so the old child and everything beneath it drain and the
 * new one starts with no history (see [LocalHeddle.apply]). A move to the parent it already has
 * only reorders it, and is [TopologyEdit.History.KEPT].
 *
 * Refused, checked in this order, with [TopologyEdit.AtRoot] for a [path] of `[]`,
 * [TopologyEdit.NoSuchNode] for [path], [TopologyEdit.NoSuchNode] for [parent],
 * [TopologyEdit.IntoItself] when [parent] is the child or lies beneath it,
 * [TopologyEdit.NotAGroup] when [parent] is a lane, or [TopologyEdit.DuplicateName] naming the
 * child of [parent] that already has the moved child's name.
 *
 * To put the child somewhere other than last, as a tree editor does when siblings are reordered by
 * dragging, use the `move` that also takes an index.
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentEdits
 */
public fun TopologyDocument.move(path: List<Int>, parent: List<Int>): TopologyEdit = moveTo(path, parent) { end -> end }

/**
 * Moves the child at [path], with everything beneath it, to sit at [index] among the children of
 * the group at [parent]; `[]` is the root. [parent] is an address in this document, before the
 * move, and [TopologyEdit.Edited.path] is where the child lands after it: [parent]'s address once
 * the child is out, plus [index].
 *
 * **[index] counts the children of [parent] with the moved child taken out.** For a move within
 * one parent that is not the same as its index before the move: of `[a, b, c]`, moving `a` to
 * index `1` gives `[b, a, c]`, and index `2` puts it last. So the indices that land somewhere run
 * from `0` to the number of children [parent] has once the child is out, and that last one is
 * the end, where the two-argument `move` puts it.
 *
 * History as for the two-argument `move`: [TopologyEdit.History.REPLACED] for another parent, and
 * [TopologyEdit.History.KEPT] for the parent the child already has, at any index, since sibling
 * order is not fairness history.
 *
 * Refused, checked in this order, with [TopologyEdit.AtRoot] for a [path] of `[]`,
 * [TopologyEdit.NoSuchNode] for [path], [TopologyEdit.NoSuchNode] for [parent],
 * [TopologyEdit.IntoItself] when [parent] is the child or lies beneath it,
 * [TopologyEdit.NotAGroup] when [parent] is a lane, [TopologyEdit.NoSuchNode] for `parent + index`
 * when [index] is negative or past the end, or [TopologyEdit.DuplicateName] naming the child of
 * [parent] that already has the moved child's name.
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentEdits
 */
public fun TopologyDocument.move(path: List<Int>, parent: List<Int>, index: Int): TopologyEdit = moveTo(path, parent) { index }

/**
 * The one move both `move`s are: [at] is given the index of the end, the number of [parent]'s
 * children once the moved one is out, and answers where among them to put it.
 */
private fun TopologyDocument.moveTo(path: List<Int>, parent: List<Int>, at: (end: Int) -> Int): TopologyEdit {
    if (path.isEmpty()) return TopologyEdit.AtRoot
    val node = nodeAt(path) ?: return TopologyEdit.NoSuchNode(path)
    if (parent.size >= path.size && parent.subList(0, path.size) == path) {
        // Resolve the target first, so a missing one is reported as missing rather than as itself.
        if (parent.size > path.size && nodeAt(parent) == null) return TopologyEdit.NoSuchNode(parent)
        return TopologyEdit.IntoItself(path, parent)
    }
    val targets = when (val found = childrenOf(parent)) {
        is Siblings.Found -> found.children
        is Siblings.Refused -> return found.refusal
    }
    val sameParent = parent == path.dropLast(1)
    val end = if (sameParent) targets.size - 1 else targets.size
    val index = at(end)
    if (index !in 0..end) return TopologyEdit.NoSuchNode(parent + index)
    siblingNamed(parent, targets, node.name, except = if (sameParent) path.last() else null)?.let { return it }

    val removed = without(path)
    val landed = parent.shiftedPast(path)
    val history = if (sameParent) TopologyEdit.History.KEPT else TopologyEdit.History.REPLACED
    return TopologyEdit.Edited(removed.withChildren(landed) { it.take(index) + node + it.drop(index) }, landed + index, history)
}

/**
 * Sets the template of the group at [path] to [template], replacing the whole of the old one,
 * nested templates and their `appSettings` included; `null` removes it. The group's own
 * `appSettings` are kept. A template is what lets the app attach children to
 * the group while it runs, and says what each one gets (see [TopologyDocument.ChildTemplate]). To
 * change one field, pass a `copy` of the group's own. Nothing in [template] is checked here;
 * [Topology.from] reports a bad weight or a negative ceiling at the group's path.
 *
 * The history is what the edit does to the children attached under the template:
 * - [TopologyEdit.History.KEPT] for a template added, the same template again, a new ceiling at
 *   any level, or a nested template added, which turns each attached leaf into a group that keeps
 *   its history;
 * - [TopologyEdit.History.SHARE_RESTARTS] for a new weight at any level, which restarts the share
 *   of every child attached at that level;
 * - [TopologyEdit.History.DRAINS] for a template removed, or a nested one, which closes every child
 *   attached under it. It wins over a new weight in the same edit.
 *
 * Weights compare as [setWeight]'s do, so `"3/2"` for `"6/4"` is the same weight.
 *
 * Refused with [TopologyEdit.AtRoot] for `[]`, since a document's root carries no template,
 * [TopologyEdit.NoSuchNode], or [TopologyEdit.NotAGroup] for a lane.
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyDocumentEdits
 */
public fun TopologyDocument.setTemplate(path: List<Int>, template: TopologyDocument.ChildTemplate?): TopologyEdit {
    if (path.isEmpty()) return TopologyEdit.AtRoot
    val group = when (val node = nodeAt(path)) {
        null -> return TopologyEdit.NoSuchNode(path)
        is Lane -> return TopologyEdit.NotAGroup(path)
        is Group -> node
    }
    return TopologyEdit.Edited(replaced(path, group.copy(template = template)), path, templateHistory(group.template, template))
}

/**
 * Turns the lane at [path] into a group of the same name, weight, `maxConcurrent` and
 * `appSettings`, with no children and no template. [groupToLane] turns it back.
 *
 * **The new group is empty until the next edit fills it:** [addChild] declares a child, or
 * [setTemplate] lets the app attach them. Until then [Topology.from] reports it as
 * [TopologyProblem.Kind.EMPTY_GROUP] at [path], as it reports a group [remove] left empty.
 *
 * Always [TopologyEdit.History.KEPT]: a node is identified by its names from the root, not its
 * kind, so [LocalHeddle.apply] keeps its edge and the share it has had on it, and
 * [Topology.changesTo] lists a [TopologyChange.LaneBecameGroup]. Once applied, no new lease ends
 * at the group itself, only at a lane or attached child beneath it (see [LocalHeddle]), so where the
 * lane's queued work goes is the app's to decide.
 *
 * Refused with [TopologyEdit.AtRoot] for `[]`, which is a group already, [TopologyEdit.NoSuchNode],
 * or [TopologyEdit.NotALane] for a group.
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyKindEdits
 */
public fun TopologyDocument.laneToGroup(path: List<Int>): TopologyEdit {
    if (path.isEmpty()) return TopologyEdit.AtRoot
    val lane = when (val node = nodeAt(path)) {
        null -> return TopologyEdit.NoSuchNode(path)
        is Group -> return TopologyEdit.NotALane(path)
        is Lane -> node
    }
    val group = Group(lane.name, lane.weight, children = emptyList(), template = null, lane.maxConcurrent, lane.appSettings)
    return TopologyEdit.Edited(replaced(path, group), path, TopologyEdit.History.KEPT)
}

/**
 * Turns the group at [path], which has no children and no template, into a lane of the same name,
 * weight, `maxConcurrent` and `appSettings`. [laneToGroup] turns it back.
 *
 * **Only an empty group, so the edit loses nothing in silence.** A group's children and its
 * template have no place on a lane, so empty it first with [remove] and `setTemplate(path, null)`,
 * each of which says in its own [TopologyEdit.History] what it costs.
 *
 * Always [TopologyEdit.History.KEPT]: a node is identified by its names from the root, not its
 * kind, so [LocalHeddle.apply] keeps its edge and the share it has had on it, and
 * [Topology.changesTo] lists a [TopologyChange.GroupBecameLane].
 *
 * Refused, checked in this order, with [TopologyEdit.AtRoot] for `[]`, which is always a group,
 * [TopologyEdit.NoSuchNode], [TopologyEdit.NotAGroup] for a lane, or [TopologyEdit.NotEmpty] for a
 * group with a child or a template.
 *
 * @sample us.tractat.kuilt.heddle.sampleTopologyKindEdits
 */
public fun TopologyDocument.groupToLane(path: List<Int>): TopologyEdit {
    if (path.isEmpty()) return TopologyEdit.AtRoot
    val group = when (val node = nodeAt(path)) {
        null -> return TopologyEdit.NoSuchNode(path)
        is Lane -> return TopologyEdit.NotAGroup(path)
        is Group -> node
    }
    if (group.children.isNotEmpty() || group.template != null) return TopologyEdit.NotEmpty(path)
    val lane = Lane(group.name, group.weight, group.maxConcurrent, group.appSettings)
    return TopologyEdit.Edited(replaced(path, lane), path, TopologyEdit.History.KEPT)
}

// ── walking and rebuilding ──────────────────────────────────────────────────────────────────────

/** Edits the child at [path] in place, refusing the root and a missing node. */
private fun TopologyDocument.editChild(path: List<Int>, edit: (Node) -> Pair<Node, TopologyEdit.History>): TopologyEdit {
    if (path.isEmpty()) return TopologyEdit.AtRoot
    val node = nodeAt(path) ?: return TopologyEdit.NoSuchNode(path)
    val (edited, history) = edit(node)
    return TopologyEdit.Edited(replaced(path, edited), path, history)
}

/** The node at a non-empty [path], or `null` when nothing is there. */
private fun TopologyDocument.nodeAt(path: List<Int>): Node? {
    var nodes = children
    var node: Node? = null
    for (index in path) {
        node = nodes.getOrNull(index) ?: return null
        // Below a lane there is nothing, so a path that runs on past one finds no node.
        nodes = (node as? Group)?.children ?: emptyList()
    }
    return node
}

/** The children of the group or root at [parent], or why there are none to edit. */
private sealed interface Siblings {
    class Found(val children: List<Node>) : Siblings
    class Refused(val refusal: TopologyEdit.Refused) : Siblings
}

private fun TopologyDocument.childrenOf(parent: List<Int>): Siblings {
    if (parent.isEmpty()) return Siblings.Found(children)
    return when (val node = nodeAt(parent)) {
        null -> Siblings.Refused(TopologyEdit.NoSuchNode(parent))
        is Lane -> Siblings.Refused(TopologyEdit.NotAGroup(parent))
        is Group -> Siblings.Found(node.children)
    }
}

/** The children of the group or root at [parent], which the caller has already found to be one. */
private fun TopologyDocument.resolvedChildrenOf(parent: List<Int>): List<Node> {
    val found = childrenOf(parent)
    check(found is Siblings.Found) { "the group at $parent was found before this edit, and now ${(found as Siblings.Refused).refusal}" }
    return found.children
}

/** A refusal naming the first of [siblings], other than the one at [except], that is called [name]. */
private fun siblingNamed(parent: List<Int>, siblings: List<Node>, name: String, except: Int?): TopologyEdit.DuplicateName? {
    val index = siblings.indices.firstOrNull { it != except && siblings[it].name == name } ?: return null
    return TopologyEdit.DuplicateName(parent + index, name)
}

/** This document with the children of the group or root at [parent], which exists, rewritten. */
private fun TopologyDocument.withChildren(parent: List<Int>, rewrite: (List<Node>) -> List<Node>): TopologyDocument =
    if (parent.isEmpty()) {
        copy(children = rewrite(children))
    } else {
        copy(children = children.rewriteAt(parent) { listOf((it as Group).copy(children = rewrite(it.children))) })
    }

/** This document with the node at [path], which exists, replaced by [node]. */
private fun TopologyDocument.replaced(path: List<Int>, node: Node): TopologyDocument =
    copy(children = children.rewriteAt(path) { listOf(node) })

/** This document without the node at [path], which exists. */
private fun TopologyDocument.without(path: List<Int>): TopologyDocument =
    copy(children = children.rewriteAt(path) { emptyList() })

/** These nodes with the one at a non-empty [path] replaced by what [rewrite] returns: one node, or none. */
private fun List<Node>.rewriteAt(path: List<Int>, rewrite: (Node) -> List<Node>): List<Node> {
    val index = path.first()
    val node = this[index]
    val replacement = if (path.size == 1) rewrite(node) else listOf((node as Group).copy(children = node.children.rewriteAt(path.drop(1), rewrite)))
    return subList(0, index) + replacement + subList(index + 1, size)
}

/**
 * Where the node at this path is once the node at [removed], which is not this one's ancestor,
 * has been taken out: one index lower at [removed]'s depth when it was a later sibling of
 * [removed] or beneath one.
 */
private fun List<Int>.shiftedPast(removed: List<Int>): List<Int> {
    val depth = removed.size - 1
    val sharesParent = size > depth && subList(0, depth) == removed.subList(0, depth)
    return if (sharesParent && this[depth] > removed[depth]) toMutableList().also { it[depth] -= 1 } else this
}

/** Whether two weights written as text are the same weight: the same text, or an equal ratio. */
private fun sameWeight(before: String, after: String): Boolean =
    before == after || parseWeightText(before)?.let { it == parseWeightText(after) } == true

/**
 * What a template going from [before] to [after] does to the children attached under it, a level
 * at a time: a level gone drains its children, which outweighs a new weight anywhere; a new weight
 * restarts the shares at its level; a level added or a ceiling keeps them.
 */
private fun templateHistory(before: TopologyDocument.ChildTemplate?, after: TopologyDocument.ChildTemplate?): TopologyEdit.History {
    if (before == null) return TopologyEdit.History.KEPT
    if (after == null) return TopologyEdit.History.DRAINS
    val nested = templateHistory(before.template, after.template)
    return when {
        nested == TopologyEdit.History.DRAINS -> nested
        !sameWeight(before.weight, after.weight) -> TopologyEdit.History.SHARE_RESTARTS
        else -> nested
    }
}

private fun Node.with(
    name: String = this.name,
    weight: String = this.weight,
    maxConcurrent: Long? = this.maxConcurrent,
    appSettings: Map<String, String> = this.appSettings,
): Node =
    when (this) {
        is Group -> copy(name = name, weight = weight, maxConcurrent = maxConcurrent, appSettings = appSettings)
        is Lane -> copy(name = name, weight = weight, maxConcurrent = maxConcurrent, appSettings = appSettings)
    }
