package us.tractat.kuilt.nw

import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.verifier.EpsilonVerifier
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private const val HELLO = "hello"
private const val DATA = "data"
private const val GOODBYE = "goodbye"
private const val CLOSE = "close"

/**
 * [NwLinkOrder], the real class, under Lincheck's model checker: the coroutines that write on one link, with
 * a thread switch at any step inside the class and between any two of its calls (#4369).
 *
 * The two scenarios are fixed, and every invocation of one is a different interleaving of it. After each, the
 * frames on the link must be our hello, every message that chose the link, and then one goodbye and one close
 * if the link was retired. A scenario passes only if it also reached the outcomes that make it worth running.
 *
 * Two rigs with a bug planted in them show that Lincheck can see one. They break how the class is *used*. That
 * it also switches threads *inside* the class was checked by hand: with `NwLinkOrder.step` made a plain read
 * and write, both scenarios fail.
 */
class NwLinkOrderLincheckTest {

    @Test
    fun ourHelloComesFirstWhicheverLoopGetsToTheLink() {
        val outcomes = modelCheck(NwLinkOrderRig::class, whileTheLinkOpens)
        assertAll(
            { assertContains(outcomes, listOf(HELLO), "rig: the hello was still being written, so nothing was published") },
            { assertContains(outcomes, listOf(HELLO, DATA)) },
            { assertInstrumented() },
        )
    }

    @Test
    fun everyWriteIsInOrderWhileALinkIsRetired() {
        val outcomes = modelCheck(NwLinkOrderRig::class, whileTheLinkIsRetired)
        assertAll(
            { assertContains(outcomes, listOf(HELLO, GOODBYE, CLOSE), "rig: retired before either message chose it") },
            { assertContains(outcomes, listOf(HELLO, DATA, GOODBYE, CLOSE)) },
            { assertContains(outcomes, listOf(HELLO, DATA, DATA, GOODBYE, CLOSE)) },
            { assertInstrumented() },
        )
    }

    /** Positive control: a link published while another coroutine is still writing our hello. */
    @Test
    fun aLinkPublishedWithoutWaitingForOurHelloIsCaught() {
        assertFailsWith<LincheckAssertionError> { modelCheck(PublishesWithoutWaiting::class, whileTheLinkOpens) }
    }

    /** Positive control: the goodbye written at once, with a send still in flight. */
    @Test
    fun aGoodbyeThatDoesNotWaitForTheLastWriterIsCaught() {
        assertFailsWith<LincheckAssertionError> { modelCheck(SaysGoodbyeAtOnce::class, whileTheLinkIsRetired) }
    }

    private companion object {
        const val INVOCATIONS = 3_000

        /** Lincheck's own log, where it names each class it could not instrument. Set before Lincheck loads. */
        val LINCHECK_LOG: File = File.createTempFile("lincheck", ".log").also {
            it.deleteOnExit()
            System.setProperty("lincheck.logFile", it.path)
        }

        /** The app follows the bytes loop on one thread, because it cannot send before the link is published. */
        val whileTheLinkOpens: DSLScenarioBuilder.() -> Unit = {
            parallel {
                thread { actor(NwLinkOrderRig::openedLoop) }
                thread {
                    actor(NwLinkOrderRig::hearHello)
                    actor(NwLinkOrderRig::app)
                }
            }
        }

        val whileTheLinkIsRetired: DSLScenarioBuilder.() -> Unit = {
            initial { actor(NwLinkOrderRig::hearHello) }
            parallel {
                thread { actor(NwLinkOrderRig::displace) }
                thread { actor(NwLinkOrderRig::app) }
                thread { actor(NwLinkOrderRig::app) }
            }
        }

        /** Run [scenario] on [rig], and return the distinct sequences of frames it left on the link. */
        fun modelCheck(rig: KClass<out NwLinkOrderRig>, scenario: DSLScenarioBuilder.() -> Unit): Set<List<String>> {
            NwLinkOrderRig.made.clear()
            Lincheck.runConcurrentTest(
                LincheckSettings {
                    scenarioGeneration {
                        randomScenarios = 0
                        invocationsPerScenario = INVOCATIONS
                        // Every operation returns Unit. What they did is on the link, and checked there.
                        verifier = EpsilonVerifier::class.java
                        addCustomScenario(scenario)
                    }
                },
                rig,
            )
            return NwLinkOrderRig.made.mapTo(mutableSetOf()) { it.written() }
        }

        /** Lincheck leaves out a class it cannot rewrite, and then nothing switches threads inside it. */
        fun assertInstrumented() {
            val skipped = LINCHECK_LOG.readLines().filter { "Unable to transform" in it && "us/tractat" in it }
            assertEquals(emptyList(), skipped, "Lincheck could not instrument a class under test")
        }
    }
}

