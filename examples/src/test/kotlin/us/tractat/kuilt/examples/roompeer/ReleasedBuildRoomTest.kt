package us.tractat.kuilt.examples.roompeer

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A released kuilt in a room with this one (#4572). Each member is a process of its own, on whichever kuilt the test
 * wants, and they talk over TCP on this machine. The release is the jar itself, from Maven Central: a copy of its code
 * in the tests could be edited by mistake.
 *
 * The floor is not released yet, so for now [floor] is this build, against itself. The first release that sets the floor
 * takes its place, and each later release is added beside it. What a release may change is in
 * `docs/architecture/session.md`, *The version range at admission*.
 */
class ReleasedBuildRoomTest {
    /** The oldest kuilt that this one has to share a room with. */
    private val floor = KuiltBuild.Current

    @Test
    fun theFloorHostsAndThisBuildIsTheGuest() = RoomPeers().use { it.shareARoom(host = floor, guest = KuiltBuild.Current) }

    @Test
    fun thisBuildHostsAndTheFloorIsTheGuest() = RoomPeers().use { it.shareARoom(host = KuiltBuild.Current, guest = floor) }

    /**
     * What must turn the two tests above red: a host that writes a [us.tractat.kuilt.session.admit.ReturnKind] this kuilt does
     * not know. Bob cannot read the `Welcome` that takes him back, so he never gets back. The wait is given up once he
     * has dropped three of them, and he is back at the first when the host spells it right.
     */
    @Test
    fun aHostThatAddsAReturnKindLosesItsGuest() = RoomPeers().use { peers ->
        val failure = assertFailsWith<AssertionError> {
            peers.shareARoom(
                host = KuiltBuild.Current,
                guest = KuiltBuild.Current,
                hostOptions = arrayOf("misspell=restored:rewoven!"),
                guestOptions = arrayOf("resumeTimeout=2"),
                hopeless = { bob -> bob.logged(UNREADABLE) >= 3 },
            )
        }
        val message = failure.message.orEmpty()
        assertAll(
            { assertTrue(message.startsWith("bob: waited for ann to be back, and there is no use in waiting"), message) },
            { assertTrue("@ misspelled rewoven!" in message, "rig: the host wrote the new kind\n$message") },
        )
    }

    /** From before the floor, over a link of two, which both ends can still open. The refusal has to say why. */
    @Test
    fun aReleaseFromBeforeTheFloorIsRefusedByName() {
        val refusals = listOf(
            KuiltBuild.BelowFloor to KuiltBuild.Current,
            KuiltBuild.Current to KuiltBuild.BelowFloor,
        ).associateWith { (hosting, joining) ->
            RoomPeers().use { peers ->
                val ann = peers.host("ann", hosting, "fabric=pair")
                val bob = peers.guest("bob", joining, ann, "fabric=pair")
                bob.until("a refusal") { bob.said.any { it.startsWith("refused ") } }
                bob.said.first { it.startsWith("refused ") }.split(' ')[1] to ann.roster
            }
        }
        assertAll(
            *refusals.map { (builds, refusal) ->
                { assertEquals("protocol-mismatch" to emptySet(), refusal, "${builds.first} hosts, ${builds.second} joins") }
            }.toTypedArray(),
        )
    }

    /**
     * Ann hosts, with Carol on the same kuilt. Bob is the guest: he joins, hears Carol through Ann, loses his link, comes
     * back, hears and is heard again, and leaves.
     */
    private fun RoomPeers.shareARoom(
        host: KuiltBuild,
        guest: KuiltBuild,
        hostOptions: Array<String> = emptyArray(),
        guestOptions: Array<String> = emptyArray(),
        hopeless: (bob: RoomPeerProcess) -> Boolean = { false },
    ) {
        val ann = host("ann", host, "fabric=mesh", *hostOptions)
        val carol = guest("carol", host, of = ann, "fabric=mesh")
        val bob = guest("bob", guest, of = ann, "fabric=mesh", *guestOptions)
        val everybody = listOf(ann, bob, carol)
        everybody.forEach { peer -> peer.until("everybody else") { peer.roster == everybody.minus(peer).ids() } }
        talk(bob, carol, ann, "before")

        bob.tell("cut")
        listOf(ann, carol).forEach { it.until("bob to be away") { "bob:away" in it.roster } }
        bob.until("ann to be away") { "ann:away" in bob.roster }

        bob.tell("return")
        bob.until("ann to be back", hopeless = { hopeless(bob) }) { bob.roster == setOf("ann", "carol") }
        listOf(ann, carol).forEach { it.until("bob to be back") { "bob" in it.roster } }
        talk(bob, carol, ann, "after")

        bob.tell("leave")
        listOf(ann, carol).forEach { peer -> peer.until("bob to be gone") { peer.roster == listOf(ann, carol).minus(peer).ids() } }
    }

    private fun List<RoomPeerProcess>.ids(): Set<String> = map { it.id }.toSet()

    /** The guest and the third member hear each other, and the host hears both. */
    private fun talk(bob: RoomPeerProcess, carol: RoomPeerProcess, ann: RoomPeerProcess, moment: String) {
        carol.tell("say hello-$moment")
        bob.tell("say hi-$moment")
        bob.until("carol, through ann") { bob.heard(carol, "hello-$moment") }
        carol.until("bob, through ann") { carol.heard(bob, "hi-$moment") }
        ann.until("both of them") { ann.heard(carol, "hello-$moment") && ann.heard(bob, "hi-$moment") }
    }

    private companion object {
        const val UNREADABLE = "room.admit.undecodable"
    }
}
