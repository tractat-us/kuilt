package us.tractat.kuilt.heddle

import kotlinx.coroutines.sync.Semaphore
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/** PROBE(3995): kotlinx's own Semaphore under the same rig, to see whether Lincheck reports a leak there too. */
class SemaphoreLincheckProbe {
    private val semaphore = Semaphore(1)
    private val held = AtomicInteger()

    @Operation
    suspend fun acquire(): Int {
        semaphore.acquire()
        return held.incrementAndGet()
    }

    @Operation
    fun release(): Boolean {
        while (true) {
            val h = held.get()
            if (h == 0) return false
            if (held.compareAndSet(h, h - 1)) {
                semaphore.release()
                return true
            }
        }
    }

    @Validate
    fun checkInvariants() {
        check(semaphore.availablePermits + held.get() == 1) {
            "a permit leaked: ${semaphore.availablePermits} available, ${held.get()} held"
        }
    }

    @Test
    fun modelCheck() {
        val settings = LincheckSettings {
            scenarioGeneration {
                randomScenarios = 30
                invocationsPerScenario = 500
                threads = 2
                operationsPerThread = 2
                operationsBefore = 1
                operationsAfter = 1
            }
            modelChecking { analyzeStdLib = true }
        }
        Lincheck.runConcurrentTest(settings, this::class)
    }
}
