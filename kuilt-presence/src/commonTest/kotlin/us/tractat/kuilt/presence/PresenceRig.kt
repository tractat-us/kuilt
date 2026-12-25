@file:OptIn(TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.presence

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.gossip.RelayAuthor
import us.tractat.kuilt.gossip.RelayEntry
import us.tractat.kuilt.gossip.RelayPolicy
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PresenceStatement
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.GossipMesh
import us.tractat.kuilt.test.fabric.MeshShape
import us.tractat.kuilt.test.fabric.inMemoryGossipMeshOf
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

internal const val BOARD = "chess/lobby"

/** The wall clock every rig starts at, so that a real-looking counter is far above a hand-written one. */
internal val START: Instant = Instant.fromEpochMilliseconds(0) + 20_000.days

internal fun presenceTest(body: suspend TestScope.() -> Unit) =
    runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

/** A wall clock that moves with the test's time, and can be [set] ahead or back. */
internal class WallClock(
    private val scope: TestScope,
    var set: Duration = Duration.ZERO,
) : Clock {
    override fun now(): Instant = START + scope.currentTime.milliseconds + set
}

/** A clock and a time source that move only when told, each on its own. */
internal class HandClocks : Clock {
    val monotonic = TestTimeSource()
    var wall = START

    override fun now(): Instant = wall
}

/** One device that runs a [LeasedPresence]. */
internal class Honest(
    val presence: LeasedPresence,
    val key: DeviceKey,
    val wall: WallClock,
    private val scope: CoroutineScope,
) {
    fun shows(other: DeviceKey): Boolean = other.id in presence.live.value

    fun shown(): Set<DeviceKeyName> = presence.live.value.keys.map { DeviceKeyName(it.value) }.toSet()

    /** The value shown for [other], or `null` when it is not there. */
    fun valueOf(other: DeviceKey): String? = presence.live.value[other.id]?.value?.decodeToString()

    /** Stops without a word, as a phone does when its battery goes. */
    fun die() = checkNotNull(scope.coroutineContext[Job]).cancel()
}

internal data class DeviceKeyName(val value: String)

/** A mesh whose first devices are honest and whose others, from index [liars], send whatever they are told. */
internal class Lobby(
    val mesh: GossipMesh,
    val honest: List<Honest>,
) {
    /** Has the liar at [index] send [statement], under a fresh and honest-looking header, to its neighbours. */
    suspend fun lie(
        index: Int,
        statement: ByteArray,
    ) = mesh.seams[index].broadcast(statement)
}

/** Sends anything, any number of times: its check finds a new author's first entry in every payload. Passes nothing on. */
private fun liarsRelay(): RelayPolicy {
    var made = 0
    return RelayPolicy.NewestPerAuthor(
        read = { RelayEntry(RelayAuthor("made-up-${made++}".encodeToByteArray()), 1) },
        verify = { false },
    )
}

internal suspend fun TestScope.lobby(
    shape: MeshShape,
    liars: Int = 0,
    config: PresenceConfig = PresenceConfig(),
    skew: (Int) -> Duration = { Duration.ZERO },
    scheme: (Int) -> KeyScheme = { FakeKeyScheme(Random(it)) },
    key: (Int) -> DeviceKey = { fakeDeviceKey(it) },
    relay: (Int) -> RelayPolicy = { presenceRelay(BOARD, config, scheme(it)) },
): Lobby {
    val honest = shape.size - liars
    val mesh = backgroundScope.inMemoryGossipMeshOf(shape) { if (it < honest) relay(it) else liarsRelay() }
    val devices = (0 until honest).map { i ->
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val wall = WallClock(this, skew(i))
        Honest(LeasedPresence.over(mesh.seams[i], key(i), BOARD, scope, wall, testScheduler.timeSource, config), key(i), wall, scope)
    }
    runCurrent()
    return Lobby(mesh, devices)
}

/** A statement signed by the fake key of [author], in the form a relay passes on. */
internal suspend fun statement(
    author: DeviceKey,
    counter: Long,
    lease: Duration,
    value: String = "",
    board: String = BOARD,
): ByteArray = PresenceStatement.sign(author, board, counter, lease.inWholeMilliseconds.toInt(), value.encodeToByteArray()).wire

/** [this] with its signature's last byte changed. */
internal fun ByteArray.withAnotherSignature(): ByteArray = copyOf().also { it[lastIndex] = (it[lastIndex].toInt() xor 1).toByte() }

internal fun board(clocks: HandClocks, maxLease: Duration) = PresenceBoard(maxLease, clocks, clocks.monotonic as TimeSource)
