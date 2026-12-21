package us.tractat.kuilt.nw

import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import org.jetbrains.lincheck.datastructures.verifier.EpsilonVerifier
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val HELLO = "hello"
private const val DATA = "data"
private const val GOODBYE = "goodbye"

/**
 * [NwLinkOrder], the real class, under Lincheck's model checker: the coroutines that write on one link, with
 * a thread switch at any step inside the class and between any two of its calls (#4369).
 *
 * The scenarios are fixed, and every invocation of one is a different interleaving of it. After each, the
 * rig checks what is on the link and who closed it. A test passes only if it also reached the outcomes that
 * make its scenario worth running.
 *
 * The rigs with a bug planted in them show that Lincheck can see one. They break how the class is *used*, so
 * [threadsAreSwitchedInsideTheClass] is the control for what happens inside it. Lincheck's own log is not: it
 * says "Transforming" the class in stress mode too, where nothing is switched on purpose.
 */
class NwLinkOrderLincheckTest {

    /**
     * Two calls race on one [NwLinkOrder]. Lincheck must find more interleavings of them than there are when it
     * is told to run each call as one step: the difference is the switches inside a call.
     *
     * The switch is at the compare-and-set, after the read it depends on. Lincheck does not switch at a plain
     * read or write of the `AtomicRef`, so it would miss a step that used those instead.
     */
    @Test
    fun threadsAreSwitchedInsideTheClass() {
        val asOneStep = interleavings(modelCheckSettings(twoGoodbyesAtOneEnd, inOneStep = listOf(NwLinkOrder::class)))
        val asWritten = interleavings(modelCheckSettings(twoGoodbyesAtOneEnd))
        assertAll(
            { assertTrue(asOneStep < INVOCATIONS, "rig: that was every interleaving there is: $asOneStep") },
            { assertTrue(asWritten > asOneStep, "$asWritten interleavings, and $asOneStep with no switch inside the class") },
        )
    }

    @Test
    fun ourHelloComesFirstWhicheverLoopGetsToTheLink() {
        val outcomes = modelCheck(NwLinkOrderRig::class, whileTheLinkOpens) { it.near.written() }
        assertEquals(setOf(listOf(HELLO, DATA)), outcomes)
    }

    @Test
    fun everyWriteIsInOrderWhileALinkIsRetired() {
        val outcomes = modelCheck(NwLinkOrderRig::class, whileTheLinkIsRetired) { it.near.written() }
        assertAll(
            { assertContains(outcomes, listOf(HELLO, GOODBYE), "rig: retired before either message chose it") },
            { assertContains(outcomes, listOf(HELLO, DATA, GOODBYE)) },
            { assertContains(outcomes, listOf(HELLO, DATA, DATA, GOODBYE)) },
        )
    }

    @Test
    fun someoneClosesTheLinkAndNeverTheEndThatReadTheOthersGoodbyeFirst() {
        val outcomes = modelCheck(NwLinkOrderRig::class, whileBothEndsSayGoodbye) { rig ->
            rig.near.closed to rig.far.closed
        }
        assertAll(
            { assertContains(outcomes, true to false, "the near end was first") },
            { assertContains(outcomes, false to true, "the far end was first") },
            { assertContains(outcomes, true to true, "rig: the goodbyes crossed") },
        )
    }

    /** Positive control: a link published while another coroutine is still writing our hello. */
    @Test
    fun aLinkPublishedWithoutWaitingForOurHelloIsCaught() = assertCaught(PublishesWithoutWaiting::class, whileTheLinkOpens)

    /** Positive control: the goodbye written at once, with a send still in flight. */
    @Test
    fun aGoodbyeThatDoesNotWaitForTheLastWriterIsCaught() = assertCaught(SaysGoodbyeAtOnce::class, whileTheLinkIsRetired)

    /** Positive control: neither of two goodbyes that crossed closes the link. */
    @Test
    fun crossedGoodbyesThatNobodyActsOnAreCaught() = assertCaught(LeavesEveryCloseToTheReader::class, whileBothEndsSayGoodbye)

    /** Positive control: the later writer closes over what it has just written. */
    @Test
    fun aLaterWriterThatClosesIsCaught() = assertCaught(LaterWriterCloses::class, whileBothEndsSayGoodbye)

