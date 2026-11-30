package us.tractat.kuilt.heddle

import us.tractat.kuilt.heddle.Topology.ChildTemplate
import us.tractat.kuilt.heddle.Topology.Group
import us.tractat.kuilt.heddle.Topology.Lane
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [attachedTemplateOf] reads an attached child's template off its id's text, the hot path of every
 * pick's demand lift (#3836). It is a faster spelling of a parse, so it must answer exactly what
 * the parse does: [pathOf], the topology's root, and [GroupPath.ownTemplate] over the topology's
 * own [Topology.templateAt], a reference that shares no index with [Leasable.ByTopology].
 *
 * The ids are the topology's own, then each one edited a character at a time from an alphabet
 * of the characters the grammar turns on, so most edits land on a malformed id. Each arm of the
 * answer is counted, so the property cannot pass on ids that never reach it.
 */
class AttachedTemplateOfTest {

    private val leaf = ChildTemplate(Weight.of(3), maxConcurrent = 2L)
    private val middle = ChildTemplate(Weight.of(2), template = leaf)

    /** Escape-needing names on purpose, a template two deep, and a lane and group beside them. */
    private val tree = Topology(
        "pool é",
        listOf(
            Group("users", Weight.ONE, listOf(Lane("x")), template = ChildTemplate(Weight.ONE)),
            Group("a b/c", Weight.ONE, listOf(Group("deep", Weight.ONE, emptyList(), template = middle))),
            Lane("!lane"),
        ),
    )

    /** Names an attached child may carry: plain, escaped, a supplementary character, and the marker itself. */
    private val names = listOf("u1", "alice", "a@b.com", "é", "😀", "!x", "%41", "~._-", "a b")

    private val alphabet = listOf('/', '!', '%', 'A', 'a', 'f', 'F', '0', '4', '1', '~', ' ', 'é', '@')

    private fun reference(group: GroupId): ChildTemplate? =
        pathOf(group)?.takeIf { it.root == tree.root }?.path?.ownTemplate { tree.templateAt(it) }

    private fun printed(random: Random): GroupId {
        val name = names[random.nextInt(names.size)]
        return when (random.nextInt(5)) {
            0 -> tree.attachedChildId(listOf("users"), name)
            1 -> tree.attachedChildId(listOf("a b/c", "deep"), name)
            2 -> checkNotNull(tree.findGroupId(GroupPath.Nested(GroupPath.Attached(listOf("a b/c", "deep"), name), names[random.nextInt(names.size)])))
            3 -> tree.groupId("a b/c", "deep")
            else -> tree.groupId("!lane")
        }
    }

    private fun edited(id: GroupId, random: Random): GroupId {
        val text = StringBuilder(id.value)
        repeat(1 + random.nextInt(2)) {
            val at = random.nextInt(text.length + 1)
            when (random.nextInt(3)) {
                0 -> text.insert(at, alphabet[random.nextInt(alphabet.size)])
                1 -> if (at < text.length) text.deleteAt(at)
                else -> if (at < text.length) text[at] = alphabet[random.nextInt(alphabet.size)]
            }
        }
        return GroupId(text.toString())
    }

    @Test
    fun answersAsTheParseDoes() {
        val random = Random(3836)
        var templated = 0
        var grammaticalWithout = 0
        var malformed = 0
        val mismatches = ArrayList<String>()
        repeat(20_000) { round ->
            val printed = printed(random)
            val id = if (round % 4 == 0) printed else edited(printed, random)
            val expected = reference(id)
            when {
                expected != null -> templated++
                pathOf(id) != null -> grammaticalWithout++
                else -> malformed++
            }
            val actual = attachedTemplateOf(id) { declared -> tree.findPath(GroupId(declared))?.let { path -> tree.templateAt(path.names) } }
            if (actual != expected) mismatches += "${id.value}: expected $expected, was $actual"
        }
        println("attachedTemplateOf: templated=$templated grammaticalWithout=$grammaticalWithout malformed=$malformed")
        assertAll(
            { assertEquals(emptyList(), mismatches.take(5), "${mismatches.size} ids answered differently") },
            { assertTrue(templated > 1_000, "only $templated ids reached a template") },
            { assertTrue(grammaticalWithout > 1_000, "only $grammaticalWithout grammatical ids had no template") },
            { assertTrue(malformed > 1_000, "only $malformed malformed ids") },
        )
    }

    @Test
    fun readsEachTemplateOfTheChain() {
        val users = tree.attachedChildId(listOf("users"), "a@b.com")
        val underDeep = tree.attachedChildId(listOf("a b/c", "deep"), "é")
        val nested = checkNotNull(tree.findGroupId(GroupPath.Nested(GroupPath.Attached(listOf("a b/c", "deep"), "é"), "😀")))
        val index = Leasable.ByTopology(tree)
        assertAll(
            { assertEquals(ChildTemplate(Weight.ONE), attachedTemplateOf(users) { tree.findPath(GroupId(it))?.let { p -> tree.templateAt(p.names) } }) },
            { assertEquals(leaf, attachedTemplateOf(nested) { tree.findPath(GroupId(it))?.let { p -> tree.templateAt(p.names) } }) },
            // The engine's own index: a child under a template of its own is a group, never leasable.
            { assertTrue(index.declares(users)) },
            { assertEquals(false, index.declares(underDeep)) },
            { assertTrue(index.declares(nested)) },
            { assertEquals(2L, index.ceilingOf(nested)) },
            { assertEquals(null, index.ceilingOf(underDeep)) },
            // One byte off the escape is no id a topology prints.
            { assertEquals(false, index.declares(GroupId(users.value.replace("%40", "%4")))) },
            { assertEquals(false, index.declares(GroupId(users.value.replace("%40", "%40/")))) },
        )
    }
}
