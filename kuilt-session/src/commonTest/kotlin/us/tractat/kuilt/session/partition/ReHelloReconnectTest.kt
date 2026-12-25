@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session.partition

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.rosteredBy
import us.tractat.kuilt.session.signedBy
import us.tractat.kuilt.session.AdmissionFailure
import us.tractat.kuilt.session.AdmitTap
import us.tractat.kuilt.session.AdoptRole
import us.tractat.kuilt.session.EventLog
import us.tractat.kuilt.session.FailureReason
import us.tractat.kuilt.session.LeaveReason
import us.tractat.kuilt.session.Liveness
import us.tractat.kuilt.session.MembershipEvent
import us.tractat.kuilt.session.ObservedHold
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.SeamRoom
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.SessionRole
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.session.admit.ReturnKind
import us.tractat.kuilt.session.describe
import us.tractat.kuilt.session.virtualClock
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.FaultySeam
import us.tractat.kuilt.test.FlakyLifecycleSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A joiner's reconnect says Hello again (#3159, Task 1.7), and acts only on an answer that names that
 * Hello (#3215).
 *
 * The reconnect loop, its back-off and its teardown are unchanged; only what it sends is. After a
 * re-weave the joiner sends a fresh Hello **to its host** (never a broadcast, which a foreign host on
 * a flat loom would answer), answers the Challenge, and the episode ends on the host's answer to that
 * Hello — a `Welcome` or a `Reject` whose `answers` is its nonce:
 * - a `Welcome` naming the membership the joiner already held: the seat came back;
 * - a `Welcome` naming another membership: the seat was gone and this was a fresh admission, which
 *   the room keeps (Amendment C: a success, not `HostLost`). Its `returnKind` decides neither;
 * - a terminal `Reject`: the refusal is surfaced with its code; a retryable one schedules another
 *   Hello.
 *
 * An answer naming any other Hello — an impostor's refusal sent to this id, a bystander's forgery, a
 * `Welcome` left over from an earlier Hello — is ignored.
 *
 * Two harnesses. Most tests script the host by hand over a [FakeSeam] behind a [FlakyLifecycleSeam],
 * so each chooses the host's answer and counts every frame the joiner sends. Three run a real host,
 * where the claim is about the whole exchange.
 */
class ReHelloReconnectTest {
    private val hostId = PeerId("host")
    private val bob = PeerId("bob")
    private val eve = PeerId("eve")
    private val carol = PeerId("carol")
    private val roomId = RoomId("room-1")
    private val hostDevice = fakeDeviceKey(0)

    private val joinerConfig = HeartbeatConfig(
        interval = TICK,
        timeout = 1.seconds,
        reconnectWindow = 4.seconds,
    )

    // ── A host scripted by hand ──────────────────────────────────────────────

    /**
     * A joiner room over `FlakyLifecycleSeam(FakeSeam)` whose remotes are [hostId] and a bystander
     * [eve], admitted by a host this class plays: the reweave heals the same seam in place.
     */
    private inner class Scripted(private val test: TestScope, val fake: FakeSeam, val link: FlakyLifecycleSeam, val room: Room) {
        val log = EventLog(room, test.backgroundScope)

        fun broadcastHellos(): List<AdmitMessage.Hello> =
            fake.broadcasts.mapNotNull { AdmitMessage.decode(it) }.filterIsInstance<AdmitMessage.Hello>()

        fun sentTo(peer: PeerId): List<AdmitMessage> = fake.directed.filter { it.first == peer }.mapNotNull { AdmitMessage.decode(it.second) }

        fun sentToHost(): List<AdmitMessage> = sentTo(hostId)

        fun hellosToHost(): List<AdmitMessage.Hello> = sentToHost().filterIsInstance<AdmitMessage.Hello>()

        fun allHellos(): Int = broadcastHellos().size + fake.directed.mapNotNull { AdmitMessage.decode(it.second) }.count { it is AdmitMessage.Hello }

        suspend fun from(sender: PeerId, message: AdmitMessage) {
            fake.deliver(sender, AdmitMessage.encode(message))
            test.testScheduler.runCurrent()
        }

        suspend fun fromHost(message: AdmitMessage) = from(hostId, message)

        /** Challenge [hello], as the host would, and assert the joiner answered it — the rig fired. */
        suspend fun challenge(hello: AdmitMessage.Hello) {
            assertTrue(answersChallenge(hello), "rig: the joiner answered the challenge")
        }

        /** Challenge [hello] under the host's peer id as [signer] for [room], and say whether the joiner answered it. */
        suspend fun answersChallenge(hello: AdmitMessage.Hello, signer: DeviceKey = hostDevice, room: RoomId = roomId): Boolean {
            val before = sentToHost().count { it is AdmitMessage.Proof }
            val signed = Challenge.signV2(
                signer, null, room.value, null, hostId.value, bob.value,
                assertNotNull(hello.joinerNonce), HOST_NONCE,
            )
            fromHost(AdmitMessage.Challenge(signed.wire))
            return sentToHost().count { it is AdmitMessage.Proof } == before + 1
        }

        /**
         * The host's Welcome naming [peer] to this joiner, never its membership, signed as a roster
         * entry (#4123). An admission burst's names the Hello the burst [answers]; a roster fan-out
         * copy names none.
         */
        suspend fun rosterWelcome(peer: PeerId, answers: ByteArray? = null, signer: DeviceKey = hostDevice, room: RoomId = roomId) {
            fromHost(
                AdmitMessage.Welcome(
                    assignedPeerId = peer.value,
                    displayName = peer.value,
                    sessionId = "session-${peer.value}",
                    key = fakeDidKey(KEY_INDEX.getValue(peer)),
                    answers = answers,
                ).rosteredBy(signer, room.value),
            )
        }

        /**
         * The self Welcome, a Welcome for each of [others], and the host intro: the shape of an
         * admission burst answering [hello], naming [membership] and marked [returnKind].
         */
        suspend fun welcome(hello: AdmitMessage.Hello, membership: String, returnKind: ReturnKind? = null, others: List<PeerId> = emptyList()) {
            selfWelcome(hello, membership, returnKind)
            others.forEach { rosterWelcome(it, answers = hello.joinerNonce) }
            hostIntro(answers = hello.joinerNonce)
        }

        /** The host intro, which closes the admission burst answering the Hello whose nonce is [answers]. */
        suspend fun hostIntro(answers: ByteArray?) {
            fromHost(
                AdmitMessage.Welcome(
                    assignedPeerId = hostId.value,
                    displayName = "Host",
                    sessionId = hostId.value,
                    key = hostDevice.id,
                    answers = answers,
                ),
            )
        }

        /** The self Welcome alone, the head of an admission burst answering [hello]. */
        suspend fun selfWelcome(
            hello: AdmitMessage.Hello,
            membership: String,
            returnKind: ReturnKind? = null,
            signer: DeviceKey = hostDevice,
            room: RoomId = roomId,
        ) {
            fromHost(
                AdmitMessage.Welcome(
                    assignedPeerId = bob.value,
                    displayName = "Bob",
                    sessionId = "session-bob",
                    key = fakeDidKey(1),
                    roomId = room.value,
                    returnKind = returnKind,
                    answers = hello.joinerNonce,
                    membership = membership,
                ).signedBy(signer, room.value, HOST_NONCE),
            )
        }

        /** Advance [duration] in [TICK] steps, with the host pinging while the link is up. */
        suspend fun advance(duration: Duration) {
            var left = duration
            while (left > Duration.ZERO) {
                if (fake.state.value !is SeamState.Torn) fake.deliver(hostId, HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray())
                test.testScheduler.advanceTimeBy(TICK)
                test.testScheduler.runCurrent()
                left -= TICK
            }
        }

        /**
         * The link drops and re-forms. Asserts the joiner noticed — its reconnect episode started —
         * and returns the Hello it sent once the link was back, or null if it sent none.
         */
        suspend fun dropAndHeal(): AdmitMessage.Hello? {
            val mark = log.mark()
            val flights = (room as SeamRoom).resumeFlightsStarted()
            val before = hellosToHost().size
            link.enterWeaving()
            advance(TICK * 3)
            assertTrue(
                log.since(mark).any { it is MembershipEvent.Partitioned && it.peerId == hostId },
                "rig: the joiner saw its host link drop: ${log.since(mark).joinToString { it.describe() }}",
            )
            link.recover()
            test.testScheduler.runCurrent()
            assertTrue(room.resumeFlightsStarted() > flights, "rig: a reconnect flight started")
            return hellosToHost().drop(before).lastOrNull()
        }

        /** Let [hello]'s attempt go unanswered until the reconnect says Hello again, and return that Hello. */
        suspend fun awaitNextHello(hello: AdmitMessage.Hello): AdmitMessage.Hello {
            val before = hellosToHost().size
            var left = joinerConfig.reconnectWindow
            while (hellosToHost().size == before && left > Duration.ZERO) {
                advance(TICK)
                left -= TICK
            }
            val next = assertNotNull(hellosToHost().drop(before).firstOrNull(), "rig: the unanswered attempt said Hello again")
            assertFalse(next.joinerNonce.contentEquals(hello.joinerNonce), "rig: the new Hello has a nonce of its own")
            return next
        }
    }

    /** A joiner room that has said its first Hello and been answered nothing yet, acting as [actAs] gives. */
    private suspend fun TestScope.unadmitted(
        actAs: () -> ActAs = { ActAs.Device },
        store: DeviceKeyStore = fakeKeyStore(1),
    ): Scripted {
        val fake = FakeSeam(selfId = bob, initialPeers = setOf(bob, hostId, eve))
        val link = FlakyLifecycleSeam(fake, backgroundScope)
        val joiner = SeamRoomFactory(
            loom = InMemoryLoom(),
            scope = backgroundScope,
            clock = virtualClock(),
            deviceKeyStore = store,
            actAs = actAs,
            deviceId = { "device-1" },
            heartbeatConfig = joinerConfig,
            admitTimeout = 1.seconds,
        ).adopt(link, AdoptRole.Joiner, memberName = "Bob", reweave = { link })
        val s = Scripted(this, fake, link, joiner)
        testScheduler.runCurrent()
        assertEquals(1, s.broadcastHellos().size, "rig: the joiner said its first Hello")
        return s
    }

    /** A joiner room the scripted host has admitted under [FIRST_MEMBERSHIP], alongside [others]. */
    private suspend fun TestScope.scripted(
        others: List<PeerId> = emptyList(),
        actAs: () -> ActAs = { ActAs.Device },
        store: DeviceKeyStore = fakeKeyStore(1),
    ): Scripted {
        val s = unadmitted(actAs, store)
        val first = s.broadcastHellos().single()
        s.challenge(first)
        s.welcome(first, FIRST_MEMBERSHIP, others = others)
        assertTrue(s.room.roster.value.any { it.id == hostId }, "rig: the joiner was admitted")
        assertTrue(others.all { o -> s.room.roster.value.any { it.id == o } }, "rig: the joiner holds every member its burst named")
        s.advance(TICK * 3)
        return s
    }

    private fun List<MembershipEvent>.render(): String = joinToString { it.describe() }

    /** The key a joiner's last Proof to the host is signed by, checked against [key]. */
    private suspend fun Scripted.lastProofIsSignedBy(key: DidKey): Boolean {
        val proof = assertNotNull(sentToHost().filterIsInstance<AdmitMessage.Proof>().lastOrNull(), "rig: the joiner sent a Proof")
        return assertNotNull(AdmissionProof.decode(proof.statement), "rig: the Proof decodes").isSignedBy(key, FakeKeyScheme(Random(0)))
    }

    /**
     * The app switches the factory's [ActAs] to a persona while the room runs. The room keeps the one it
     * was made with: the reconnect after a drop, answered as a restore, and the next, answered as a
     * fresh admission, both say Hello and sign their Proofs with the device's key, and neither reads
     * the provider again (spec § Rooms, *Choosing a persona*).
     */
    @Test
    fun switchingPersonaMidRoomNeverReadmitsTheSeatAsSomeoneElse() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        // The persona is this device's own: minted on the store the room proves its key from.
        val store = fakeKeyStore(1)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val persona = personas.mint(Random(7))
        var reads = 0
        var current: ActAs = ActAs.Device
        val s = scripted(actAs = { reads++; current }, store = store)
        val deviceKey = fakeDidKey(1)
        val firstHello = s.broadcastHellos().single()
        current = ActAs.Persona(persona, personas)

        val mark = s.log.mark()
        val restoreHello = assertNotNull(s.dropAndHeal(), "rig: the first reconnect says Hello again")
        s.challenge(restoreHello)
        val restoreSigned = s.lastProofIsSignedBy(deviceKey)
        s.welcome(restoreHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(TICK)
        val readmitHello = assertNotNull(s.dropAndHeal(), "rig: the second reconnect says Hello again")
        s.challenge(readmitHello)
        val readmitSigned = s.lastProofIsSignedBy(deviceKey)
        s.welcome(readmitHello, SECOND_MEMBERSHIP)
        s.advance(TICK)
        val since = s.log.since(mark)
        val personaSigned = s.lastProofIsSignedBy(persona.key.id)

        assertAll(
            { assertEquals(deviceKey, firstHello.key, "rig: the room was admitted as the device") },
            { assertFalse(personaSigned, "rig: a Proof by the device's key is not the persona's") },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, "rig: the first came back as a restore: ${since.render()}") },
            { assertEquals(1, since.count { it is MembershipEvent.Readmitted }, "rig: the second as a readmission: ${since.render()}") },
            { assertEquals(deviceKey, restoreHello.key, "the restore says Hello as the device") },
            { assertTrue(restoreSigned, "and proves the device's key") },
            { assertEquals(deviceKey, readmitHello.key, "the readmission says Hello as the device") },
            { assertTrue(readmitSigned, "and proves the device's key") },
            { assertEquals(1, reads, "the room read the provider once, when it was made") },
        )
        s.room.leave()
    }

    @Test
    fun reconnectLoopSendsHelloNotResume() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(joinerConfig.reconnectWindow)

        val since = s.log.since(mark)
        assertAll(
            { assertEquals(1, s.broadcastHellos().size, "the re-Hello is addressed to the host, not broadcast (Amendment A § 1.7)") },
            { assertTrue(since.none { it is MembershipEvent.HostLost }, since.render()) },
            { assertEquals(Liveness.Connected, s.room.roster.value.single { it.id == hostId }.liveness, "the episode closed") },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, "a restore closes the arc with Resumed: ${since.render()}") },
            { assertEquals(1, s.hellosToHost().size, "one re-Hello was enough") },
            { assertEquals(0, s.sentTo(eve).count { it is AdmitMessage.Hello }, "nothing went to the bystander") },
        )
        s.room.leave()
    }

    /**
     * The host had already let the seat go, so the re-Hello was admitted as a new membership: a
     * `Welcome` naming another membership id. The room keeps that admission, closes the arc, and sends
     * no second Hello (Amendment C: a fresh admission after the window closed is a success).
     */
    @Test
    fun freshAdmissionAfterSeatLossIsNotFollowedByASecondHello() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.welcome(reHello, SECOND_MEMBERSHIP)
        val hellos = s.allHellos()
        s.advance(joinerConfig.reconnectWindow * 2)

        val since = s.log.since(mark)
        assertAll(
            { assertEquals(hellos, s.allHellos(), "no Hello after a completed fresh admission") },
            { assertTrue(since.none { it is MembershipEvent.HostLost || it is MembershipEvent.AdmissionFailed }, since.render()) },
            { assertEquals(Liveness.Connected, s.room.roster.value.single { it.id == hostId }.liveness, "the room is still in session") },
            {
                assertEquals(
                    listOf<MembershipEvent>(MembershipEvent.Readmitted(bob)),
                    since.filterIsInstance<MembershipEvent.Readmitted>(),
                    "the arc closes on a readmission, once (#3615): ${since.render()}",
                )
            },
            { assertTrue(since.none { it is MembershipEvent.Recovered }, "a fresh admission is never Recovered: ${since.render()}") },
            { assertTrue(since.none { it is MembershipEvent.Resumed }, "nothing was resumed: ${since.render()}") },
        )
        s.room.leave()
    }

    // ── A fresh admission rebuilds the roster (#3615) ────────────────────────

    /**
     * Eve left while Bob's link was down, so her `Farewell` went to a seat that was no longer Bob's.
     * The host's admission burst, which its own intro closes, names every member it holds, and Eve is
     * not among them: Bob drops her rather than keep a ghost.
     */
    @Test
    fun aFreshAdmissionDropsAPeerWhoLeftDuringTheOutage() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.welcome(reHello, SECOND_MEMBERSHIP)
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertEquals(setOf(hostId), s.room.roster.value.map { it.id }.toSet(), "Eve is not a ghost: ${since.render()}") },
            {
                assertEquals(
                    listOf<MembershipEvent>(MembershipEvent.Left(eve, LeaveReason.Unobserved)),
                    since.filterIsInstance<MembershipEvent.Left>(),
                    "Bob did not see Eve go, and says only that: ${since.render()}",
                )
            },
            { assertEquals(1, since.count { it is MembershipEvent.Readmitted }, since.render()) },
        )
        s.room.leave()
    }

    /** The burst is the roster: a member it names stays with no event, and one Bob did not hold joins. */
    @Test
    fun aFreshAdmissionKeepsThePeersItsBurstNames() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.welcome(reHello, SECOND_MEMBERSHIP, others = listOf(eve, carol))
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertEquals(setOf(hostId, eve, carol), s.room.roster.value.map { it.id }.toSet(), since.render()) },
            { assertTrue(since.none { it is MembershipEvent.Left }, "nobody left: ${since.render()}") },
            { assertEquals(listOf(carol), since.filterIsInstance<MembershipEvent.Joined>().map { it.member.id }, since.render()) },
        )
        s.room.leave()
    }

    /**
     * Carol was admitted after the host built Bob's burst, so the burst does not name her, and her
     * roster `Welcome` came down Bob's fan-out lane ahead of Bob's own. She is a member, and the
     * rebuild keeps her: it counts every member the host named since the Hello it answers, not only
     * the burst's.
     */
    @Test
    fun aMemberTheHostNamedBeforeTheAnswerIsKept() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.rosterWelcome(carol)
        val heldCarol = s.room.roster.value.any { it.id == carol }
        s.welcome(reHello, SECOND_MEMBERSHIP, others = listOf(eve))
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(heldCarol, "rig: Carol's Welcome added her before Bob's answer") },
            { assertEquals(setOf(hostId, eve, carol), s.room.roster.value.map { it.id }.toSet(), since.render()) },
            { assertTrue(since.none { it is MembershipEvent.Left }, since.render()) },
        )
        s.room.leave()
    }

    /**
     * A challenge forged under the host's peer id at a re-Hello, signed by a key of the forger's own,
     * is not answered, since Bob's room pinned its host (#4427). Nor does it move the key this member
     * checks its roster entries against (#4123): Carol's entry, which the real host signed and names
     * down Bob's lane, is still taken, and the real host's exchange then admits Bob as before. On the
     * first cut of #4123 the forged challenge alone made Bob refuse every entry his host signed.
     */
    @Test
    fun aForgedChallengeAtAReHelloDoesNotMoveTheKeyRosterEntriesAreCheckedAgainst() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        val answeredForgery = s.answersChallenge(reHello, signer = fakeDeviceKey(9))
        s.rosterWelcome(carol)
        val heldCarol = s.room.roster.value.any { it.id == carol }
        s.challenge(reHello)
        s.welcome(reHello, SECOND_MEMBERSHIP, others = listOf(eve, carol))
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertFalse(answeredForgery, "Bob does not answer the forged challenge (#4427)") },
            { assertTrue(heldCarol, "the entry the real host signed is taken after the forged challenge") },
            { assertEquals(setOf(hostId, eve, carol), s.room.roster.value.map { it.id }.toSet(), since.render()) },
        )
        s.room.leave()
    }

    /**
     * An exchange forged **whole** under the host's peer id at a re-Hello: a challenge, Bob's own
     * `Welcome` and a roster entry, all signed by [signer] for [room] over the nonce Bob's Hello sent
     * in the clear (#4427). Bob's room pinned its host at its first `Welcome`, so none of it is
     * taken, and it does not end the join either: the real host answers the same Hello after it, and
     * Bob is back in his seat with the roster the host names.
     */
    private suspend fun TestScope.aWholeForgedExchangeChangesNothing(signer: DeviceKey, room: RoomId) {
        val s = scripted(others = listOf(eve))
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        val answeredForgery = s.answersChallenge(reHello, signer, room)
        s.selfWelcome(reHello, SECOND_MEMBERSHIP, signer = signer, room = room)
        s.rosterWelcome(carol, signer = signer, room = room)
        s.advance(TICK)
        val afterForgery = s.log.since(mark)
        val rosterAfterForgery = s.room.roster.value.map { it.id }.toSet()

        s.challenge(reHello)
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored, others = listOf(eve))
        s.advance(TICK)
        s.rosterWelcome(PeerId("dave"))
        val since = s.log.since(mark)
        assertAll(
            { assertFalse(answeredForgery, "the forged challenge is not answered") },
            { assertEquals(setOf(hostId, eve), rosterAfterForgery, "the forger adds nobody: ${afterForgery.render()}") },
            { assertTrue(afterForgery.none { it is MembershipEvent.Readmitted || it is MembershipEvent.Resumed }, "nor closes the reconnect: ${afterForgery.render()}") },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, "the real host then restores Bob: ${since.render()}") },
            { assertTrue(since.none { it is MembershipEvent.HostLost || it is MembershipEvent.Left }, since.render()) },
            { assertEquals(setOf(hostId, eve, PeerId("dave")), s.room.roster.value.map { it.id }.toSet(), "and its later entries are taken") },
            { assertEquals(roomId, s.room.roomId.value) },
        )
        s.room.leave()
    }

    /** A forger with a key of its own. Red before the pin: Bob ended with `Readmitted` and the forger's Carol. */
    @Test
    fun anExchangeForgedUnderAnotherKeyAtAReHelloChangesNothing() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        aWholeForgedExchangeChangesNothing(signer = fakeDeviceKey(9), room = roomId)
    }

    /** The host's own exchange for another room it runs, relayed here: the right key, the wrong room. */
    @Test
    fun anExchangeRelayedFromTheHostsOtherRoomAtAReHelloChangesNothing() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        aWholeForgedExchangeChangesNothing(signer = hostDevice, room = RoomId("room-2"))
    }

    /**
     * A forged challenge that lands **after** the real one, before the host's `Welcome`, does not take
     * its place: the `Welcome` is checked against the exchange it closes, so a replaced one would be
     * refused and the attempt lost.
     */
    @Test
    fun aForgedChallengeAfterTheRealOneDoesNotCostTheReturn() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.answersChallenge(reHello, signer = fakeDeviceKey(9))
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored)

        val since = s.log.since(mark)
        assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, since.render())
        s.room.leave()
    }

    /** A pass for Bob's device in this room, issued by [issuer] and good for an hour from now. */
    private suspend fun TestScope.passFrom(issuer: DeviceKey): Grant = Grant.issue(
        issuer, fakeDidKey(1), GrantScope.Room(roomId.value),
        testScheduler.currentTime + 1, testScheduler.currentTime + 1.hours.inWholeMilliseconds,
    )

    /**
     * A pass renewal is checked against the key proved by the exchange whose direct `Welcome` admitted
     * this member, not the challenge it answered last (#4433). At a re-Hello a forger under the host's
     * peer id answers the clear nonce with a challenge of its own. Before #4427 Bob answered it, and it
     * was the latest until the real host's `Welcome` came. A renewal the forger signs must not be
     * kept, and the real host's must be. Red before the fix on both counts: the forger's pass was
     * kept under its key, and the host's dropped as issued by another.
     */
    @Test
    fun aForgedChallengeAtAReHelloDoesNotMoveTheKeyPassRenewalsAreCheckedAgainst() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val store = fakeKeyStore(1)
        val s = scripted(store = store)
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        val forger = fakeDeviceKey(9)
        val answeredForgery = s.answersChallenge(reHello, signer = forger)
        val forgedPass = passFrom(forger)
        s.fromHost(AdmitMessage.GrantRenewal(forgedPass.wire))
        val genuinePass = passFrom(hostDevice)
        s.fromHost(AdmitMessage.GrantRenewal(genuinePass.wire))

        val held = store.grants()
        assertAll(
            { assertFalse(answeredForgery, "Bob does not answer the forged challenge (#4427)") },
            { assertTrue(forgedPass !in held, "the forger's renewal is not kept: $held") },
            { assertTrue(genuinePass in held, "the real host's renewal is kept: $held") },
        )
        s.room.leave()
    }

    /**
     * Control for the test above: at the same point of a re-Hello, with no forgery and the real host's
     * challenge answered ahead of its `Welcome`, a renewal the real host signs is kept.
     */
    @Test
    fun aGenuineRenewalAtAReHelloIsKept() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val store = fakeKeyStore(1)
        val s = scripted(store = store)
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        val genuinePass = passFrom(hostDevice)
        s.fromHost(AdmitMessage.GrantRenewal(genuinePass.wire))
        assertTrue(genuinePass in store.grants(), "the real host's renewal is kept: ${store.grants()}")
        s.room.leave()
    }

    /**
     * A restore's burst names every member too, and a `Farewell` sent while the seat was held
     * partitioned went down a torn link just the same, so the restore rebuilds the roster as well.
     */
    @Test
    fun aRestoreAlsoDropsAPeerWhoLeftDuringTheOutage() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, "rig: the seat came back: ${since.render()}") },
            { assertTrue(since.none { it is MembershipEvent.Readmitted }, "a restore is not a readmission: ${since.render()}") },
            { assertEquals(setOf(hostId), s.room.roster.value.map { it.id }.toSet(), since.render()) },
            { assertEquals(listOf<MembershipEvent>(MembershipEvent.Left(eve, LeaveReason.Unobserved)), since.filterIsInstance<MembershipEvent.Left>(), since.render()) },
        )
        s.room.leave()
    }

    /**
     * The burst never finished: the host's intro, which closes it, did not arrive. Bob cannot tell a
     * member the burst left out from one whose Welcome is still on its way, so he drops nobody.
     */
    @Test
    fun aBurstCutShortDropsNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.selfWelcome(reHello, SECOND_MEMBERSHIP)
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertEquals(1, since.count { it is MembershipEvent.Readmitted }, "rig: the episode closed: ${since.render()}") },
            { assertTrue(s.room.roster.value.any { it.id == eve }, since.render()) },
            { assertTrue(since.none { it is MembershipEvent.Left }, since.render()) },
        )
        s.room.leave()
    }

    /**
     * A burst cut short, then another outage: Bob says Hello again, and the first burst's intro
     * arrives late, before the host answers the new Hello. It closes nothing — a new Hello ends the
     * old burst's rebuild — so it drops nobody on the strength of a count the new Hello has reset.
     */
    @Test
    fun aLateIntroFromAnEarlierBurstDropsNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val firstReHello = assertNotNull(s.dropAndHeal(), "the first reconnect says Hello again")
        s.challenge(firstReHello)
        s.selfWelcome(firstReHello, SECOND_MEMBERSHIP)
        s.advance(TICK)
        val mark = s.log.mark()
        assertNotNull(s.dropAndHeal(), "the second reconnect says Hello again")
        s.hostIntro(answers = firstReHello.joinerNonce)
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(s.room.roster.value.any { it.id == eve }, since.render()) },
            { assertTrue(since.none { it is MembershipEvent.Left }, since.render()) },
        )
        s.room.leave()
    }

    /**
     * Two bursts to Bob interleave on the host. His first re-Hello went unanswered long enough that
     * he said Hello again, and the host answered both: each burst is sent outside the host's lock,
     * so their frames can mix on the link. Carol was admitted after the host built the first burst,
     * and her roster `Welcome` reached Bob before his second Hello. Then the first burst's frames
     * arrive, stale, with the second's answer among them, and the first burst's intro lands after
     * it. That intro closes the first burst, not the one that answered: it must drop nobody. Before
     * the intro named its Hello it rebuilt on a count missing Carol, a live member (#3641 review).
     */
    @Test
    fun aLateIntroAfterTheNewAnswerDropsNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val firstReHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(firstReHello)
        s.rosterWelcome(carol)
        val heldCarol = s.room.roster.value.any { it.id == carol }
        val secondReHello = s.awaitNextHello(firstReHello)
        s.challenge(secondReHello)
        val mark = s.log.mark()
        s.selfWelcome(firstReHello, SECOND_MEMBERSHIP)
        s.rosterWelcome(eve, answers = firstReHello.joinerNonce)
        s.selfWelcome(secondReHello, SECOND_MEMBERSHIP)
        val readmitted = s.log.since(mark).count { it is MembershipEvent.Readmitted }
        s.hostIntro(answers = firstReHello.joinerNonce)
        val afterLateIntro = s.room.roster.value.map { it.id }.toSet()
        s.rosterWelcome(eve, answers = secondReHello.joinerNonce)
        s.rosterWelcome(carol, answers = secondReHello.joinerNonce)
        s.hostIntro(answers = secondReHello.joinerNonce)
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(heldCarol, "rig: Bob held Carol before his second Hello") },
            { assertEquals(1, readmitted, "rig: the second Hello's answer closed the episode: ${since.render()}") },
            { assertEquals(setOf(hostId, eve, carol), afterLateIntro, "the first burst's intro dropped nobody: ${since.render()}") },
            { assertTrue(since.none { it is MembershipEvent.Left }, "nobody left: ${since.render()}") },
            { assertEquals(setOf(hostId, eve, carol), s.room.roster.value.map { it.id }.toSet(), since.render()) },
        )
        s.room.leave()
    }

    /**
     * Eve left while Bob was saying Hello for the second time, and her `Farewell` reached him. Then
     * the first burst, built before she left, arrives late and names her; the second, which does
     * not, follows. The first burst's `Welcome` for Eve names a Hello Bob has replaced, so it adds
     * nobody and counts for nothing: Eve stays gone (#3641 review). Before member `Welcome`s named
     * their Hello it re-added her, and on a star nothing would ever take her out again.
     */
    @Test
    fun aStaleBurstsMemberWelcomeAddsNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val firstReHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(firstReHello)
        val secondReHello = s.awaitNextHello(firstReHello)
        s.challenge(secondReHello)
        val mark = s.log.mark()
        s.fromHost(AdmitMessage.Farewell(eve.value))
        val heldEveAfterFarewell = s.room.roster.value.any { it.id == eve }
        s.selfWelcome(firstReHello, SECOND_MEMBERSHIP)
        s.rosterWelcome(eve, answers = firstReHello.joinerNonce)
        s.hostIntro(answers = firstReHello.joinerNonce)
        s.selfWelcome(secondReHello, SECOND_MEMBERSHIP)
        s.hostIntro(answers = secondReHello.joinerNonce)
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertFalse(heldEveAfterFarewell, "rig: Eve's Farewell removed her: ${since.render()}") },
            { assertEquals(1, since.count { it is MembershipEvent.Readmitted }, "rig: the second Hello's answer closed the episode: ${since.render()}") },
            { assertTrue(since.none { it is MembershipEvent.Joined && it.member.id == eve }, "the stale Welcome did not re-add Eve: ${since.render()}") },
            { assertEquals(setOf(hostId), s.room.roster.value.map { it.id }.toSet(), "no ghost: ${since.render()}") },
        )
        s.room.leave()
    }

    /**
     * The same stale `Welcome` for Eve, arriving after the second burst's intro has rebuilt the
     * roster and dropped her. It must not undo the rebuild. A roster fan-out copy names no Hello, so
     * Carol, admitted after the second burst was built, still joins through one.
     */
    @Test
    fun aStaleMemberWelcomeAfterTheRebuildAddsNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val firstReHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(firstReHello)
        val secondReHello = s.awaitNextHello(firstReHello)
        s.challenge(secondReHello)
        val mark = s.log.mark()
        s.welcome(secondReHello, SECOND_MEMBERSHIP)
        val droppedEve = s.log.since(mark).filterIsInstance<MembershipEvent.Left>()
        s.selfWelcome(firstReHello, SECOND_MEMBERSHIP)
        s.rosterWelcome(eve, answers = firstReHello.joinerNonce)
        s.hostIntro(answers = firstReHello.joinerNonce)
        s.rosterWelcome(carol)
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertEquals(listOf<MembershipEvent>(MembershipEvent.Left(eve, LeaveReason.Unobserved)), droppedEve, "rig: the rebuild dropped Eve: ${since.render()}") },
            { assertTrue(since.none { it is MembershipEvent.Joined && it.member.id == eve }, "the stale Welcome did not re-add Eve: ${since.render()}") },
            { assertEquals(listOf(carol), since.filterIsInstance<MembershipEvent.Joined>().map { it.member.id }, "a fan-out copy still admits Carol: ${since.render()}") },
            { assertEquals(setOf(hostId, carol), s.room.roster.value.map { it.id }.toSet(), since.render()) },
        )
        s.room.leave()
    }

    /**
     * The host intro names the Hello its burst answers, so that a late one from an earlier burst
     * rebuilds nothing. It is still not the answer to that Hello: only the `Welcome` naming Bob is
     * (#3215). An intro arriving first closes nothing and drops nobody.
     */
    @Test
    fun anIntroNamingTheHelloIsNotItsAnswer() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.hostIntro(answers = reHello.joinerNonce)
        val pendingAfterIntro = (s.room as SeamRoom).hasPendingResume()
        val afterIntro = s.log.since(mark)
        s.welcome(reHello, SECOND_MEMBERSHIP, others = listOf(eve))
        s.advance(TICK)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(pendingAfterIntro, "the intro settled no flight") },
            { assertTrue(afterIntro.none { it is MembershipEvent.Readmitted || it is MembershipEvent.Resumed }, "the intro closed nothing: ${afterIntro.render()}") },
            { assertTrue(afterIntro.none { it is MembershipEvent.Left }, "the intro dropped nobody: ${afterIntro.render()}") },
            { assertEquals(1, since.count { it is MembershipEvent.Readmitted }, "the answer then closed the episode: ${since.render()}") },
            { assertEquals(setOf(hostId, eve), s.room.roster.value.map { it.id }.toSet(), since.render()) },
        )
        s.room.leave()
    }

    /**
     * The count of members the host named since the latest Hello holds only members (#3641 review).
     * Members come and go between reconnects with no new Hello to clear it, so each one that leaves
     * leaves the count as well, as every other per-member record does.
     */
    @Test
    fun aMemberWhoLeavesIsNoLongerCounted() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted(others = listOf(eve))
        val room = s.room as SeamRoom
        s.rosterWelcome(carol)
        val namedWithCarol = room.namedSinceHelloForTest()
        s.fromHost(AdmitMessage.Farewell(carol.value))
        s.fromHost(AdmitMessage.Farewell(eve.value))
        s.advance(TICK)

        assertAll(
            { assertTrue(carol in namedWithCarol, "rig: Carol was counted: $namedWithCarol") },
            { assertEquals(setOf(hostId), s.room.roster.value.map { it.id }.toSet(), "rig: Carol and Eve left") },
            { assertEquals(setOf(hostId), room.namedSinceHelloForTest(), "the count holds only members") },
        )
        s.room.leave()
    }

    /** A terminal refusal from the host whose challenge this joiner answered ends the episode with its code. */
    @Test
    fun refusalIsSurfacedWithItsCode() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.fromHost(AdmitMessage.Reject("key-conflict", RejectCode.KeyConflict, reHello.joinerNonce))
        val hellos = s.allHellos()
        s.advance(joinerConfig.reconnectWindow)

        val lost = s.log.since(mark).filterIsInstance<MembershipEvent.HostLost>()
        assertAll(
            { assertEquals(1, lost.size, s.log.since(mark).render()) },
            { assertEquals(RejectCode.KeyConflict, assertIs<FailureReason.Refused>(lost.singleOrNull()?.reason).code) },
            { assertEquals(hellos, s.allHellos(), "a terminal code is not retried") },
        )
    }

    /**
     * A refusal at the host's Hello gate names the Hello too (#3215; #3616 item 3), so a reconnect the
     * gate refuses ends `Refused` with the gate's code at once, rather than waiting out its window.
     */
    @Test
    fun aHelloGateRefusalEndsTheReconnectWithItsCode() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.fromHost(AdmitMessage.Reject("room-mismatch: elsewhere", RejectCode.RoomMismatch, reHello.joinerNonce))
        val hellos = s.allHellos()
        s.advance(joinerConfig.interval * 3)

        val lost = s.log.since(mark).filterIsInstance<MembershipEvent.HostLost>()
        assertAll(
            { assertEquals(1, lost.size, "ended within three intervals, not at the window: ${s.log.since(mark).render()}") },
            { assertEquals(RejectCode.RoomMismatch, assertIs<FailureReason.Refused>(lost.singleOrNull()?.reason).code) },
            { assertEquals(hellos, s.allHellos(), "a terminal code is not retried") },
        )
    }

    /**
     * A bystander's forged `Reject(BadProof)` lands mid-exchange. It cannot name the reconnect's Hello,
     * which went to the host alone, so it is ignored; the host's Welcome then restores the seat (#3215).
     */
    @Test
    fun aTerminalRejectFromABystanderIsIgnored() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.from(eve, AdmitMessage.Reject("bad-proof: forged", RejectCode.BadProof, OTHER_NONCE))
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(joinerConfig.reconnectWindow)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(since.none { it is MembershipEvent.HostLost }, since.render()) },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, since.render()) },
            { assertEquals(Liveness.Connected, s.room.roster.value.single { it.id == hostId }.liveness) },
            { assertEquals(1, s.hellosToHost().size, "the forged refusal did not even cost a retry") },
        )
        s.room.leave()
    }

    /**
     * The impostor's shape, which the verified-challenger rule could not defend (#3616 item 1): a
     * terminal `Reject` **from the host**, sent to this id about an impostor's exchange, arriving after
     * this joiner answered the host's challenge. It names the impostor's Hello, not this joiner's, so
     * it is ignored (#3215), and the host's Welcome then restores the seat.
     */
    @Test
    fun aTerminalRejectNamingAnotherHelloIsIgnored() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.fromHost(AdmitMessage.Reject("key-conflict: bob is held by another device", RejectCode.KeyConflict, OTHER_NONCE))
        val pendingAfterReject = (s.room as SeamRoom).hasPendingResume()
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(joinerConfig.reconnectWindow)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(pendingAfterReject, "the refusal of another Hello left this one's flight waiting") },
            { assertTrue(since.none { it is MembershipEvent.HostLost }, since.render()) },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, since.render()) },
            { assertEquals(1, s.hellosToHost().size) },
        )
        s.room.leave()
    }

    /**
     * A `Welcome` from the host naming an earlier Hello — here the admission's, the membership the
     * joiner holds and all — arrives while the reconnect's own Hello waits for its answer. It answers
     * nothing this joiner is waiting on, so it closes nothing; the Welcome naming the reconnect's Hello
     * then does (#3215).
     */
    @Test
    fun aWelcomeNamingAnEarlierHelloClosesNothing() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val admissionHello = s.broadcastHellos().single()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.welcome(admissionHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        val pendingAfterStale = (s.room as SeamRoom).hasPendingResume()
        val resumedByStale = s.log.since(mark).count { it is MembershipEvent.Resumed }
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(joinerConfig.reconnectWindow)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(pendingAfterStale, "the stale Welcome settled nothing") },
            { assertEquals(0, resumedByStale, "the stale Welcome closed nothing: ${since.render()}") },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, since.render()) },
            { assertTrue(since.none { it is MembershipEvent.HostLost }, since.render()) },
        )
        s.room.leave()
    }

    /**
     * The joiner reads a restore from the membership, not from `returnKind` (#3215): a Welcome marked
     * `Restored` that names another membership is a fresh admission, and one that names the joiner's
     * own membership is its seat coming back even unmarked.
     */
    @Test
    fun aRestoreIsReadFromTheMembershipNotTheMark() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val firstMark = s.log.mark()
        val firstReHello = assertNotNull(s.dropAndHeal(), "the first reconnect says Hello again")
        s.challenge(firstReHello)
        s.welcome(firstReHello, SECOND_MEMBERSHIP, ReturnKind.Restored)
        s.advance(TICK * 3)
        val first = s.log.since(firstMark)

        val secondMark = s.log.mark()
        val secondReHello = assertNotNull(s.dropAndHeal(), "the second reconnect says Hello again")
        s.challenge(secondReHello)
        s.welcome(secondReHello, SECOND_MEMBERSHIP, returnKind = null)
        s.advance(TICK * 3)
        val second = s.log.since(secondMark)

        assertAll(
            { assertTrue(first.none { it is MembershipEvent.Resumed }, "marked Restored, another membership: fresh: ${first.render()}") },
            { assertEquals(listOf<MembershipEvent>(MembershipEvent.Readmitted(bob)), first.filterIsInstance<MembershipEvent.Readmitted>(), "the first arc closed: ${first.render()}") },
            { assertTrue(first.none { it is MembershipEvent.Recovered }, "a fresh admission is never Recovered: ${first.render()}") },
            { assertEquals(1, second.count { it is MembershipEvent.Resumed && it.peerId == bob }, "unmarked, the membership it now holds: restored: ${second.render()}") },
            { assertTrue(second.none { it is MembershipEvent.Readmitted }, "a restore is not a readmission: ${second.render()}") },
            { assertTrue((first + second).none { it is MembershipEvent.HostLost }) },
        )
        s.room.leave()
    }

    /**
     * A retryable `Reject` that names another Hello — a bystander's, sent before the host challenged
     * anything — settles nothing and schedules no retry (#3215; under Amendment C a retryable refusal
     * from anyone cost a Hello). The host then answers the one Hello.
     */
    @Test
    fun aRetryableRejectFromABystanderIsIgnored() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.from(eve, AdmitMessage.Reject("host-failed: forged", RejectCode.HostFailed, OTHER_NONCE))
        val pendingAfterReject = (s.room as SeamRoom).hasPendingResume()
        s.challenge(reHello)
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(joinerConfig.reconnectWindow)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(pendingAfterReject, "the forged refusal settled nothing") },
            { assertTrue(since.none { it is MembershipEvent.HostLost }, since.render()) },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, since.render()) },
            { assertEquals(1, s.hellosToHost().size, "the forged refusal did not cost a retry") },
        )
        s.room.leave()
    }

    /**
     * Amendment C: the host's own `Welcome` closes the episode even between attempts. A retryable
     * `Reject` naming the Hello settled the flight, and while the loop waits out its interval the
     * host's `Welcome` for that same Hello arrives: the loop says no second Hello. (An honest host sends
     * one answer per Hello; the two here stand for an answer that settles the attempt and one that
     * closes the episode, whatever settled the attempt first.)
     */
    @Test
    fun aWelcomeBetweenAttemptsClosesTheEpisode() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.fromHost(AdmitMessage.Reject("host-failed: passing", RejectCode.HostFailed, reHello.joinerNonce))
        val pendingAfterReject = (s.room as SeamRoom).hasPendingResume()
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(joinerConfig.reconnectWindow * 2)

        val since = s.log.since(mark)
        assertAll(
            { assertFalse(pendingAfterReject, "precondition: the refusal settled the flight") },
            { assertEquals(1, s.hellosToHost().size, "the Welcome closed the episode: no second Hello") },
            { assertTrue(since.none { it is MembershipEvent.HostLost }, since.render()) },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, since.render()) },
            { assertEquals(Liveness.Connected, s.room.roster.value.single { it.id == hostId }.liveness, "the episode closed") },
        )
        s.room.leave()
    }

    /** A retryable refusal of this Hello — here `HostFailed` from the host — only schedules another Hello. */
    @Test
    fun aRetryableRejectSaysHelloAgain() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.fromHost(AdmitMessage.Reject("host-failed: could not consult its window", RejectCode.HostFailed, reHello.joinerNonce))
        s.advance(joinerConfig.interval * 2)
        val retry = assertNotNull(s.hellosToHost().drop(1).firstOrNull(), "the refusal scheduled a second Hello")
        s.challenge(retry)
        s.welcome(retry, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(joinerConfig.reconnectWindow)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(since.none { it is MembershipEvent.HostLost }, since.render()) },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, since.render()) },
            { assertEquals(2, s.hellosToHost().size, "one retry, then nothing more") },
            { assertTrue(!retry.joinerNonce.contentEquals(reHello.joinerNonce), "every Hello carries a fresh nonce") },
        )
        s.room.leave()
    }

    /**
     * Inherited obligations 4 and 5: the host says this room was superseded while its reconnect is in
     * flight. The room ends with `Left(self, Superseded)`, the reconnect loop stops, no Hello follows,
     * and no `HostLost` is announced for a room that was told why it ended.
     */
    @Test
    fun aSupersededJoinerMidReconnectSaysNoMoreHello() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        val successor = PeerId("bob-2")
        val reconnectingBefore = (s.room as SeamRoom).isReconnectRunning()
        s.fromHost(AdmitMessage.Farewell(bob.value, supersededBy = successor.value))
        val hellos = s.allHellos()
        s.advance(joinerConfig.reconnectWindow * 2)

        val since = s.log.since(mark)
        assertAll(
            { assertEquals(listOf<MembershipEvent>(MembershipEvent.Left(bob, LeaveReason.Superseded(successor))), since.filterIsInstance<MembershipEvent.Left>()) },
            { assertTrue(since.none { it is MembershipEvent.HostLost }, since.render()) },
            { assertEquals(hellos, s.allHellos(), "a superseded room never says Hello again") },
            { assertTrue(reconnectingBefore, "rig: the reconnect loop was running when the Farewell came") },
            { assertTrue(!(s.room as SeamRoom).isReconnectRunning(), "the reconnect loop stopped") },
        )
    }

    // ── A Reject that names no Hello (#3215, Amendment E's one exception) ────

    /**
     * Before its first admission a joiner acts on a `ProtocolMismatch` that names no Hello: a host
     * older than v7 cannot name one, and this is its answer to a v7 Hello. The join fails with that
     * code at once, rather than at its admit deadline.
     */
    @Test
    fun anUnnamedProtocolMismatchBeforeAdmissionFailsTheJoin() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val mark = s.log.mark()
        s.fromHost(AdmitMessage.Reject("protocol-mismatch: 7 not in 6..6", RejectCode.ProtocolMismatch, answers = null))
        val failed = s.log.since(mark).filterIsInstance<MembershipEvent.AdmissionFailed>()

        assertAll(
            { assertEquals(1, failed.size, "the join failed at once: ${s.log.since(mark).render()}") },
            { assertEquals(RejectCode.ProtocolMismatch, assertIs<AdmissionFailure.Rejected>(failed.singleOrNull()?.reason).code) },
        )
    }

    /**
     * The exception is that one code. Any other refusal naming no Hello — here `BadProof` — is ignored
     * before admission as at any other time, and the join completes when the host admits it.
     */
    @Test
    fun anUnnamedOtherRefusalBeforeAdmissionIsIgnored() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val mark = s.log.mark()
        val first = s.broadcastHellos().single()
        s.fromHost(AdmitMessage.Reject("bad-proof: forged", RejectCode.BadProof, answers = null))
        val failedByIt = s.log.since(mark).any { it is MembershipEvent.AdmissionFailed }
        s.challenge(first)
        s.welcome(first, FIRST_MEMBERSHIP)
        s.advance(TICK * 15)

        val since = s.log.since(mark)
        assertAll(
            { assertFalse(failedByIt, "the unnamed refusal failed nothing: ${since.render()}") },
            { assertTrue(since.none { it is MembershipEvent.AdmissionFailed }, "the join completed: ${since.render()}") },
            { assertTrue(s.room.roster.value.any { it.id == hostId }, "the joiner was admitted") },
        )
        s.room.leave()
    }

    /**
     * Once admitted, a `ProtocolMismatch` naming no Hello ends nothing, a reconnect included: only an
     * answer naming the reconnect's Hello can end it, and the host's Welcome then closes it.
     */
    @Test
    fun anUnnamedProtocolMismatchDuringAReconnectEndsNothing() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = scripted()
        val mark = s.log.mark()
        val reHello = assertNotNull(s.dropAndHeal(), "the reconnect says Hello again")
        s.challenge(reHello)
        s.fromHost(AdmitMessage.Reject("protocol-mismatch: 7 not in 6..6", RejectCode.ProtocolMismatch, answers = null))
        val pendingAfterReject = (s.room as SeamRoom).hasPendingResume()
        s.welcome(reHello, FIRST_MEMBERSHIP, ReturnKind.Restored)
        s.advance(joinerConfig.reconnectWindow)

        val since = s.log.since(mark)
        assertAll(
            { assertTrue(pendingAfterReject, "the unnamed refusal settled nothing") },
            { assertTrue(since.none { it is MembershipEvent.HostLost || it is MembershipEvent.AdmissionFailed }, since.render()) },
            { assertEquals(1, since.count { it is MembershipEvent.Resumed && it.peerId == bob }, since.render()) },
        )
        s.room.leave()
    }

    // ── A real host ──────────────────────────────────────────────────────────

    /** A real host and joiner, on their own devices, the joiner's link wrapped so it can drop and heal. */
    private class RealPair(
        val hostTap: AdmitTap,
        val host: Room,
        val joiner: Room,
        val path: FaultySeam,
        val link: FlakyLifecycleSeam,
        val hold: ObservedHold,
    )

    private suspend fun TestScope.realPair(hostConfig: HeartbeatConfig): RealPair {
        val base = InMemoryLoom()
        val hostTap = AdmitTap(base.weave(Rendezvous.New(Pattern("rehello"))))
        val path = FaultySeam(base.weave(Rendezvous.Existing(InMemoryTag("rehello"))), backgroundScope)
        val link = FlakyLifecycleSeam(path, backgroundScope)
        val hold = ObservedHold()
        val host = SeamRoomFactory(
            base, backgroundScope, virtualClock(), fakeKeyStore(0),
            actAs = { ActAs.Device }, deviceId = { "device-0" },
            heartbeatConfig = hostConfig, reconnectControllerFactory = hold.factory,
        ).adopt(hostTap, AdoptRole.Host(HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()), roomId = roomId), memberName = "Host")
        val joiner = SeamRoomFactory(base, backgroundScope, virtualClock(), fakeKeyStore(1), actAs = { ActAs.Device }, deviceId = { "device-1" }, heartbeatConfig = joinerConfig)
            .adopt(link, AdoptRole.Joiner, memberName = "Bob", reweave = { link })
        testScheduler.runCurrent()
        assertEquals(1, host.roster.value.size, "rig: the joiner was admitted")
        return RealPair(hostTap, host, joiner, path, link, hold)
    }

    private fun TestScope.ticks(n: Int) = repeat(n) {
        testScheduler.advanceTimeBy(TICK)
        testScheduler.runCurrent()
    }

    /**
     * The #1637 blip: the joiner's link drops and re-forms faster than the host's timeout, so the host
     * still holds the seat as connected. The re-Hello restores it with no window to consult; the old
     * `Resume` would have been refused `ResumeWindowNotYetOpen` until the dwell gave up.
     *
     * The host never saw the member go, so it announces nothing (#3215: `Resumed` is once per
     * partition), while the joiner, whose Welcome names the membership it held, closes its arc with
     * its own `Resumed`.
     */
    @Test
    fun blipTheHostNeverSawRestoresByHelloAlone() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val p = realPair(hostConfig = joinerConfig)
        val hostLog = EventLog(p.host, backgroundScope)
        val joinerLog = EventLog(p.joiner, backgroundScope)
        ticks(3)
        val mark = hostLog.mark()
        val joinerMark = joinerLog.mark()

        p.path.partition()
        ticks(4)
        p.link.enterWeaving()
        ticks(2)
        p.link.recover()
        p.path.heal()
        ticks(20)

        val edges = hostLog.edgesSince(mark)
        val joinerSince = joinerLog.since(joinerMark)
        assertAll(
            { assertEquals(2, p.hostTap.received<AdmitMessage.Hello>(), "rig: the joiner reconnected and said Hello again") },
            { assertTrue(hostLog.since(mark).none { it is MembershipEvent.Partitioned }, "rig: the host never saw the blip") },
            { assertEquals(emptyList(), edges, "a connected seat's restore is silent: ${edges.joinToString { it.describe() }}") },
            { assertTrue(p.hold.calls.isEmpty(), "a connected seat is restored without the controller") },
            { assertEquals(1, joinerSince.count { it == MembershipEvent.Resumed(p.joiner.selfId) }, joinerSince.joinToString { it.describe() }) },
            { assertTrue(joinerSince.none { it is MembershipEvent.HostLost }) },
            { assertEquals(Liveness.Connected, p.joiner.roster.value.single { it.id == p.host.selfId }.liveness) },
        )
        p.joiner.leave()
        p.host.leave()
    }

    /**
     * The outage outlasts the host's timeout, so the seat is held partitioned and restored through
     * `tryResume`, with one `Resumed`. A second Hello after it finds the seat connected: answered, and
     * announced by nobody, since the partition has already ended (#3215: once per partition).
     */
    @Test
    fun outageTheHostSawRestoresByHelloAlone() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val p = realPair(hostConfig = HeartbeatConfig(interval = TICK, timeout = 300.milliseconds, reconnectWindow = 4.seconds))
        val hostLog = EventLog(p.host, backgroundScope)
        val joinerLog = EventLog(p.joiner, backgroundScope)
        ticks(3)
        val mark = hostLog.mark()
        val joinerMark = joinerLog.mark()

        p.path.partition()
        ticks(6)
        assertTrue(
            hostLog.since(mark).any { it is MembershipEvent.Partitioned && it.peerId == p.joiner.selfId },
            "rig: the host held the seat as partitioned",
        )
        p.link.enterWeaving()
        ticks(2)
        p.link.recover()
        p.path.heal()
        ticks(20)

        val again = (p.joiner as SeamRoom).sayHelloAgain()
        ticks(2)

        val edges = hostLog.edgesSince(mark)
        assertAll(
            { assertEquals(3, p.hostTap.received<AdmitMessage.Hello>(), "rig: the reconnect said Hello, then the second Hello") },
            { assertEquals(listOf(p.joiner.selfId), p.hold.calls.map { it.peerId }, "the held seat went through tryResume") },
            { assertEquals(ResumeResult.Success, again, "the second Hello found its own seat") },
            { assertEquals(listOf<MembershipEvent>(MembershipEvent.Resumed(p.joiner.selfId)), edges, edges.joinToString { it.describe() }) },
            { assertTrue(joinerLog.since(joinerMark).none { it is MembershipEvent.HostLost }) },
        )
        p.joiner.leave()
        p.host.leave()
    }

    private companion object {
        val TICK = 100.milliseconds

        /** The nonce of every challenge the scripted host signs, and so of every Welcome it signs. */
        val HOST_NONCE = ByteArray(Challenge.NONCE_SIZE) { 3 }

        /** The membership the scripted host admits Bob under. */
        const val FIRST_MEMBERSHIP = "membership-1"

        /** Another membership: what a fresh admission is named. */
        const val SECOND_MEMBERSHIP = "membership-2"

        /** A nonce no Hello of Bob's carries: what an answer to someone else's Hello names. */
        val OTHER_NONCE = ByteArray(AdmitMessage.Hello.JOINER_NONCE_SIZE) { 7 }

        /** The fake key index each scripted bystander was admitted with. */
        val KEY_INDEX = mapOf(PeerId("eve") to 2, PeerId("carol") to 3, PeerId("dave") to 4)
    }
}