    private fun assertCaught(rig: KClass<out NwLinkOrderRig>, scenario: DSLScenarioBuilder.() -> Unit) {
        assertFailsWith<LincheckAssertionError> { Lincheck.runConcurrentTest(modelCheckSettings(scenario), rig) }
    }

    private companion object {
        const val INVOCATIONS = 1_000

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
            initial { actor(NwLinkOrderRig::publish) }
            parallel {
                thread { actor(NwLinkOrderRig::displace) }
                thread { actor(NwLinkOrderRig::app) }
                thread { actor(NwLinkOrderRig::app) }
            }
        }

        val whileBothEndsSayGoodbye: DSLScenarioBuilder.() -> Unit = {
            initial { actor(NwLinkOrderRig::bothSayHello) }
            parallel {
                thread { actor(NwLinkOrderRig::nearSaysGoodbye) }
                thread { actor(NwLinkOrderRig::farSaysGoodbye) }
                thread { actor(NwLinkOrderRig::bothRead) }
            }
            post { actor(NwLinkOrderRig::bothRead) }
        }

        val twoGoodbyesAtOneEnd: DSLScenarioBuilder.() -> Unit = {
            initial { actor(NwLinkOrderRig::bothSayHello) }
            parallel {
                thread { actor(NwLinkOrderRig::nearSaysGoodbye) }
                thread { actor(NwLinkOrderRig::nearHearsGoodbye) }
            }
        }

        /**
         * The model checker, with [scenario] alone. A `LincheckSettings` with no `modelChecking` block runs
         * stress mode, which leaves the interleavings to the machine.
         */
        fun modelCheckSettings(scenario: DSLScenarioBuilder.() -> Unit, inOneStep: List<KClass<*>> = emptyList()) =
            LincheckSettings {
                scenarioGeneration {
                    randomScenarios = 0
                    invocationsPerScenario = INVOCATIONS
                    // Every operation returns Unit. What they did is on the link, and checked there.
                    verifier = EpsilonVerifier::class.java
                    addCustomScenario(scenario)
                }
                modelChecking {
                    // The rig's own notes are one step each, so that the switches go to the class under test.
                    val names = (inOneStep + NwLinkEnd::class).map { it.java.name }
                    addGuarantee(forClasses { it in names }.allMethods().treatAsAtomic())
                }
            }

        /** How many invocations Lincheck made. It stops early once it has run every interleaving. */
        fun interleavings(settings: LincheckSettings): Int {
            NwLinkOrderRig.made.clear()
            Lincheck.runConcurrentTest(settings, NwLinkOrderRig::class)
            return NwLinkOrderRig.made.size
        }

        /** Run [scenario] on [rig], and return what [outcome] saw, over every interleaving that was run. */
        fun <T> modelCheck(
            rig: KClass<out NwLinkOrderRig>,
            scenario: DSLScenarioBuilder.() -> Unit,
            outcome: (NwLinkOrderRig) -> T,
        ): Set<T> {
            NwLinkOrderRig.made.clear()
            Lincheck.runConcurrentTest(modelCheckSettings(scenario), rig)
            return NwLinkOrderRig.made.mapTo(mutableSetOf(), outcome)
        }
    }
}

/** One end of the link: its [NwLinkOrder], and what it has written. */
class NwLinkEnd {
    internal val order = NwLinkOrder()
    private val link = ConcurrentLinkedQueue<String>()

    /** Set by the one coroutine that reads this end. */
    @Volatile var readTheirGoodbye = false

    @Volatile var closed = false

    /** Whether the far end's goodbye had been dealt with before this end began on its own. */
    @Volatile var readFirst = false

    fun write(frame: String) {
        link += frame
    }

    fun written(): List<String> = link.toList()
}

/**
 * The seam's part in [NwLinkOrder], cut down to the calls it makes. [openedLoop] is
 * `NwSeam.connectionOpenedLoop`; [hearHello] is `bytesReceivedLoop` reading the far end's hello; [displace] is
 * the same loop finding a better link; [app] is `sendTo`.
 *
 * Those use the near end only. [bothSayHello] sets up both, and the operations after it retire the link at
 * each end and read the goodbyes, which is `startDrain` and the goodbye arm of `processFrame`.
 */
