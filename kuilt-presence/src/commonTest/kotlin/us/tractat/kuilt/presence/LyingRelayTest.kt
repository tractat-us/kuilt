@file:OptIn(TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.presence

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.gossip.RelayAuthor
import us.tractat.kuilt.gossip.RelayEntry
import us.tractat.kuilt.gossip.RelayPolicy
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PresenceStatement
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.MeshShape
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a relay that lies can do to a board (#4390). One honest device reads, and a neighbour that is
 * no presence at all sends it whatever the test signs or forges.
 *
 * Forged headers, slow checks and floods of forgeries are `NewestPerAuthorRelayTest`'s, in `:kuilt-gossip`.
 */
class LyingRelayTest {
    private val lease = 15.seconds
    private val ada = fakeDeviceKey(101)
    private val bob = fakeDeviceKey(102)

    /** Honest device 0 and a liar, 1. */
    private suspend fun TestScope.fooled(
        config: PresenceConfig = PresenceConfig(),
        scheme: KeyScheme = FakeKeyScheme(Random(0)),
        relay: RelayPolicy = presenceRelay(BOARD, config, scheme),
    ): Lobby = lobby(MeshShape.line(2), liars = 1, config = config, relay = { relay })

    private suspend fun TestScope.lie(
        lobby: Lobby,
        statement: ByteArray,
    ) {
        lobby.lie(1, statement)
        runCurrent()
    }

    /**
     * As ECDSA has it: each signature has a twin that verifies too, and that anyone can make. Here the
     * twin is the fake signature with its last bit flipped.
     */
    private class TwinScheme(private val fake: KeyScheme = FakeKeyScheme(Random(0))) : KeyScheme by fake {
        override suspend fun verify(
            key: DidKey,
            message: ByteArray,
            signature: ByteArray,
        ): Boolean = fake.verify(key, message, signature) || fake.verify(key, message, signature.withAnotherSignature())
    }

    /** Ada speaks once. 10 s later a second copy of it arrives. Is she shown at 15 s, and at 25 s? */
    private suspend fun TestScope.shownAfterASecondCopy(
        relay: RelayPolicy,
        copy: (ByteArray) -> ByteArray,
    ): List<Boolean> {
        val lobby = fooled(relay = relay)
        val reader = lobby.honest[0]
        val said = statement(ada, 1, lease)
        lie(lobby, said)
        advanceTimeBy(10.seconds)
        lie(lobby, copy(said))
        advanceTimeBy(4_999.milliseconds)
        runCurrent()
        val justBefore = reader.shows(ada)
        advanceTimeBy(1.milliseconds)
        runCurrent()
        val atOneLease = reader.shows(ada)
        advanceTimeBy(9.seconds)
        return listOf(justBefore, atOneLease, reader.shows(ada))
    }

    @Test
    fun aReplayNeverRestartsTheTimer() =
        presenceTest {
            val relay = { presenceRelay(BOARD, PresenceConfig(), TwinScheme()) }
            val asSent = shownAfterASecondCopy(relay()) { it }
            val twin = shownAfterASecondCopy(relay()) { it.withAnotherSignature() }
            assertAll(
                { assertEquals(listOf(true, false, false), asSent, "the same bytes again") },
                { assertEquals(listOf(true, false, false), twin, "the signature's twin") },
            )
        }

    /** The same second copy, on a relay that tells entries apart by their bytes: Ada gets a second lease. */
    @Test
    fun control_keyedOnBytesTheTwinRestartsTheTimer() =
        presenceTest {
            val onBytes = RelayPolicy.NewestPerAuthor(
                read = { RelayEntry(RelayAuthor(it.copyOfRange(it.size - 64, it.size)), 1) },
                verify = { PresenceStatement.decode(it)?.isSignedByAuthor(TwinScheme()) ?: false },
            )
            assertEquals(listOf(true, true, true), shownAfterASecondCopy(onBytes) { it.withAnotherSignature() })
        }

    @Test
    fun aDepartureOutlastsOlderHeartbeats() =
        presenceTest {
            val lobby = fooled()
            val reader = lobby.honest[0]
            val heartbeats = (1L..4L).map { statement(ada, it, lease) }
            lie(lobby, heartbeats[0])
            val before = reader.shows(ada)
            lie(lobby, statement(ada, 5, Duration.ZERO))
            val left = reader.shows(ada)
            val undone = heartbeats.map { late ->
                lie(lobby, late)
                reader.shows(ada).also { advanceTimeBy(20.seconds) }
            }
            lie(lobby, statement(ada, 6, lease))
            assertAll(
                { assertTrue(before, "rig: she was shown") },
                { assertFalse(left, "and went at once") },
                { assertEquals(List(4) { false }, undone, "a slower path's heartbeats don't bring her back") },
                { assertTrue(reader.shows(ada), "and she does") },
            )
        }

    @Test
    fun aBadSignatureChangesNothing() =
        presenceTest {
            var checks = 0
            val lobby = fooled(scheme = FakeKeyScheme(Random(0)) { if (it is FakeKeyOperation.Verify) checks++ })
            val reader = lobby.honest[0]
            lie(lobby, statement(ada, Long.MAX_VALUE, lease, "forged").withAnotherSignature())
            val afterForgery = reader.shown()
            lie(lobby, statement(ada, 1, lease, "ada"))
            advanceTimeBy(10.seconds)
            // A forged heartbeat, and a forged departure, for someone who is shown.
            lie(lobby, statement(ada, Long.MAX_VALUE, lease, "forged").withAnotherSignature())
            lie(lobby, statement(ada, Long.MAX_VALUE, Duration.ZERO).withAnotherSignature())
            val shown = reader.valueOf(ada)
            advanceTimeBy(5.seconds)
            runCurrent()
            assertAll(
                { assertEquals(4, checks, "rig: every one was checked") },
                { assertEquals(emptySet(), afterForgery) },
                { assertEquals("ada", shown, "the forgery moved no counter, so she is heard, and stays") },
                { assertFalse(reader.shows(ada), "and it started no timer") },
            )
        }

    /**
     * The known gap, pinned: a newcomer is played four recorded heartbeats, each just before the last
     * runs out. It shows the author for four leases and no more, and playing them again does nothing.
     */
    @Test
    fun aRecordingCostsOneLeasePerEntry() =
        presenceTest {
            val lobby = fooled()
            val newcomer = lobby.honest[0]
            val recording = (1L..4L).map { statement(ada, it, lease) }
            val hold = lease - 1.milliseconds
            val start = currentTime
            val held = recording.map { entry ->
                lie(lobby, entry)
                advanceTimeBy(hold)
                runCurrent()
                newcomer.shows(ada)
            }
            advanceTimeBy(1.milliseconds)
            runCurrent()
            val shownFor = (currentTime - start).milliseconds
            val afterwards = newcomer.shows(ada)
            val again = recording.map {
                lie(lobby, it)
                newcomer.shows(ada)
            }
            assertAll(
                { assertEquals(List(4) { true }, held, "a ghost, for as long as the recording lasts") },
                { assertFalse(afterwards) },
                { assertTrue(shownFor <= lease * 4, "within K x L: $shownFor") },
                { assertEquals(List(4) { false }, again, "each entry works once") },
            )
        }

    /**
     * Four places. Ada is shown and Bob has left when a stranger floods the board with keys. Neither
     * place is taken: Ada stays, and Bob's old heartbeat can't bring him back.
     */
    @Test
    fun aFloodOfKeysRefusesNewcomersOnly() =
        presenceTest {
            val lobby = fooled(PresenceConfig(maxAuthors = 4, forgetAfter = 2.minutes))
            val reader = lobby.honest[0]
            lie(lobby, statement(ada, 1, lease))
            lie(lobby, statement(bob, 2, Duration.ZERO))
            val invented = (1..10).map { fakeDeviceKey(1_000 + it) }
            invented.forEach { lie(lobby, statement(it, 1, lease)) }
            val shown = invented.map { reader.shows(it) }
            lie(lobby, statement(bob, 1, lease))
            val ghost = reader.shows(bob)
            var adaMissing = 0
            repeat(30) { beat ->
                advanceTimeBy(5.seconds)
                lie(lobby, statement(ada, beat + 2L, lease))
                if (!reader.shows(ada)) adaMissing++
            }
            val newcomer = fakeDeviceKey(2_000)
            lie(lobby, statement(newcomer, 1, lease))
            assertAll(
                { assertEquals(List(2) { true } + List(8) { false }, shown, "two places were free") },
                { assertFalse(ghost) },
                { assertEquals(0, adaMissing, "someone live is never pushed out") },
                { assertTrue(reader.shows(newcomer), "and there is room once the invented keys are forgotten") },
            )
        }

    @Test
    fun aValueTooLongIsRefusedBeforeItsSignatureIsChecked() =
        presenceTest {
            var checks = 0
            val scheme = FakeKeyScheme(Random(0)) { if (it is FakeKeyOperation.Verify) checks++ }
            val lobby = fooled(PresenceConfig(maxValueBytes = 100), scheme)
            val reader = lobby.honest[0]
            lie(lobby, statement(ada, 1, lease, "a".repeat(101)))
            val checksForTooLong = checks
            val tooLong = reader.shows(ada)
            lie(lobby, statement(ada, 1, lease, "a".repeat(100)))
            assertAll(
                { assertEquals(0, checksForTooLong, "one byte too many") },
                { assertFalse(tooLong) },
                { assertEquals("a".repeat(100), reader.valueOf(ada), "control: the longest allowed") },
                { assertEquals(1, checks) },
            )
        }

    @Test
    fun aHeartbeatForAnotherBoardIsRefused() =
        presenceTest {
            val lobby = fooled()
            lie(lobby, statement(ada, 2, lease, board = "chess/table"))
            val elsewhere = lobby.honest[0].shown()
            lie(lobby, statement(ada, 1, lease))
            assertAll(
                { assertEquals(emptySet(), elsewhere) },
                { assertTrue(lobby.honest[0].shows(ada), "control: and it moved no counter") },
            )
        }

    /** The board is waiting on a long row when a short one arrives. */
    @Test
    fun aShortLeaseIsNotHeldUpByALongerOne() =
        presenceTest {
            val lobby = fooled()
            lie(lobby, statement(ada, 1, 60.seconds))
            lie(lobby, statement(bob, 1, 300.milliseconds))
            val before = lobby.honest[0].shows(bob)
            advanceTimeBy(300.milliseconds)
            runCurrent()
            assertEquals(listOf(true, false), listOf(before, lobby.honest[0].shows(bob)))
        }

    @Test
    fun aHugeLeaseIsCutToTheReadersLongest() =
        presenceTest {
            val lobby = fooled()
            lie(lobby, statement(ada, 1, Int.MAX_VALUE.milliseconds))
            advanceTimeBy(59_999.milliseconds)
            runCurrent()
            val before = lobby.honest[0].shows(ada)
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(listOf(true, false), listOf(before, lobby.honest[0].shows(ada)))
        }

    /** Before it restarted, this device numbered a statement an hour ahead of where its clock is now. */
    @Test
    fun aRestartedDeviceGoesPastItsOldNumberAndIsNotOnItsOwnBoard() =
        presenceTest {
            val lobby = lobby(MeshShape.line(3), liars = 1, config = PresenceConfig())
            val (reader, restarted) = lobby.honest
            val old = START.toEpochMilliseconds() + 3_600_000
            restarted.presence.publish("new".encodeToByteArray())
            runCurrent()
            val atFirst = reader.valueOf(restarted.key)
            lobby.lie(2, statement(restarted.key, old, lease, "old"))
            runCurrent()
            val replayed = reader.valueOf(restarted.key)
            val ownBoard = restarted.shown()
            advanceTimeBy(5_001.milliseconds)
            assertAll(
                { assertEquals("new", atFirst) },
                { assertEquals("old", replayed, "rig: its old statement got round") },
                { assertEquals(emptySet(), ownBoard) },
                { assertEquals("new", reader.valueOf(restarted.key), "its next heartbeat is above it") },
            )
        }
}
