@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.HostMemberNotice
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.HostRosterEntryV2
import us.tractat.kuilt.identity.HostWelcomeV3
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.session.partition.ResumeResult
import us.tractat.kuilt.test.FlakyLifecycleSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a member of a real room does with a host's word that the host did not say, or said earlier (#4425,
 * #4426): one test for each bold row of the inventory in `docs/architecture/host-statements.md`.
 *
 * The host and every member are real rooms on a [Switchboard], and the attacker is somebody who can write the
 * host's peer id on a member's link. It holds its own key, never the host's, and every frame that crossed the
 * link. Each test carries its control: the same words, signed by the host and still true, do act.
 */
class ForgedHostStatementTest {
    private val ann = PeerId("ann")
    private val bob = PeerId("bob")
    private val carol = PeerId("carol")
    private val tab = PeerId("ann-2")
    private val mallory = fakeDeviceKey(66)

    /** Ann, Bob and Carol are devices 1, 2 and 3; a second process of Ann's shares her store. */
    private inner class World(private val test: TestScope) {
        val board = Switchboard(setOf(KEY_SEAT_HOST, ann, bob, carol, tab))
        val annStore = fakeKeyStore(1)
        lateinit var host: Room

        suspend fun open() = apply { host = test.boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host) }

        suspend fun join(id: PeerId, scope: CoroutineScope = test.backgroundScope): Room {
            val store = when (id) {
                bob -> fakeKeyStore(2)
                carol -> fakeKeyStore(3)
                else -> annStore
            }
            return test.boardRoom(board, id, store, SessionRole.Joiner, scope).also { settle() }
        }

        fun settle(after: Duration = Duration.ZERO) {
            test.testScheduler.advanceTimeBy(after)
            test.testScheduler.runCurrent()
        }

        /** Every host frame that reached [to], in order. */
        fun heard(to: PeerId): List<AdmitMessage> = board.delivered(KEY_SEAT_HOST, to)

        /** The entry the host last sent [to] about [about], and the admission it names. */
        fun entry(to: PeerId, about: PeerId): AdmitMessage.Welcome = heard(to).welcomesFor(about).last()

        fun admission(to: PeerId, about: PeerId): AdmissionId =
            assertNotNull(HostRosterEntryV2.decode(assertNotNull(entry(to, about).rosterEntry)), "rig: ${about.value}'s entry decodes").admission

        suspend fun fromHost(to: PeerId, message: AdmitMessage) {
            board.inject(KEY_SEAT_HOST, to, message)
            settle()
        }

        /** [peer]'s link to the host goes dead both ways, and the host notices. */
        fun lose(peer: PeerId) {
            board.mute(peer, KEY_SEAT_HOST)
            board.mute(KEY_SEAT_HOST, peer)
            settle(PARTITION_DETECTED)
        }