open class NwLinkOrderRig {
    val near = NwLinkEnd()
    val far = NwLinkEnd()

    /** What the seam keeps under its lock about this link. */
    private class Routing {
        var published = false
        var displaced = false
        var sends = 0
    }

    private val routing = Routing()

    protected open val waitsForOurHello: Boolean get() = true
    protected open val leavesTheGoodbyeToTheLastWriter: Boolean get() = true

    /** Whether an end that has written its goodbye closes the link. [told] is what [NwLinkOrder] said. */
    protected open fun closesOnWriting(end: NwLinkEnd, told: Boolean): Boolean = told

    init {
        // Lincheck undoes an invocation's writes to static state. It makes the rig outside the invocation.
        made += this
    }

    @Operation
    suspend fun openedLoop() {
        near.order.offerHello { near.write(HELLO) }
    }

    @Operation
    suspend fun hearHello() {
        if (waitsForOurHello) near.order.helloFirst { near.write(HELLO) } else near.order.offerHello { near.write(HELLO) }
        synchronized(routing) { routing.published = true }
    }

    @Operation
    fun publish() = atOnce { hearHello() }

    @Operation
    fun displace() {
        val hadIt = synchronized(routing) { routing.published.also { routing.displaced = it } }
        if (hadIt && (near.order.retire() || !leavesTheGoodbyeToTheLastWriter)) sayGoodbye(near)
    }

    @Operation
    suspend fun app() {
        val chosen = synchronized(routing) {
            (routing.published && !routing.displaced).also {
                if (it) {
                    routing.sends++
                    near.order.beginSend()
                }
            }
        }
        if (chosen) finishSend(near)
    }

    @Operation
    fun bothSayHello() {
        for (end in listOf(near, far)) {
            atOnce { end.order.offerHello { end.write(HELLO) } }
        }
        routing.displaced = true
    }

    @Operation
    fun nearSaysGoodbye() = retire(near)

    @Operation
    fun nearHearsGoodbye() {
        near.order.theirGoodbye()
    }

    @Operation
    fun farSaysGoodbye() = retire(far)

    @Operation
    fun bothRead() {
        read(at = near, from = far)
        read(at = far, from = near)
    }

    @Validate
    fun everyFrameIsInItsPlaceAndTheRightEndClosed() {
        val expected = buildList {
            add(HELLO)
            repeat(routing.sends) { add(DATA) }
            if (routing.displaced) add(GOODBYE)
        }
        check(near.written() == expected) { "expected $expected on the link, found ${near.written()}" }
        check(listOf(near, far).none { it.closed && it.readFirst }) { "an end closed over what it had just written" }
        if (far.readTheirGoodbye) check(near.closed || far.closed) { "nobody closed the link" }
    }

    private fun retire(end: NwLinkEnd) {
        end.readFirst = end.readTheirGoodbye
        if (end.order.retire()) sayGoodbye(end)
    }

    private suspend fun finishSend(end: NwLinkEnd) =
        end.order.send(onGoodbyeDue = { sayGoodbye(end) }) { end.write(DATA) }

    private fun sayGoodbye(end: NwLinkEnd) {
        end.write(GOODBYE)
        if (closesOnWriting(end, told = end.order.goodbyeWritten())) end.closed = true
    }

    private fun read(at: NwLinkEnd, from: NwLinkEnd) {
        if (at.readTheirGoodbye || GOODBYE !in from.written()) return
        if (at.order.theirGoodbye()) at.closed = true
        at.readTheirGoodbye = true
    }

    /** Lincheck takes no suspending operation before the parallel part, nor in a scenario with one after it. */
    private fun atOnce(block: suspend () -> Unit) =
        block.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })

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

class LeavesEveryCloseToTheReader : NwLinkOrderRig() {
    override fun closesOnWriting(end: NwLinkEnd, told: Boolean): Boolean = false
}

class LaterWriterCloses : NwLinkOrderRig() {
    override fun closesOnWriting(end: NwLinkEnd, told: Boolean): Boolean = end.readTheirGoodbye
}
