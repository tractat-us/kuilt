@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * One peer id lives several times, and at the end every board says what the last life declared last (#4828).
 *
 * Random runs against a plain model. The net delays and repeats frames, and the clock of each life is as [Run.nextSkew] says.
 * On the JVM alone, where they take 5 s: the code is common, and a native test binary takes half a minute.
 */
class PresenceBoardModelTest {
    private class Run(
        /** How far the next life's wall clock is off, from how far the last one's was. */
        val nextSkew: (Random, Duration) -> Duration,
        val cuts: Boolean = false,
        /** Another peer writes a vacate under this peer's id. */
        val forged: Boolean = false,
        val leaves: Boolean = false,
        /** Some lives, though not the last, are of a build that counts from 1. */
        val oldBuilds: Boolean = false,
    )

    private val forward: (Random, Duration) -> Duration = { r, was -> was + r.nextLong(0, 86_400).seconds }
    private val aDayEitherWay: (Random, Duration) -> Duration = { r, _ -> if (r.nextInt(3) == 0) Duration.ZERO else r.nextLong(-86_400, 86_400).seconds }
    private val aLittleBack: (Random, Duration) -> Duration = { r, was -> was - r.nextLong(1, 20).seconds }

    @Test
    fun aClockThatGoesOn() = holds(runs = 50, Run(forward, forged = true, oldBuilds = true))

    @Test
    fun aClockThatGoesOnAndCutLinks() = holds(runs = 50, Run(forward, cuts = true, forged = true, oldBuilds = true))

    @Test
    fun aClockThatGoesOnAndLeaves() = holds(runs = 50, Run(forward, cuts = true, leaves = true))

    @Test
    fun aClockThatIsFarOff() = holds(runs = 50, Run(aDayEitherWay))

    @Test
    fun aClockThatIsFarOffAndForgedVacates() = holds(runs = 50, Run(aDayEitherWay, forged = true))

    @Test
    fun aClockThatIsFarOffAndLeaves() = holds(runs = 50, Run(aDayEitherWay, leaves = true))

    /** This and [aClockSetBackALittleAndCutLinks] are where runs went wrong while an instance had one answer: 3 and 8 of 200. */
    @Test
    fun aClockThatIsFarOffAndCutLinks() = holds(runs = 200, Run(aDayEitherWay, cuts = true))

    @Test
    fun aClockSetBackALittle() = holds(runs = 50, Run(aLittleBack))

    @Test
    fun aClockSetBackALittleAndCutLinks() = holds(runs = 200, Run(aLittleBack, cuts = true))

    private fun holds(runs: Int, run: Run) {
        val wrong = (0 until runs).mapNotNull { seed ->
            var verdict: String? = null
            runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { verdict = play(Random(seed), run) }
            verdict?.let { "seed $seed: $it" }
        }
        assertEquals(0, wrong.size, "of $runs runs, the first: ${wrong.firstOrNull()}")
    }

    /** `null` if the boards agree with the model. */
    private suspend fun TestScope.play(random: Random, run: Run): String? {
        val net = PresenceNet(backgroundScope, Random(random.nextLong()), maxDelay = 300.milliseconds, repeats = 0.2)
        val others = List(random.nextInt(1, 4)) { "o$it" }
        val boards = others.map { board(net.open(it), backgroundScope, random, Duration.ZERO).also(GamePresence::declarePresent) }
        val forger = raw(net.open("forger"), backgroundScope, random)
        val everybody = others + "forger" + ME.value
        fun shuffleLinks() {
            if (!run.cuts) return
            for (i in everybody.indices) for (j in 0 until i) {
                if (random.nextInt(3) == 0) net.cut(everybody[i], everybody[j]) else net.join(everybody[i], everybody[j])
            }
        }
        var skew = Duration.ZERO
        var expected: String? = null
        val log = mutableListOf<String>()
        val lives = random.nextInt(2, 7)
        for (n in 1..lives) {
            shuffleLinks()
            val parent = backgroundScope.coroutineContext
            val scope = CoroutineScope(parent + SupervisorJob(parent.job))
            val seam = net.open(ME.value)
            if (run.oldBuilds && n < lives && random.nextInt(3) == 0) {
                log += "an old build"
                liveAsAnOldBuild(raw(seam, scope, random), random)
            } else {
                skew = run.nextSkew(random, skew)
                log += "skew=$skew at=${testScheduler.currentTime}"
                val me = Declarer(board(seam, scope, random, skew), random)
                repeat(random.nextInt(1, 6)) {
                    log += me.declareSomething()
                    advance(random.upTo(4.seconds))
                    if (run.forged && random.nextInt(3) == 0) {
                        forger.mutateOrSkip { Patch(it.put(ME, "vacate", it.countOf(ME) + 1 + random.nextLong(3))) }
                        log += "forged"
                    }
                    if (random.nextInt(3) == 0) shuffleLinks()
                    advance(random.upTo(4.seconds))
                }
                if (run.leaves && random.nextBoolean()) log += me.leave()
                expected = me.last
            }
            if (n < lives) {
                advance(random.upTo(2.seconds))
                scope.cancel()
                seam.dies()
                advance(random.upTo(5.seconds))
            }
        }
        net.joinAll()
        advance(PAST_ANTI_ENTROPY)
        val got = boards.map { it.slotOf(ME)?.value } + forger.state.value.entries[ME]?.value
        return if (got.all { it == expected }) null else "expected $expected, got $got; $log"
    }

    /** One life of a host or of a player, and the model of what it last declared. */
    private class Declarer(private val board: GamePresence, private val random: Random) {
        private val isHost = random.nextBoolean()
        var last: String? = null
            private set

        private val mark get() = if (last?.endsWith(":sc") == true) ":sc" else ""

        fun declareSomething(): String = when {
            !isHost -> if (random.nextBoolean()) "present".also { board.declarePresent() } else "spectate".also { board.declareSpectate() }
            last == null -> "host".also { board.declareHost() }
            else -> when (random.nextInt(4)) {
                0 -> "host".also { board.declareHost() }
                1 -> (last.orEmpty().removeSuffix(":sc") + ":sc").also { board.declareSpectatorsClosed() }
                2 -> ("host$mark").also { board.declareAdmissionOpen() }
                else -> {
                    val voter = "v${random.nextInt(100)}"
                    (fullTableOf(voter) + mark).also { board.declareAdmissionClosed(setOf(NodeId(voter))) }
                }
            }
        }.also { last = it }

        fun leave(): String = "vacate".also {
            board.declareVacate()
            last = it
        }
    }

    private suspend fun TestScope.liveAsAnOldBuild(board: Quilter<EphemeralMap<String>>, random: Random) {
        listOf("host", "present", "spectate", "host:sc").take(random.nextInt(1, 5)).forEach { value ->
            board.mutateOrSkip { Patch(it.put(ME, value, it.countOf(ME) + 1)) }
            advance(random.upTo(3.seconds))
        }
    }

    private fun EphemeralMap<String>.countOf(id: ReplicaId): Long = entries[id]?.clock ?: 0L

    private fun Random.upTo(limit: Duration): Duration = nextLong(limit.inWholeMilliseconds).milliseconds

    private fun TestScope.board(seam: Seam, scope: CoroutineScope, random: Random, skew: Duration): GamePresence {
        val wall: Clock = { Instant.fromEpochSeconds(1_800_000_000) + testScheduler.currentTime.milliseconds + skew }.asClock()
        return GamePresence(seam, scope, expectVirtualTime = true, clock = monotonic(), random = Random(random.nextLong()), wallClock = wall)
    }

    private fun TestScope.raw(seam: Seam, scope: CoroutineScope, random: Random) = Quilter(
        seam = seam,
        initial = EphemeralMap.empty<String>(),
        valueSerializer = EphemeralMap.serializer(String.serializer()),
        scope = scope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = monotonic(),
        random = Random(random.nextLong()),
    )

    private companion object {
        val ME = ReplicaId("me")

        /** Several rounds of the anti-entropy, for the boards that were apart. */
        val PAST_ANTI_ENTROPY = 6.minutes

        /** What a host's slot says once its table is full. */
        fun fullTableOf(voter: String): String =
            "admission-closed:" + Cbor.encodeToByteArray(ListSerializer(String.serializer()), listOf(voter)).toHexString()
    }
}
