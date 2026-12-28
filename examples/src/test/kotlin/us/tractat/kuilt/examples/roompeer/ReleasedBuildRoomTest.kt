package us.tractat.kuilt.examples.roompeer

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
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
 * The builds are `roomPeerBuilds` in `examples/build.gradle.kts`, and every one of them is run here. The floor is not
 * released yet, so for now the only one that shares a room is this build, with itself. How to add a release, and what
 * one may change, is in `docs/architecture/session.md`.
 */
class ReleasedBuildRoomTest {
    @TestFactory
    fun theOtherBuildHostsAndThisOneIsTheGuest(): List<DynamicTest> = KuiltBuild.sharingARoom.map { other ->
        dynamicTest("$other hosts") { RoomPeers().use { it.shareARoom(host = other, guest = KuiltBuild.current) } }
    }

    @TestFactory
    fun thisBuildHostsAndTheOtherIsTheGuest(): List<DynamicTest> = KuiltBuild.sharingARoom.map { other ->
        dynamicTest("$other is the guest") { RoomPeers().use { it.shareARoom(host = KuiltBuild.current, guest = other) } }
    }

    /**
     * What must turn the tests above red: a host that writes a [us.tractat.kuilt.session.admit.ReturnKind] this kuilt does
     * not know. Bob cannot read the `Welcome` that takes him back, so he never gets back. The wait is given up once he
     * has dropped a second one, from a second try. With a host that spells it right he is back at the first.
     */
    @Test
    fun aHostThatAddsAReturnKindLosesItsGuest() {
        val message = failureOf(hostOption = "misspell=restored:rewoven!", guestOption = "resumeTimeout=5")
        assertAll(
            { assertTrue(message.startsWith("bob: waited for his old seat, and he cannot read"), message) },
            { assertTrue("@ misspelled rewoven!" in message, "rig: the host wrote the new kind\n$message") },
        )
    }

    /** And a host that has let Bob's seat go. It lets him in afresh, and everybody lists everybody, as after a real return. */
    @Test
    fun aGuestThatIsLetInAfreshHasNotComeBack() {
        val message = failureOf(hostOption = "reconnectWindow=1") { ann, bob ->
            ann.until("bob's seat to be gone") { ann.everListed(bob) && ann.roster == setOf("carol") }
        }
        assertTrue(message.startsWith("bob: waited for his old seat, and he was let in afresh"), message)
    }

    private fun failureOf(
        hostOption: String,
        guestOption: String? = null,
        whileAway: (ann: RoomPeerProcess, bob: RoomPeerProcess) -> Unit = { _, _ -> },
    ): String = RoomPeers().use { peers ->
        assertFailsWith<AssertionError> {
            peers.shareARoom(KuiltBuild.current, KuiltBuild.current, listOf(hostOption), listOfNotNull(guestOption), whileAway)
        }.message.orEmpty()
    }

    /** From before the floor, over a link of two, which both ends can still open. The refusal has to say why. */
    @TestFactory
    fun aReleaseFromBeforeTheFloorIsRefusedByName(): List<DynamicTest> = KuiltBuild.belowFloor
        .flatMap { old -> listOf(old to KuiltBuild.current, KuiltBuild.current to old) }
        .map { (hosting, joining) ->
            dynamicTest("$hosting hosts, $joining joins") {
                RoomPeers().use { peers ->
                    val ann = peers.host("ann", hosting, "fabric=pair")
                    val bob = peers.guest("bob", joining, ann, "fabric=pair")
                    bob.until("an answer") { bob.refusal != null || bob.everListed(ann) }
                    assertEquals("protocol-mismatch" to false, bob.refusal to ann.everListed(bob))
                }
            }
        }

    /**
     * Ann hosts, with Carol on the same kuilt. Bob is the guest: he joins, hears Carol through Ann, loses his link, comes
     * back to his own seat, hears and is heard again, and leaves.
     */
    private fun RoomPeers.shareARoom(
        host: KuiltBuild,
        guest: KuiltBuild,
        hostOptions: List<String> = emptyList(),
        guestOptions: List<String> = emptyList(),
        whileAway: (ann: RoomPeerProcess, bob: RoomPeerProcess) -> Unit = { _, _ -> },
    ) {
        val ann = host("ann", host, "fabric=mesh", *hostOptions.toTypedArray())
        val carol = guest("carol", host, of = ann, "fabric=mesh")
        val bob = guest("bob", guest, of = ann, "fabric=mesh", *guestOptions.toTypedArray())
        val everybody = listOf(ann, bob, carol)
        everybody.forEach { peer -> peer.until("everybody else") { peer.roster == everybody.minus(peer).ids() } }
        talk(bob, carol, ann, "before")

        bob.tell("cut")
        listOf(ann, carol).forEach { it.until("bob to be away") { "bob" !in it.roster } }
        bob.until("ann to be away") { "ann:away" in bob.roster }
        whileAway(ann, bob)

        bob.tell("return")
        bob.until("his old seat", hopeless = { bob.noWayBack() }) { bob.saw("Resumed") }
        // The rosters alone would not tell: they look the same when he is let in afresh.
        ann.until("bob to be back in his seat") { ann.saw("Resumed") }
        everybody.forEach { peer -> peer.until("everybody else again") { peer.roster == everybody.minus(peer).ids() } }
        talk(bob, carol, ann, "after")

        bob.tell("leave")
        listOf(ann, carol).forEach { peer -> peer.until("bob to be gone") { peer.roster == listOf(ann, carol).minus(peer).ids() } }
    }

    private fun RoomPeerProcess.noWayBack(): String? = when {
        saw("Readmitted") -> "he was let in afresh"
        logged(UNREADABLE) >= 2 -> "he cannot read what the host answers"
        else -> null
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
