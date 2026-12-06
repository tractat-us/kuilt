@file:OptIn(ExperimentalAtomicApi::class)

package us.tractat.kuilt.heddle

import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where each of a stress's callers got to, so a run that loses one can name it (#3559).
 *
 * A caller launched with the default start and cancelled from outside before a thread picked it up
 * never runs its body at all, so neither its work nor its `finally` happens: under CI load that is
 * a real outcome, and one CI run showed it as `finished=2999` of 3,000 with nothing left earmarked or
 * waiting. It is counted here as [Phase.NOT_STARTED], and is legitimate only for a caller that was
 * cancelled from outside. Any other caller that did not reach [Phase.FINISHED] is lost, and
 * [report] names it with its last phase and its job's state.
 */
internal class CallerPhases(private val size: Int) {

    /** A caller's progress, in order. */
    enum class Phase { NOT_STARTED, ARRIVING, WAITING, HOLDING, FINISHED }

    private val phases = Array(size) { AtomicInt(Phase.NOT_STARTED.ordinal) }
    private val jobs = arrayOfNulls<Job>(size)

    /** Record [job] as caller [index]'s, from the coroutine that launched it. */
    fun track(index: Int, job: Job) {
        jobs[index] = job
    }

    /** Caller [index] has reached [phase]. */
    fun enter(index: Int, phase: Phase) {
        phases[index].store(phase.ordinal)
    }

    /** Read once every caller's job has completed. [cancelledFromOutside] says which callers had an outside cancel. */
    fun report(cancelledFromOutside: (Int) -> Boolean): Report {
        val notStarted = (0 until size).filter { phases[it].load() == Phase.NOT_STARTED.ordinal }
        val lost = (0 until size)
            .filter { val p = phases[it].load(); p != Phase.NOT_STARTED.ordinal && p != Phase.FINISHED.ordinal }
            .map { describe(it) }
        return Report(
            notStarted = notStarted.size,
            notStartedWithoutAnOutsideCancel = notStarted.filterNot(cancelledFromOutside).map { describe(it) },
            lost = lost,
        )
    }

    private fun describe(index: Int): String {
        val job = jobs[index]
        val state = when {
            job == null -> "untracked"
            job.isCancelled -> "cancelled"
            job.isCompleted -> "completed"
            job.isActive -> "active"
            else -> "new"
        }
        return "caller $index at ${Phase.entries[phases[index].load()]}, job $state"
    }

    /**
     * [notStarted] callers never ran their body; [notStartedWithoutAnOutsideCancel] names any of them
     * nobody cancelled, which nothing explains; [lost] names every caller that started and did not finish.
     */
    class Report(val notStarted: Int, val notStartedWithoutAnOutsideCancel: List<String>, val lost: List<String>) {
        override fun toString(): String =
            "notStarted=$notStarted notStartedWithoutAnOutsideCancel=$notStartedWithoutAnOutsideCancel lost=$lost"
    }
}
