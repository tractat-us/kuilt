package us.tractat.kuilt.examples.roompeer

import java.io.File
import java.net.InetAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What [ReleasedBuildRoomTest] rests on: a peer that dies ends every wait, and one bad link ends nobody. */
class RoomPeersTest {
    private val current = KuiltBuild.current

    @Test
    fun aProcessThatIsKilledEndsAWaitOnIt() = RoomPeers().use { peers ->
        val ann = peers.host("ann", current, "fabric=mesh")
        ann.kill()
        val failure = assertFailsWith<AssertionError> { ann.until("nothing at all") { false } }
        assertTrue(failure.message.orEmpty().startsWith("ann: waited for nothing at all, and the process of ann has ended"), failure.message)
    }

    @Test
    fun aProcessThatIsKilledEndsAWaitOnAnother() = RoomPeers().use { peers ->
        val ann = peers.host("ann", current, "fabric=mesh")
        val bob = peers.host("bob", current, "fabric=mesh")
        bob.kill()
        val failure = assertFailsWith<AssertionError> { ann.until("nothing at all") { false } }
        assertTrue(failure.message.orEmpty().startsWith("ann: waited for nothing at all, and the process of bob has ended"), failure.message)
    }

    /** The program as compiled for this kuilt, on the jars of an old one. It dies once it makes its mesh, after it said its port. */
    @Test
    fun aProgramOnTheWrongKuiltSaysWhyItDied() = RoomPeers().use { peers ->
        val old = KuiltBuild.belowFloor.first()
        val (jars, _) = old.jarsAndClasses()
        val (_, classes) = current.jarsAndClasses()
        val mixed = KuiltBuild("Mixed", old.release, sharesARoom = false, classpath = (classes + jars).joinToString(File.pathSeparator))
        val failure = assertFailsWith<AssertionError> { peers.host("ann", mixed, "fabric=mesh").until("nothing at all") { false } }
        assertTrue(Regex("and ann said: died java\\.lang\\.No(SuchMethod|ClassDefFound)Error") in failure.message.orEmpty(), failure.message)
    }

    private fun KuiltBuild.jarsAndClasses() = classpath.split(File.pathSeparator).partition { it.endsWith(".jar") }

    /** A round logs a few lines each 100 ms, and would push out all that a failure has to show. */
    @Test
    fun aFailureShowsWhatWasSaidAndWarnedLongBeforeItsLastLines() {
        val chatter = List(5) { "12:00:00.00$it DEBUG Quilter round $it" }
        val telling = listOf("@ list ann-1 1", "12:00:00.000 WARN  Quilter unreadable state from bob", "java.lang.Exception: why", "\tat Quilter.kt")
        val shown = worthShowing(chatter + telling + chatter, last = 3)
        assertEquals(telling + "... 7 lines of chatter left out, from among those above" + chatter.takeLast(3), shown)
        assertEquals(chatter, worthShowing(chatter, last = 5))
    }

    @Test
    fun aLinkThatDoesNotOpenCostsTheHostNothing() = RoomPeers().use { peers ->
        val ann = peers.host("ann", current, "fabric=mesh")
        Socket(InetAddress.getLoopbackAddress(), checkNotNull(ann.port).toInt()).close()
        ann.until("the bad link") { ann.said.any { it.startsWith("unopened ") } }
        peers.guest("bob", current, of = ann, "fabric=mesh")
        ann.until("bob") { ann.roster == setOf("bob") }
    }
}