        fun find(peer: PeerId) {
            board.unmute(peer, KEY_SEAT_HOST)
            board.unmute(KEY_SEAT_HOST, peer)
            settle(PARTITION_DETECTED)
        }
    }

    private suspend fun TestScope.world() = World(this).open()

    private fun Room.ids(): Set<PeerId> = roster.value.map { it.id }.toSet()

    private fun Room.liveness(of: PeerId): Liveness? = roster.value.singleOrNull { it.id == of }?.liveness

    private suspend fun hostKey(): DeviceKey = fakeKeyStore(HOST_DEVICE).deviceKey()

    private suspend fun notice(signer: DeviceKey, about: AdmissionId, peer: PeerId, number: Int, news: News) =
        AdmitMessage.Notice(HostMemberNotice.sign(signer, KEY_SEAT_ROOM.value, about, peer.value, number, news).wire)

    // ── A member that left ───────────────────────────────────────────────────

    /** Bob saw Ann leave. Carol came after, and saw nothing leave: her `Welcome`'s list is all that tells her. */
    @Test
    fun aReplayedEntryBringsBackNobodyWhoLeft() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        val annRoom = w.join(ann)
        val bobRoom = w.join(bob)
        val old = w.entry(bob, ann)
        assertTrue(ann in bobRoom.ids(), "rig: Bob lists Ann")
        annRoom.leave()
        w.settle()
        val afterLeaving = bobRoom.ids()
        val carolRoom = w.join(carol)

        w.fromHost(bob, old)
        w.fromHost(carol, old)
        val (bobAfterReplay, carolAfterReplay) = bobRoom.ids() to carolRoom.ids()
        w.join(ann)

        assertAll(
            { assertTrue(ann !in afterLeaving, "rig: Bob heard Ann leave: $afterLeaving") },
            { assertEquals(setOf(KEY_SEAT_HOST, carol), bobAfterReplay, "Bob, who saw Ann leave") },
            { assertEquals(setOf(KEY_SEAT_HOST, bob), carolAfterReplay, "Carol, who never saw Ann") },
            { assertTrue(ann in bobRoom.ids() && ann in carolRoom.ids(), "control: a new entry, about her new admission, is taken") },
        )
    }

    // ── Who is new ───────────────────────────────────────────────────────────

    /**
     * Ann came back before Carol joined, so to Carol she is a member like any other, and to Bob she returned.
     * An entry's `answers` once said which: now nothing in it does, and one put there changes nothing.
     */
    @Test
    fun whatIsWrittenBesideAnEntrySaysNothingOfWhoIsNew() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        val process = processScope()
        w.join(ann, process)
        val bobLog = EventLog(w.join(bob), backgroundScope)
        w.settle(1.seconds)
        process.cancel()
        w.board.unplug(ann)
        w.settle(KEY_SEAT_HEARTBEAT.reconnectWindow * 2)
        assertTrue(w.host.ids() == setOf(bob), "rig: the host let Ann's seat go: ${w.host.ids()}")
        w.join(tab)

        var rewritten = 0
        w.board.rewrite = { frame ->
            val message = frame.message
            if (frame.to == carol && message is AdmitMessage.Welcome && message.assignedPeerId == tab.value) {
                rewritten++
                message.copy(answers = ByteArray(AdmitMessage.Hello.JOINER_NONCE_SIZE) { 5 })
            } else {
                message
            }
        }
        val carolLog = EventLog(w.join(carol), backgroundScope)
        fun List<MembershipEvent>.joinedTab() = filterIsInstance<MembershipEvent.Joined>().single { it.member.id == tab }

        assertAll(
            { assertEquals(1, rewritten, "rig: Carol's copy was rewritten once") },
            { assertNotNull(bobLog.since(0).joinedTab().returning, "control: Bob, who was here, sees her return") },
            { assertEquals(null, carolLog.since(0).joinedTab().returning, "Carol, who was not, does not") },
        )
    }

    /** With its `answers` stripped, the direct `Welcome` answers no `Hello`: it seats nobody, and says nothing. */
    @Test
    fun aWelcomeStrippedOfItsAnswersSeatsNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        w.board.rewrite = { (it.message as? AdmitMessage.Welcome)?.copy(answers = null) ?: it.message }
        val bobRoom = w.join(bob)
        assertAll(
            { assertTrue(bob in w.host.ids(), "rig: the host seated Bob") },
            { assertEquals(emptySet(), bobRoom.ids(), "Bob holds no host") },
        )
    }

    // ── Who is missing ───────────────────────────────────────────────────────

    /**
     * A host's list of who is here drops everyone it leaves out, so a forged one early in a reconnect would
     * empty the room. The host intro did that until protocol 20, unsigned. The forger writes the frame the
     * host is about to send, with an empty list and a name of its own, and signs it with the key it has.
     */
    @Test
    fun aForgedListInAReconnectDropsNobodyAndNamesNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        val annRoom = w.join(ann)
        val bobRoom = w.join(bob)
        val log = EventLog(bobRoom, backgroundScope)
        val names = bobRoom.roster.value.map { it.identity.displayName }
        val stalled = w.board.stallFirst(KEY_SEAT_HOST, bob, KEY_SEAT_HEARTBEAT.interval) { it is AdmitMessage.Welcome }
        val mark = log.mark()
        val again = async { (bobRoom as SeamRoom).sayHelloAgain() }
        w.settle()
        val real = w.board.sent(KEY_SEAT_HOST, bob).welcomesFor(bob).last()
        val signed = assertNotNull(real.hostWelcome?.let(HostWelcomeV3::decode), "rig: the host's Welcome is on its way")
        assertEquals(1, stalled(), "rig: and held there")

        w.fromHost(
            bob,
            real.signedBy(mallory, signed.roomId, signed.hostNonce, signed.admission, admitted = signed.admitted, live = emptyList(), hostDisplayName = "Mallory"),
        )
        val whileForged = log.since(mark).filter { it is MembershipEvent.Left }
        val idsWhileForged = bobRoom.ids()
        // Ann goes while the true one is held: it lists her, and the notice after it says so.
        annRoom.leave()
        w.settle(KEY_SEAT_HEARTBEAT.interval)
        again.await()

        assertAll(
            { assertEquals(1, signed.live.size, "rig: the true list has Ann on it") },
            { assertEquals(emptyList(), whileForged, "the forged list drops nobody") },
            { assertEquals(setOf(KEY_SEAT_HOST, ann), idsWhileForged) },
            { assertEquals(names.take(1), bobRoom.roster.value.map { it.identity.displayName }, "and the host keeps its name") },
            { assertEquals(setOf(KEY_SEAT_HOST), bobRoom.ids(), "control: the host's own word drops her") },
        )
    }

    // ── What a notice says ───────────────────────────────────────────────────

    /**
     * Each departure a host can announce, and a pause: it changes nothing over the forger's own key, nor over the
     * host's with a signature the host did not make. Signed by the host it does.
     */
    @Test
    fun aNoticeNobodyButTheHostSignedIsNotTaken() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val pause = News.Paused(untilEpochMillis = 99_000)
        val taken = listOf(News.Left, News.Expired, News.Superseded(tab.value), pause).map { news ->
            val w = world()
            w.join(ann)
            val bobRoom = w.join(bob)
            val about = w.admission(bob, ann)
            suspend fun shownAfter(signer: DeviceKey): Boolean {
                w.fromHost(bob, notice(signer, about, ann, 1, news))
                return if (news == pause) bobRoom.liveness(ann) is Liveness.Partitioned else ann !in bobRoom.ids()
            }
            news to listOf(mallory, Impostor(hostKey().id, mallory), hostKey()).map { shownAfter(it) }
        }
        assertAll(
            *taken.map { (news, acted) ->
                { assertEquals(listOf(false, false, true), acted, "$news: over the forger's key, in the host's name, and as the host signs it") }
            }.toTypedArray(),
        )
    }

    /** A forged "she is back" would hide a real absence. */
    @Test
    fun aForgedUnpauseHidesNoAbsence() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        w.join(ann)
        val bobRoom = w.join(bob)
        w.lose(ann)
        val away = bobRoom.liveness(ann)
        val about = w.admission(bob, ann)
        w.fromHost(bob, notice(mallory, about, ann, 2, News.Unpaused))
        val afterForged = bobRoom.liveness(ann)
        w.fromHost(bob, notice(hostKey(), about, ann, 2, News.Unpaused))
        assertAll(
            { assertIs<Liveness.Partitioned>(away, "rig: the host told Bob she is away") },
            { assertEquals(away, afterForged, "the forged one changes nothing") },
            { assertEquals(Liveness.Connected, bobRoom.liveness(ann), "control: the host's own does") },
        )
    }

    /** Ann goes quiet, comes back, and goes quiet again. Each notice the host sent about it is shown to Bob again. */
    @Test
    fun aReplayedPauseOrUnpauseChangesNothing() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        w.join(ann)
        val bobRoom = w.join(bob)
        w.lose(ann)
        val paused = w.heard(bob).last { it.saysAway(ann) }
        w.find(ann)
        val unpaused = w.heard(bob).last { it.saysBack(ann) }
        val back = bobRoom.liveness(ann)
        w.fromHost(bob, paused)
        val afterOldPause = bobRoom.liveness(ann)
        w.lose(ann)
        val awayAgain = bobRoom.liveness(ann)
        w.fromHost(bob, unpaused)
        val afterOldUnpause = bobRoom.liveness(ann)
        assertAll(
            { assertEquals(Liveness.Connected, back, "rig: Bob saw her come back") },
            { assertEquals(Liveness.Connected, afterOldPause, "the old pause does not show her away") },
            { assertIs<Liveness.Partitioned>(awayAgain, "rig: Bob saw her go again") },
            { assertEquals(awayAgain, afterOldUnpause, "the old unpause does not show her back") },
        )
    }

    /** The host's notice that Ann left was true of the seat she had then, and says nothing of the one she has now. */
    @Test
    fun aReplayedDepartureDoesNotDropAMemberWhoCameBack() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        val annRoom = w.join(ann)
        val bobRoom = w.join(bob)
        val first = w.admission(bob, ann)
        annRoom.leave()
        w.settle()
        val left = w.heard(bob).single { it.saysGone(ann) }
        w.join(ann)
        val second = w.admission(bob, ann)
        w.fromHost(bob, left)
        assertAll(
            { assertTrue(second.number > first.number && second.run == first.run, "rig: she has a new admission: $first, $second") },
            { assertTrue(ann in bobRoom.ids(), "Bob keeps her") },
        )
    }

    /**
     * A superseded notice about the member itself ends its room for good. Bob takes it only from his host, and
     * only about his own seat: one about Ann's, truly signed, is Ann's news.
     */
    @Test
    fun onlyTheHostsNoticeAboutThisVerySeatEndsTheRoom() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        w.join(ann)
        val bobRoom = w.join(bob)
        val log = EventLog(bobRoom, backgroundScope)
        val own = assertNotNull(w.heard(bob).welcomesFor(bob).last().seat, "rig: Bob's Welcome names his seat")
        val annsSeat = w.admission(bob, ann)
        val gone = News.Superseded("bob-2")
        w.fromHost(bob, notice(mallory, own, bob, 1, gone))
        w.fromHost(bob, notice(hostKey(), annsSeat, bob, 1, gone))
        w.fromHost(bob, notice(hostKey(), own, bob, 1, News.Left))
        val survived = bobRoom.ids()
        val before = log.since(0).filter { it is MembershipEvent.Left }
        w.fromHost(bob, notice(hostKey(), own, bob, 1, gone))
        assertAll(
            { assertTrue(KEY_SEAT_HOST in survived, "his room goes on: $survived") },
            { assertEquals(emptyList(), before) },
            {
                assertEquals(
                    listOf<MembershipEvent>(MembershipEvent.Left(bob, LeaveReason.Superseded(PeerId("bob-2")))),
                    log.since(0).filter { it is MembershipEvent.Left && it.peerId == bob },
                    "control: the host's own, about his own seat, ends it",
                )
            },
        )
    }

    // ── A superseded refusal ─────────────────────────────────────────────────

    /**
     * Bob says `Hello` again, and somebody on the path refuses it as superseded, naming the nonce that `Hello`
     * showed everyone. That ends the attempt, as any refusal can, since none but this kind is signed. It does
     * not end the room, and the next attempt finds his seat where it was. Nor does a notice the host did
     * sign, about Ann's seat.
     */
    @Test
    fun onlyTheHostsRefusalAboutThisVerySeatEndsTheRoom() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        w.join(ann)
        val bobRoom = w.join(bob) as SeamRoom
        val log = EventLog(bobRoom, backgroundScope)
        val own = assertNotNull(w.heard(bob).welcomesFor(bob).last().seat)
        /** Refuses Bob's next `Hello` before the host's `Welcome` arrives, with a notice [signer] signed [about] a seat. */
        suspend fun refused(signer: DeviceKey, about: AdmissionId) {
            val stalled = w.board.stallFirst(KEY_SEAT_HOST, bob, KEY_SEAT_HEARTBEAT.interval) { it is AdmitMessage.Welcome }
            val again = async { bobRoom.sayHelloAgain() }
            w.settle()
            assertEquals(1, stalled(), "rig: the host's Welcome is held")
            val nonce = assertNotNull(w.board.sent(bob, KEY_SEAT_HOST).filterIsInstance<AdmitMessage.Hello>().last().joinerNonce)
            w.fromHost(bob, AdmitMessage.Reject.superseded(HostMemberNotice.sign(signer, KEY_SEAT_ROOM.value, about, bob.value, 1, News.Superseded("bob-2")).wire, nonce))
            w.settle(KEY_SEAT_HEARTBEAT.interval)
            again.await()
        }
        refused(mallory, own)
        refused(hostKey(), w.admission(bob, ann))
        val unanswered = async { bobRoom.sayHelloAgain() }
        w.settle()
        val outcome = unanswered.await()
        val survived = bobRoom.ids()
        val ended = log.since(0).filter { it is MembershipEvent.Left || it is MembershipEvent.HostLost }
        refused(hostKey(), own)
        assertAll(
            { assertEquals(emptyList(), ended, "his room goes on") },
            { assertEquals(setOf(KEY_SEAT_HOST, ann), survived) },
            { assertEquals<Any>(ResumeResult.Success, outcome, "and his next Hello finds his seat") },
            {
                assertTrue(
                    log.since(0).any { it == MembershipEvent.Left(bob, LeaveReason.Superseded(PeerId("bob-2"))) },
                    "control: the host's own, about his own seat, ends it: ${log.since(0).map { it.describe() }}",
                )
            },
        )
    }

    /**
     * The process that was replaced stops, and leaves the seat with the one that has it.
     *
     * Ann's phone holds seat 1. Its link dies for longer than the host holds a seat, and the host seats it
     * again as another, but that `Welcome` never arrives. Then another tab of the same device takes *that*
     * seat over. So the refusal the phone finally hears is about a seat it was never told it had. It cannot
     * tell that from anybody's refusal, so it ends the attempt and not the room as superseded, and since the
     * code is terminal the reconnect is over: one `HostLost`, no more `Hello`s, and the tab keeps the seat.
     */
    @Test
    fun aReplacedProcessThatNeverHeardOfItsSeatStopsAndTakesNothingBack() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        val patient = KEY_SEAT_HEARTBEAT.copy(reconnectWindow = 60.seconds)
        val link = FlakyLifecycleSeam(w.board.plug(ann), backgroundScope)
        val phone = boardRoom(w.board, ann, w.annStore, SessionRole.Joiner, seam = link, reweave = { link }, heartbeat = patient)
        w.settle()
        val log = EventLog(phone, backgroundScope)
        val first = assertNotNull(w.heard(ann).welcomesFor(ann).last().seat)

        link.enterWeaving()
        w.settle(KEY_SEAT_HEARTBEAT.reconnectWindow * 2)
        val letGo = ann !in w.host.ids()
        // Its link is back, and the one frame that would tell it of its new seat is lost each time.
        w.board.swallow = { it.from == KEY_SEAT_HOST && it.to == ann && it.message is AdmitMessage.Welcome }
        link.recover()
        w.settle(KEY_SEAT_HEARTBEAT.interval)
        val second = w.board.sent(KEY_SEAT_HOST, ann).welcomesFor(ann).lastOrNull()?.seat
        w.lose(ann)
        w.join(tab)
        val takenOver = w.host.ids()

        w.board.swallow = { false }
        w.board.unmute(ann, KEY_SEAT_HOST)
        w.board.unmute(KEY_SEAT_HOST, ann)
        w.settle(patient.reconnectWindow)
        val refusals = w.heard(ann).filterIsInstance<AdmitMessage.Reject>()
        val hellos = w.board.sent(ann, KEY_SEAT_HOST).count { it is AdmitMessage.Hello }
        w.settle(patient.reconnectWindow * 2)

        assertAll(
            { assertTrue(letGo, "rig: the host let the first seat go") },
            { assertTrue(second != null && second != first, "rig: it gave the phone another, which it never heard of: $first, $second") },
            { assertEquals(setOf(tab), takenOver, "rig: the tab took that one over") },
            { assertEquals(listOf(RejectCode.Superseded), refusals.map { it.code }, "refused once") },
            { assertEquals(1, log.since(0).count { it is MembershipEvent.HostLost }, "and it stopped: ${log.since(0).map { it.describe() }}") },
            { assertEquals(hellos, w.board.sent(ann, KEY_SEAT_HOST).count { it is AdmitMessage.Hello }, "it says no more Hellos") },
            { assertEquals(setOf(tab), w.host.ids(), "and the tab keeps the seat") },
        )
    }

    // ── Nobody attacking ─────────────────────────────────────────────────────

    /** `noResend AtRest` in the model: with no attacker at all, a newcomer was shown a paused member as here. */
    @Test
    fun aNewcomerIsToldWhoIsAway() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val w = world()
        w.join(ann)
        w.join(bob)
        w.lose(ann)
        val held = w.host.liveness(ann)
        val carolRoom = w.join(carol)
        assertAll(
            { assertIs<Liveness.Partitioned>(held, "rig: the host holds Ann's seat") },
            { assertEquals(Liveness.Connected, carolRoom.liveness(bob), "control: Bob is here") },
            {
                assertEquals(
                    (held as? Liveness.Partitioned)?.windowExpiresAt,
                    (carolRoom.liveness(ann) as? Liveness.Partitioned)?.windowExpiresAt,
                    "Carol sees Ann as away, until the host's own deadline",
                )
            },
        )
    }
}
