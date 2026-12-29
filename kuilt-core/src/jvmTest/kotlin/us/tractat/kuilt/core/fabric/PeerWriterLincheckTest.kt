package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import org.jetbrains.lincheck.datastructures.verifier.EpsilonVerifier
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [PeerWriter] and [PeerOutbox], the real classes, under Lincheck's model checker, while another thread replaces the link, and perhaps cuts it
 * (#4572). A test with threads of its own does not hit the few steps in which a frame could slip in behind the goodbye.
 *
 * The scenarios are fixed, and every invocation of one is a different interleaving. After each, the rig checks what arrived on both links.
 * A test passes only if it also reached the outcomes that make its scenario worth running.
 */
class PeerWriterLincheckTest {
    @Test
    fun theGoodbyeIsBehindEveryFrameOnALinkThatIsReplaced() {
        val outcomes = modelCheck(PeerWriterRig::class, whileTheLinkIsReplaced)
        assertAll(
            { assertContains(outcomes, "[] / [1, 2]", "rig: replaced before the first frame") },
            { assertContains(outcomes, "[1] / [2]", "rig: replaced in between") },
            { assertContains(outcomes, "[1, 2] / []", "rig: replaced after both") },
        )
    }

    /** A frame that the old link had and did not take goes on the new one, and first there. */
    @Test
    fun aFrameThatACutLinkDidNotTakeGoesFirstOnTheNextOne() {
        val outcomes = modelCheck(PeerWriterRig::class, whileTheLinkIsReplacedAndCut)
        assertAll(
            { assertContains(outcomes, "[] / [1, 2] again", "rig: the first frame was sent again") },
            { assertContains(outcomes, "[1] / [2]", "rig: nothing was sent again") },
        )
    }

    /** Positive control: a goodbye that is said before another link is the live one. */
    @Test
    fun aGoodbyeBeforeTheSwapIsCaught() {
        assertFailsWith<LincheckAssertionError> {
            Lincheck.runConcurrentTest(settings(whileTheLinkIsReplaced), SaysGoodbyeFirst::class)
        }
    }

    private companion object {
        const val INVOCATIONS = 2_000

        val whileTheLinkIsReplaced: DSLScenarioBuilder.() -> Unit = {
            parallel {
                thread {
                    actor(PeerWriterRig::write)
                    actor(PeerWriterRig::write)
                }
                thread { actor(PeerWriterRig::replace) }
            }
        }

        val whileTheLinkIsReplacedAndCut: DSLScenarioBuilder.() -> Unit = {
            parallel {
                thread {
                    // One more, since a frame that is sent again takes two.
                    actor(PeerWriterRig::write)
                    actor(PeerWriterRig::write)
                    actor(PeerWriterRig::write)
                }
                thread {
                    actor(PeerWriterRig::replace)
                    actor(PeerWriterRig::cut)
                }
            }
        }

        fun settings(scenario: DSLScenarioBuilder.() -> Unit) = LincheckSettings {
            scenarioGeneration {
                randomScenarios = 0
                invocationsPerScenario = INVOCATIONS
                // What the operations did is on the links, and checked there.
                verifier = EpsilonVerifier::class.java
                addCustomScenario(scenario)
            }
            modelChecking {
                // The rig's own notes are one step each, so that the switches go to the classes under test.
                addGuarantee(forClasses(RigLink::class.java.name).allMethods().treatAsAtomic())
            }
        }

        fun modelCheck(rig: KClass<out PeerWriterRig>, scenario: DSLScenarioBuilder.() -> Unit): Set<String> {
            PeerWriterRig.made.clear()
            Lincheck.runConcurrentTest(settings(scenario), rig)
            return PeerWriterRig.made.mapTo(mutableSetOf()) { it.outcome() }
        }
    }
}

/** A link that takes each frame as soon as somebody asks, unless it has been cut by then. */
internal class RigLink : WritableLink {
    /** One frame, or the goodbye, in the order in which they were given. */
    private class Given(val bytes: ByteArray, val isLast: Boolean) {
        var arrived = false
    }

    private val given = mutableListOf<Given>()
    private var isCut = false

    /** A frame was not taken. */
    var hasFailedOne = false
        private set

    @Synchronized
    override fun give(frame: ByteArray, last: Boolean): GivenFrame {
        val one = Given(frame, last).also { given += it }
        return object : GivenFrame {
            override fun start(): Unit = Unit
            override suspend fun await(): Handover = arrive(one)
            override fun withdraw(): Unit = Unit
        }
    }

    override fun oversizeOrNull(bytes: Int): PayloadTooLarge? = null

    @Synchronized
    private fun arrive(one: Given): Handover {
        if (isCut) {
            hasFailedOne = true
            return Handover.Failed(IllegalStateException("cut"), mayHaveArrived = false)
        }
        one.arrived = true
        return Handover.Whole
    }

    @Synchronized
    fun cut() {
        isCut = true
    }

    /** The app's frames that arrived. */
    @Synchronized
    fun arrived(): List<Int> = given.filter { it.arrived && !it.isLast }.map { it.bytes.last().toInt() }

    @Synchronized
    fun hasFrameAfterGoodbye(): Boolean = given.dropWhile { !it.isLast }.any { !it.isLast }
}

/** What a mesh does to one peer's writer, cut down to the calls it makes. Two frames are queued from the start. */
open class PeerWriterRig {
    private val lock = reentrantLock()
    private val outbox = PeerOutbox(maxQueuedBytes = 1_000)
    private val old = RigLink()
    private val new = RigLink()
    private var live = old
    private val writer = PeerWriter(lock, outbox, live = { live }, onFailed = { _, _ -> }, onLost = { _, _ -> lost++ })
    private var lost = 0

    init {
        val wakes = Wakeups()
        lock.withLock { for (i in 1..2) outbox.offer(PeerOutbox.Frame(MeshWire.encodeData(byteArrayOf(i.toByte()))), wakes) }
        wakes.run()
        // Lincheck undoes an invocation's writes to static state. It makes the rig outside the invocation.
        made += this
    }

    @Operation
    suspend fun write() {
        // Without this the writer would wait for a third frame, when there is nobody to send one.
        if (lock.withLock { outbox.queuedBytes } > 0) writer.step()
    }

    /** Another link has won: `MeshSeam.admitOrReject`, and then `drainOut`. */
    @Operation
    open fun replace() {
        swap()
        sayGoodbye()
    }

    @Operation
    fun cut() = old.cut()

    protected fun swap(): Unit = lock.withLock { live = new }

    protected fun sayGoodbye() {
        old.giveGoodbye(lock)
    }

    @Validate
    fun everyFrameArrivedOnceAndInOrder() {
        check(!old.hasFrameAfterGoodbye()) { "a frame was put behind the goodbye" }
        val arrived = old.arrived() + new.arrived()
        check(arrived == listOf(1, 2) && lost == 0) { "arrived: ${outcome()}, lost: $lost" }
    }

    fun outcome(): String = "${old.arrived()} / ${new.arrived()}" + if (old.hasFailedOne) " again" else ""

    companion object {
        /** Every rig of the current run, one for each invocation. */
        val made = ConcurrentLinkedQueue<PeerWriterRig>()
    }
}

class SaysGoodbyeFirst : PeerWriterRig() {
    override fun replace() {
        sayGoodbye()
        swap()
    }
}
