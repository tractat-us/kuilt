package us.tractat.kuilt.heddle

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Writes the two allocator oracle fixtures, [ALLOCATOR_ORACLE_TRACE] and
 * [ALLOCATOR_SCHEDULE_ORACLE_TRACE], from the engine in the working tree. Not a test: it is excluded
 * from every test task unless asked for, at the task level, so it is absent from the results XML
 * rather than present and green:
 *
 *     ./gradlew :kuilt-heddle-core:jvmTest -Pheddle.oracle.record=true --tests '*AllocatorOracleRecorder'
 *
 * Run it for a change that is *meant* to move a pick or a byte of the wake memory, commit the diff,
 * and say in the PR which change it records. Run on an engine that should not move anything, it
 * must leave both files exactly as they are: that is a check of the fixtures as much as of the
 * engine. To record from an older engine, put that engine's `FairShareAllocator.kt` in the tree,
 * run this, and put the current one back.
 *
 * A Gradle test runs in the module's directory, so the paths below are relative to it.
 */
class AllocatorOracleRecorder {

    @Test
    fun record() {
        val dir = File("src/commonTest/kotlin/us/tractat/kuilt/heddle")
        assertTrue(dir.isDirectory, "run from :kuilt-heddle-core's directory, as Gradle does: ${dir.absolutePath}")

        val picks = AllocatorOracleTest()
        val pickTally = AllocatorOracleTest.Tally()
        write(
            File(dir, "AllocatorOracleTrace.kt"),
            name = "ALLOCATOR_ORACLE_TRACE",
            kdoc = listOf(
                "[AllocatorOracleTest]'s recorded trace: what [AllocatorOracleTest.trace] answered for each seed, one",
                "string per seed. Written by `AllocatorOracleRecorder`, never by hand; the PR that last changed it says",
                "which engine it records.",
            ),
            traces = (0 until AllocatorOracleTest.SEEDS).map { picks.trace(it, pickTally) },
        )
        println("ALLOCATOR-ORACLE $pickTally")

        val schedules = AllocatorScheduleOracleTest()
        val scheduleTally = AllocatorScheduleOracleTest.Tally()
        write(
            File(dir, "AllocatorScheduleOracleTrace.kt"),
            name = "ALLOCATOR_SCHEDULE_ORACLE_TRACE",
            kdoc = listOf(
                "[AllocatorScheduleOracleTest]'s recorded trace: what [AllocatorScheduleOracleTest.trace] answered for",
                "each seed, one string per seed. Written by `AllocatorOracleRecorder`, never by hand; the PR that last",
                "changed it says which engine it records.",
            ),
            traces = (0 until AllocatorScheduleOracleTest.SEEDS).map { schedules.trace(it, scheduleTally) },
        )
        println("SCHEDULE-ORACLE $scheduleTally")
    }

    /** A Kotlin source declaring [name] as one raw string per trace, in the layout the oracles read. */
    private fun write(file: File, name: String, kdoc: List<String>, traces: List<List<String>>) {
        val text = buildString {
            append("package us.tractat.kuilt.heddle\n\n/**\n")
            kdoc.forEach { append(" * ").append(it).append('\n') }
            append(" */\ninternal val ").append(name).append(": List<String> = listOf(\n")
            for (lines in traces) {
                append("    \"\"\"\n")
                lines.forEach { append(it).append('\n') }
                append("    \"\"\",\n")
            }
            append(")\n")
        }
        file.writeText(text)
    }
}