/**
 * The seam's part in [NwLinkOrder], cut down to the calls it makes. [openedLoop] is
 * `NwSeam.connectionOpenedLoop`; [hearHello] is `bytesReceivedLoop` reading the far end's hello; [displace] is
 * the same loop finding a better link, then reading the far end's goodbye; [app] is `sendTo`.
 *
 * Nothing suspends here. Where the bytes loop would wait for our hello, it gives up instead.
 * `NwLinkWriteOrderTest` covers the wait.
 */
open class NwLinkOrderRig {
    private val order = NwLinkOrder()

    /** What reached the link, in order. */
    private val link = ConcurrentLinkedQueue<String>()

    /** What the seam keeps under its lock about this link. */
    private class Routing {
        var published = false
        var displaced = false
        var sends = 0
    }

    private val routing = Routing()

    protected open val waitsForOurHello: Boolean get() = true
    protected open val leavesTheGoodbyeToTheLastWriter: Boolean get() = true

    init {
        // Lincheck undoes an invocation's writes to static state. It makes the rig outside the invocation.
        made += this
    }

    @Operation
    fun openedLoop() {
        if (order.claimHello()) writeHello()
    }

    @Operation
    fun hearHello() {
        if (order.claimHello()) writeHello()
        if (order.mayPublish || !waitsForOurHello) synchronized(routing) { routing.published = true }
    }

    @Operation
    fun displace() {
        val hadIt = synchronized(routing) { routing.published.also { routing.displaced = it } }
        if (!hadIt) return
        if (order.retire() || !leavesTheGoodbyeToTheLastWriter) writeGoodbye()
        if (order.theirGoodbye()) link += CLOSE
    }

    @Operation
    fun app() {
        val chosen = synchronized(routing) {
            (routing.published && !routing.displaced).also { if (it) beginSend() }
        }
        if (!chosen) return
        link += DATA
        if (order.endSend()) writeGoodbye()
    }

    @Validate
    fun everyFrameIsInItsPlace() {
        val expected = buildList {
            add(HELLO)
            repeat(routing.sends) { add(DATA) }
            if (routing.displaced) addAll(listOf(GOODBYE, CLOSE))
        }
        check(written() == expected) { "expected $expected on the link, found ${written()}" }
    }

    fun written(): List<String> = link.toList()

    private fun beginSend() {
        // Counted first, so that a send the class refuses is missing from the link and fails the check. The first
        // planted bug breaks that rule on purpose, and its data has to reach the link.
        routing.sends++
        if (waitsForOurHello || order.mayPublish) order.beginSend()
    }

    private fun writeHello() {
        link += HELLO
        order.helloWritten()
    }

    private fun writeGoodbye() {
        link += GOODBYE
        if (order.goodbyeWritten()) link += CLOSE
    }

    companion object {
        /** Every rig of the current run, one for each invocation. */
        val made = ConcurrentLinkedQueue<NwLinkOrderRig>()
    }
}

class PublishesWithoutWaiting : NwLinkOrderRig() {
    override val waitsForOurHello: Boolean get() = false
}

class SaysGoodbyeAtOnce : NwLinkOrderRig() {
    override val leavesTheGoodbyeToTheLastWriter: Boolean get() = false
}
