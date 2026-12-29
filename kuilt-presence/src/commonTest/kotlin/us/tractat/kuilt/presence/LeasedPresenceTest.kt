@file:OptIn(TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.presence

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.asksOnlyThisDevice
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.MeshShape
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** [LeasedPresence] among honest devices, on lines and joined groups, and on one device's own channel. */
class LeasedPresenceTest {
    private val lease = 15.seconds

    // ── Several devices ───────────────────────────────────────────────────────

    /**
     * Every check takes 1 to 80 ms, and every device's clock is wrong by days. One device's battery
     * goes at a random moment. Each other device must show it for its whole lease, counted from its last
     * heartbeat, and drop it soon after: the slack is what the slowest path could take.
     */
    @Test
    fun departedDeviceGoesWithinOneLeaseInALine() = departedDeviceGoesWithinOneLease(MeshShape.line(6), hops = 5, seeds = 0 until 3)

    @Test
    fun departedDeviceGoesWithinOneLeaseInTwoClusters() = departedDeviceGoesWithinOneLease(MeshShape.bridgedClusters(4), hops = 4, seeds = 0 until 2)

    /** A test of its own: with the other two seeds it comes close to the limit on Apple targets (#4703). */
    @Test
    fun departedDeviceGoesWithinOneLeaseInTwoClustersWithAThirdSeed() = departedDeviceGoesWithinOneLease(MeshShape.bridgedClusters(4), hops = 4, seeds = 2 until 3)

    private fun departedDeviceGoesWithinOneLease(shape: MeshShape, hops: Int, seeds: IntRange) =
        presenceTest {
            for (seed in seeds) {
                val random = Random(seed)
                val lastSigned = mutableMapOf<String, Long>()
                val lobby = lobby(
                    shape,
                    skew = { random.nextInt(-5_000, 5_000).days },
                    scheme = { FakeKeyScheme(Random(it)) { op -> if (op is FakeKeyOperation.Verify) delay(random.nextInt(1, 81).milliseconds) } },
                    key = { i -> FakeKeyScheme(Random(i)) { op -> if (op is FakeKeyOperation.Sign) lastSigned[op.key.value] = currentTime }.key(i) },
                )
                lobby.honest.forEach {
                    it.presence.publish("here".encodeToByteArray())
                    advanceTimeBy(random.nextInt(0, 2_000).milliseconds)
                }
                advanceTimeBy((20_000 + random.nextInt(0, 5_000)).milliseconds)
                val gone = random.nextInt(shape.size)
                val victim = lobby.honest[gone]
                val others = lobby.honest - victim
                val seenByAll = others.all { it.shows(victim.key) }
                victim.die()
                lobby.mesh.seams[gone].close()

                val sinceLast = { (currentTime - lastSigned.getValue(victim.key.id.value)).milliseconds }
                advanceTimeBy(lease - sinceLast() - 1.milliseconds)
                runCurrent()
                val fullLease = others.count { it.shows(victim.key) }
                advanceTimeBy(1.milliseconds)
                runCurrent()
                val lateToGo = others.count { it.shows(victim.key) }
                val slack = 80.milliseconds * hops * shape.size
                advanceTimeBy(slack)
                runCurrent()
                val where = "${shape.size} devices, seed $seed"
                assertAll(
                    { assertTrue(seenByAll, "rig: everyone had heard it, $where") },
                    { assertEquals(others.size, fullLease, "shown for the whole lease, $where") },
                    { assertTrue(lateToGo > 0, "rig: some heartbeats took time to come, $where") },
                    { assertEquals(0, others.count { it.shows(victim.key) }, "and gone $slack later, $where") },
                )
            }
        }

    @Test
    fun aNewcomerSeesNobodyUntilTheyNextSpeak() =
        presenceTest {
            val lobby = lobby(MeshShape.line(4).without(2, 3))
            val names = lobby.honest.map { DeviceKeyName(it.key.id.value) }
            lobby.honest.take(3).forEach { it.presence.publish("here".encodeToByteArray()) }
            advanceTimeBy(7.seconds)
            // Device 1 goes without a word, and is still on everyone's board when the newcomer arrives.
            lobby.honest[1].die()
            lobby.mesh.link(2, 3)
            advanceTimeBy(2.seconds)
            val onArrival = lobby.honest[3].shown()
            val stillShown = lobby.honest[2].shows(lobby.honest[1].key)
            advanceTimeBy(4.seconds)
            assertAll(
                { assertTrue(stillShown, "rig: there was a row to hand over") },
                { assertEquals(emptySet(), onArrival) },
                { assertEquals(setOf(names[0], names[2]), lobby.honest[3].shown(), "filled in a third of a lease, with nobody departed") },
            )
        }

    @Test
    fun aDepartureCrossesTheMeshAtOnceAndPublishingReturns() =
        presenceTest {
            val lobby = lobby(MeshShape.bridgedClusters(3))
            val far = lobby.honest[5]
            val near = lobby.honest[0]
            near.presence.publish("one".encodeToByteArray())
            runCurrent()
            val first = far.valueOf(near.key)
            near.presence.publish("two".encodeToByteArray())
            runCurrent()
            val second = far.valueOf(near.key)
            near.presence.leave()
            runCurrent()
            val left = far.valueOf(near.key)
            advanceTimeBy(1.minutes)
            val silent = far.valueOf(near.key)
            near.presence.publish("three".encodeToByteArray())
            runCurrent()
            assertEquals(listOf("one", "two", null, null, "three"), listOf(first, second, left, silent, far.valueOf(near.key)))
        }

    /** The monotonic clock stops for a phone's sleep and its timers with it, and only the wall clock moves. */
    @Test
    fun aDeviceThatWakesDropsWhatLapsedWithinASecond() =
        presenceTest {
            val lobby = lobby(MeshShape.line(2))
            val (author, reader) = lobby.honest
            author.presence.publish("here".encodeToByteArray())
            advanceTimeBy(1.seconds)
            author.die()
            val before = reader.shows(author.key)
            reader.wall.set += 20.seconds
            advanceTimeBy(1_001.milliseconds)
            assertEquals(listOf(true, false), listOf(before, reader.shows(author.key)))
        }

    // ── What one device says ──────────────────────────────────────────────────

    /**
     * One device over a channel with [peers] neighbours, and when it signed and sent, in milliseconds
     * since [ready]. [beforeSend] runs before each statement goes to a neighbour.
     */
    private inner class Speaker(
        private val test: TestScope,
        peers: Int = 1,
        maxPayloadBytes: Int? = null,
        private val beforeSign: suspend () -> Unit = {},
        private val beforeSend: suspend (PeerId) -> Unit = {},
        private val onFlush: suspend () -> FlushOutcome = { FlushOutcome.Unsupported },
    ) {
        val signedAt = mutableListOf<Long>()
        val sentAt = mutableListOf<Long>()
        private var readyAt = 0L
        val scope = CoroutineScope(test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext[Job]))
        val base = FakeSeam(PeerId("self"), setOf(PeerId("self")) + (1..peers).map { PeerId("peer-$it") })
        private val channel = object : Seam by base {
            override val maxPayloadBytes: Int? = maxPayloadBytes

            override suspend fun flush(timeout: Duration): FlushOutcome = onFlush()

            override suspend fun sendTo(
                peer: PeerId,
                payload: ByteArray,
            ) {
                if (HeartbeatPartitionDetector.isHeartbeatFrame(payload)) {
                    // A neighbour that never answered would be taken for silent, and sent nothing after 15 s.
                    base.deliver(peer, HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray())
                } else {
                    beforeSend(peer)
                    sentAt += test.currentTime - readyAt
                }
                base.sendTo(peer, payload)
            }
        }
        private val scheme = FakeKeyScheme(Random(1)) {
            if (it is FakeKeyOperation.Sign) {
                beforeSign()
                signedAt += test.currentTime - readyAt
            }
        }
        val wall = WallClock(test)
        val presence = LeasedPresence.open(
            channel, scheme.key(1), scheme, BOARD, scope, Random(1), wall, test.testScheduler.timeSource,
        )

        /** Waits until the relay has found its neighbours, and starts the count. */
        fun ready() {
            test.advanceTimeBy(1.seconds)
            readyAt = test.currentTime
        }

        suspend fun publish(value: String = "here") = presence.publish(value.encodeToByteArray())
    }

    @Test
    fun itSpeaksEveryThirdOfTheLeaseUntilItLeaves() =
        presenceTest {
            val speaker = Speaker(this)
            speaker.ready()
            speaker.publish()
            advanceTimeBy(12.seconds)
            speaker.publish("changed")
            advanceTimeBy(6.seconds)
            speaker.presence.leave()
            speaker.presence.leave()
            advanceTimeBy(1.minutes)
            assertAll(
                { assertEquals(listOf(0L, 5_000, 10_000, 12_000, 17_000, 18_000), speaker.sentAt, "a publish restarts the wait") },
                { assertEquals(speaker.sentAt, speaker.signedAt, "and nothing is signed after the one departure") },
            )
        }

    /** An app opens its board and publishes in the same breath, before the relay has found a neighbour. */
    @Test
    fun aFirstWordNobodyHeardIsSaidAgainAsSoonAsSomeoneIsThere() =
        presenceTest {
            val early = Speaker(this)
            early.publish()
            val alone = Speaker(this, peers = 0)
            alone.publish()
            advanceTimeBy(1.seconds)
            val earlySent = early.sentAt.toList()
            // Past a heartbeat, which nobody heard either.
            advanceTimeBy(6.seconds)
            alone.base.addPeer(PeerId("peer-1"))
            advanceTimeBy(1.seconds)
            val aloneSent = alone.sentAt.toList()
            alone.base.addPeer(PeerId("peer-2"))
            advanceTimeBy(1.seconds)
            assertAll(
                { assertTrue(earlySent.single() <= 200, "within the relay's own delay: $earlySent") },
                { assertTrue(aloneSent.single() in 7_000..7_200, "7 s in, when the first arrived: $aloneSent") },
                { assertEquals(aloneSent, alone.sentAt, "a second neighbour waits for the next heartbeat") },
            )
        }

    /** The user sets the clock ahead. No neighbour went quiet, so none may be left out of a heartbeat. */
    @Test
    fun aClockSetAheadSilencesNobody() =
        presenceTest {
            val speaker = Speaker(this)
            speaker.ready()
            speaker.publish()
            advanceTimeBy(3.seconds)
            speaker.wall.set += 1.hours
            advanceTimeBy(18.seconds)
            assertEquals(listOf(0L, 5_000, 10_000, 15_000, 20_000), speaker.sentAt)
        }

    @Test
    fun leavingWithoutHavingPublishedSaysNothing() =
        presenceTest {
            val speaker = Speaker(this)
            speaker.ready()
            speaker.presence.leave()
            assertEquals(emptyList(), speaker.sentAt)
        }

    /** `leave` is called while the first `publish` waits for a signature. It was called last, so it wins. */
    @Test
    fun aDepartureFollowsThePublishItOvertook() =
        presenceTest {
            val speaker = Speaker(this, beforeSign = { delay(100.milliseconds) })
            speaker.ready()
            backgroundScope.launch { speaker.publish() }
            runCurrent()
            backgroundScope.launch { speaker.presence.leave() }
            advanceTimeBy(1.minutes)
            assertEquals(listOf(100L, 200L), speaker.sentAt)
        }

    /** A heartbeat is stuck in the key's hardware, and the app does not wait for it. */
    @Test
    fun leavingStopsTheHeartbeatsEvenWhenItIsGivenUpOn() =
        presenceTest {
            var stuck = false
            val speaker = Speaker(this, beforeSign = { if (stuck) delay(30.seconds) })
            speaker.ready()
            speaker.publish()
            stuck = true
            advanceTimeBy(6.seconds)
            val left = withTimeoutOrNull(1.seconds) { speaker.presence.leave() }
            stuck = false
            advanceTimeBy(5.minutes)
            assertAll(
                { assertNull(left, "rig: the departure could not go") },
                { assertEquals(listOf(0L, 35_000L), speaker.sentAt, "the heartbeat that was stuck, and no more") },
            )
        }

    /** Every send takes 2 s. Closing drops what is still queued, so the departure must be gone by then. */
    @Test
    fun aDepartureOnASlowLinkArrivesThoughTheAppClosesNext() =
        presenceTest {
            val (host, guest) = pair()
            val link = host.channel("presence")
            val slow = object : Seam by link {
                override suspend fun sendTo(
                    peer: PeerId,
                    payload: ByteArray,
                ) {
                    delay(2.seconds)
                    link.sendTo(peer, payload)
                }
            }
            val key = fakeDeviceKey(1)
            val ada = openFake(slow, key)
            val bob = openFake(guest, fakeDeviceKey(2))
            advanceTimeBy(1.seconds)
            ada.publish("ada".encodeToByteArray())
            advanceTimeBy(3.seconds)
            val before = bob.live.value.keys
            ada.leave()
            ada.close()
            runCurrent()
            assertAll(
                { assertEquals(setOf(key.id), before, "rig: there was a row") },
                { assertEquals(emptySet(), bob.live.value.keys) },
            )
        }

    /** The link can't tell what a close would lose. There the neighbour's kuilt says what it has read, and that takes a moment (#4908). */
    @Test
    fun leavingWaitsForTheNeighbourToHaveTheDeparture() =
        presenceTest {
            val speaker = Speaker(this, onFlush = { if (asksOnlyThisDevice()) FlushOutcome.Unsupported else FlushOutcome.Drained.also { delay(2.seconds) } })
            speaker.ready()
            speaker.publish()
            val began = currentTime
            speaker.presence.leave()
            assertEquals(2_000L, currentTime - began)
        }

    /** One neighbour of two stops reading for good (#4482). */
    @Test
    fun aNeighbourThatHangsHoldsLeaveForAThirdOfTheLeaseAtMost() =
        presenceTest {
            val speaker = hungSpeaker()
            val began = currentTime
            speaker.presence.leave()
            val took = currentTime - began
            advanceTimeBy(1.minutes)
            assertAll(
                { assertEquals(5_000L, took) },
                { assertEquals(listOf(0L, 5_000, 6_000), speaker.sentAt, "the other neighbour heard at once") },
                { assertEquals(speaker.sentAt, speaker.signedAt, "and no heartbeat came while it waited") },
            )
        }

    @Test
    fun aDeviceThatComesBackDoesNotWaitForItsDeparture() =
        presenceTest {
            val speaker = hungSpeaker()
            val leaving = backgroundScope.launch { speaker.presence.leave() }
            advanceTimeBy(1.seconds)
            val stillLeaving = leaving.isActive
            speaker.publish("back")
            assertAll(
                { assertTrue(stillLeaving, "rig: the departure is waiting") },
                { assertEquals(listOf(0L, 5_000, 6_000, 7_000), speaker.sentAt) },
            )
        }

    /** Published at 0, and now at 6 s. One of its two neighbours has never taken a statement. */
    private suspend fun TestScope.hungSpeaker(): Speaker {
        val speaker = Speaker(this, peers = 2, beforeSend = { if (it == PeerId("peer-1")) awaitCancellation() })
        speaker.ready()
        speaker.publish()
        advanceTimeBy(6.seconds)
        return speaker
    }

    @Test
    fun aKeyThatCannotSignChangesNothingAndTheNextHeartbeatIsTried() =
        presenceTest {
            var broken = false
            val speaker = Speaker(this, beforeSign = { check(!broken) { "no provider" } })
            speaker.ready()
            speaker.publish()
            broken = true
            assertFailsWith<IllegalStateException> { speaker.publish("other") }
            advanceTimeBy(6.seconds)
            val whileBroken = speaker.sentAt.toList()
            broken = false
            advanceTimeBy(5.seconds)
            assertAll(
                { assertEquals(listOf(0L), whileBroken) },
                { assertEquals(listOf(0L, 10_000L), speaker.sentAt) },
            )
        }

    /** The key locks after the first word, and the first neighbour comes while it is locked. */
    @Test
    fun aFirstWordThatCannotBeSignedIsTriedOnceEveryThirdOfTheLease() =
        presenceTest {
            var broken = false
            val triedAt = mutableListOf<Long>()
            val speaker = Speaker(this, peers = 0, beforeSign = {
                triedAt += currentTime
                // Tries with no wait between them would hold the clock still, and this test with it.
                if (triedAt.size > 20) awaitCancellation()
                check(!broken) { "the key is locked" }
            })
            speaker.publish()
            broken = true
            advanceTimeBy(2.seconds)
            speaker.base.addPeer(PeerId("peer-1"))
            advanceTimeBy(8.seconds)
            val whileBroken = triedAt.drop(1)
            broken = false
            advanceTimeBy(4.seconds)
            val met = whileBroken.first()
            assertAll(
                { assertTrue(met in 2_000..2_200, "tried when the neighbour came: $met") },
                { assertEquals(listOf(met, met + 5_000), whileBroken) },
                { assertEquals(listOf(met + 10_000), speaker.sentAt, "said at the first try that could be signed") },
            )
        }

    @Test
    fun aValueNobodyWouldReceiveIsRefusedToTheCaller() =
        presenceTest {
            val roomy = Speaker(this)
            val tight = Speaker(this, maxPayloadBytes = 500)
            roomy.ready()
            assertFailsWith<IllegalArgumentException> { roomy.presence.publish(ByteArray(1_025)) }
            roomy.presence.publish(ByteArray(1_024))
            val refused = assertFailsWith<PayloadTooLarge> { tight.presence.publish(ByteArray(500)) }
            val nothingSent = tight.sentAt.size
            tight.presence.publish(ByteArray(refused.budgetBytes))
            val largest = tight.base.directed.maxOf { it.second.size }
            assertAll(
                { assertEquals(1, roomy.sentAt.size, "control: the longest allowed") },
                { assertEquals(0, nothingSent) },
                { assertEquals(500, largest, "the budget it names just fits") },
            )
        }

    // ── Ending ────────────────────────────────────────────────────────────────

    private suspend fun TestScope.watched(): Triple<Lobby, Honest, Honest> {
        val lobby = lobby(MeshShape.line(2))
        val (author, reader) = lobby.honest
        author.presence.publish("here".encodeToByteArray())
        runCurrent()
        assertTrue(reader.shows(author.key), "rig: there is a row")
        return Triple(lobby, author, reader)
    }

    @Test
    fun closingEmptiesTheBoardAndClosesTheChannel() =
        presenceTest {
            val (lobby, _, reader) = watched()
            reader.presence.close()
            runCurrent()
            assertAll(
                { assertEquals(emptySet(), reader.shown()) },
                { assertIs<SeamState.Torn>(lobby.mesh.seams[1].state.value) },
            )
            assertFailsWith<IllegalStateException> { reader.presence.publish(ByteArray(0)) }
        }

    @Test
    fun cancellingItsScopeEmptiesTheBoardAndStopsIt() =
        presenceTest {
            val (lobby, author, reader) = watched()
            reader.die()
            runCurrent()
            val afterCancel = reader.shown()
            author.presence.publish("again".encodeToByteArray())
            runCurrent()
            assertAll(
                { assertEquals(emptySet(), afterCancel) },
                { assertEquals(emptySet(), reader.shown()) },
                { assertIs<SeamState.Woven>(lobby.mesh.seams[1].state.value, "the channel is the app's to close, by close()") },
            )
            assertFailsWith<IllegalStateException> { reader.presence.publish(ByteArray(0)) }
        }

    /** The link dies under a device. What it shows runs out by itself, and it stops talking. */
    @Test
    fun whenTheLinkIsGoneTheRowsRunOut() =
        presenceTest {
            val (lobby, author, reader) = watched()
            lobby.mesh.seams[1].close()
            advanceTimeBy(14.seconds)
            val before = reader.shows(author.key)
            advanceTimeBy(2.seconds)
            assertEquals(listOf(true, false), listOf(before, reader.shows(author.key)))
        }

    @Test
    fun whenTheLinkIsGoneItSignsNoMore() =
        presenceTest {
            val speaker = Speaker(this)
            speaker.ready()
            speaker.publish()
            advanceTimeBy(6.seconds)
            speaker.base.tear()
            advanceTimeBy(1.minutes)
            assertEquals(listOf(0L, 5_000), speaker.signedAt)
        }

    // ── The whole of it ───────────────────────────────────────────────────────

    /** Two devices joined by a mux channel, as an app has them, for an hour of the relay's own pings. */
    @Test
    fun aDeviceThatStaysIsShownForAnHourAndGoesWhenItsAppCloses() =
        presenceTest {
            val (host, guest) = pair()
            val adaKey = fakeDeviceKey(1)
            val ada = openFake(host, adaKey)
            val bob = openFake(guest, fakeDeviceKey(2))
            ada.publish("ada".encodeToByteArray())
            advanceTimeBy(1.seconds)
            var missing = 0
            repeat(720) {
                if (bob.live.value[adaKey.id]?.value?.decodeToString() != "ada") missing++
                advanceTimeBy(5.seconds)
            }
            ada.close()
            advanceTimeBy(16.seconds)
            assertAll(
                { assertEquals(0, missing) },
                { assertEquals(emptyMap(), bob.live.value) },
            )
        }

    /** The sample checks real signatures, so its neighbour here has a real key. */
    @Test
    fun theSampleShowsTheNicknamesInTheLobby() =
        presenceTest {
            val (host, guest) = pair()
            val bobIsShown = CompletableDeferred<List<String>>()
            val adaKey = DeviceKey.generate()
            val app = backgroundScope.launch {
                sampleLeasedPresence(host, adaKey, "ada", backgroundScope, Random(1), WallClock(this@presenceTest), testScheduler.timeSource) {
                    if (it.isNotEmpty()) bobIsShown.complete(it)
                }
            }
            val bob = LeasedPresence.open(
                guest.channel("presence"), DeviceKey.generate(), BOARD, backgroundScope, Random(2), WallClock(this), testScheduler.timeSource,
            )
            bob.publish("bob".encodeToByteArray())
            val shown = bobIsShown.await()
            app.cancel()
            assertEquals(listOf("bob"), shown)
        }

    @Test
    fun theLeavingSampleTakesTheRowOffAtOnceAndCloses() =
        presenceTest {
            val (lobby, author, reader) = watched()
            sampleLeavingPresence(author.presence)
            runCurrent()
            assertAll(
                { assertEquals(emptySet(), reader.shown()) },
                { assertIs<SeamState.Torn>(lobby.mesh.seams[0].state.value) },
            )
        }

    /** Real keys, on each target's own provider. Time is not under test, so nothing is allowed to run out. */
    @Test
    fun realKeysAreShownToEachOther() =
        presenceTest {
            val (host, guest) = pair()
            val config = PresenceConfig(lease = 20.days, maxLease = 20.days, forgetAfter = 40.days)
            suspend fun open(mux: NamedMux, seed: Int): Pair<DeviceKey, LeasedPresence> {
                val key = DeviceKey.generate()
                return key to LeasedPresence.open(
                    mux.channel("presence"), key, BOARD, backgroundScope, Random(seed), WallClock(this), testScheduler.timeSource, config,
                )
            }
            val (adaKey, ada) = open(host, 1)
            val (bobKey, bob) = open(guest, 2)
            runCurrent()
            ada.publish("ada".encodeToByteArray())
            bob.publish("bob".encodeToByteArray())
            val seenByBob = bob.live.first { it.isNotEmpty() }
            val seenByAda = ada.live.first { it.isNotEmpty() }
            assertAll(
                { assertEquals(mapOf(adaKey.id to "ada"), seenByBob.mapValues { it.value.value.decodeToString() }) },
                { assertEquals(mapOf(bobKey.id to "bob"), seenByAda.mapValues { it.value.value.decodeToString() }) },
            )
        }

    private suspend fun TestScope.pair(): Pair<NamedMux, NamedMux> {
        val loom = InMemoryLoom()
        val host = loom.host(Pattern("lobby"))
        val guest = loom.join(InMemoryTag("lobby"))
        return NamedMux(host, backgroundScope) to NamedMux(guest, backgroundScope)
    }

    private fun TestScope.openFake(mux: NamedMux, key: DeviceKey) = openFake(mux.channel("presence"), key)

    private fun TestScope.openFake(channel: Seam, key: DeviceKey) =
        LeasedPresence.open(
            channel, key, FakeKeyScheme(Random(9)), BOARD, backgroundScope, Random(9), WallClock(this), testScheduler.timeSource,
        )
}
