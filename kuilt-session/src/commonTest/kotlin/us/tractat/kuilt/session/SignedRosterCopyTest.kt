@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.HostWelcome
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.ReturnKind
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A roster copy is the host's word that a member is in the room (#4123). Anyone who can put a frame
 * on a member's link under the host's peer id — a peer on a fabric that does not authenticate who
 * sent a frame, or someone on the path — must not be able to add a roster entry the host never
 * made. The host signs each one, and a member checks it before it adds the entry.
 *
 * The host is scripted by hand over a [FakeSeam], so the test chooses every frame the member hears,
 * and the sender each one is credited to.
 */
class SignedRosterCopyTest {
    private val hostId = PeerId("host")
    private val bob = PeerId("bob")
    private val mallory = PeerId("mallory")
    private val roomId = RoomId("room-1")
    private val hostDevice = fakeDeviceKey(0)
    private val joinerStore = fakeKeyStore(1)

    private inner class Scripted(private val test: TestScope, val fake: FakeSeam, val room: Room) {
        fun hello(): AdmitMessage.Hello =
            (fake.broadcasts + fake.directed.filter { it.first == hostId }.map { it.second })
                .mapNotNull { AdmitMessage.decode(it) }
                .filterIsInstance<AdmitMessage.Hello>()
                .last()

        suspend fun from(sender: PeerId, message: AdmitMessage) {
            fake.deliver(sender, AdmitMessage.encode(message))
            test.testScheduler.runCurrent()
        }

        fun names(peer: PeerId): Boolean = room.roster.value.any { it.id == peer }
    }

    /** What [admitted] leaves: the rig, the challenge the joiner answered, and the signed welcome that admitted it. */
    private class Admitted(val s: Scripted, val challenge: Challenge, val hostWelcome: ByteArray)

    /** A joiner the scripted host admitted: challenged, welcomed under a signed `Welcome`, then the intro. */
    private suspend fun TestScope.admitted(): Admitted = unadmitted().let { s -> admit(s, s.hello()) }

    /** A joiner that has said its first Hello, and heard nothing yet. */
    private suspend fun TestScope.unadmitted(clock: () -> Instant = virtualClock()): Scripted {
        val fake = FakeSeam(selfId = bob, initialPeers = setOf(bob, hostId))
        val room = SeamRoomFactory(
            loom = InMemoryLoom(),
            scope = backgroundScope,
            clock = clock,
            deviceKeyStore = joinerStore,
            actAs = { ActAs.Device },
            deviceId = { "device-1" },
            admitTimeout = 1.seconds,
        ).adopt(fake, AdoptRole.Joiner, memberName = "Bob")
        val s = Scripted(this, fake, room)
        testScheduler.runCurrent()
        return s
    }

    /** The host's challenge for [hello]. */
    private suspend fun challengeFor(hello: AdmitMessage.Hello, key: us.tractat.kuilt.identity.DeviceKey = hostDevice): Challenge =
        Challenge.signV2(
            key, null, roomId.value, null, hostId.value, bob.value,
            assertNotNull(hello.joinerNonce), ByteArray(Challenge.NONCE_SIZE) { 3 },
        )

    /**
     * The scripted host admits [s]'s joiner, answering [hello]: its challenge, then whatever [between]
     * sends, then the signed `Welcome` and the intro.
     */
    private suspend fun admit(s: Scripted, hello: AdmitMessage.Hello, between: suspend () -> Unit = {}): Admitted {
        val challenge = challengeFor(hello)
        s.from(hostId, AdmitMessage.Challenge(challenge.wire))
        between()
        val signed = HostWelcome.sign(
            hostDevice, challenge.roomId, joinerStore.deviceKey().id, null, null, challenge.joinerNonce, challenge.hostNonce,
            membership = MEMBERSHIP, returnKind = null, previousPeerId = null, grant = null,
        ).wire
        val answers = challenge.joinerNonce
        s.from(
            hostId,
            AdmitMessage.Welcome(
                assignedPeerId = bob.value, displayName = "Bob", sessionId = "session-bob", key = joinerStore.deviceKey().id,
                roomId = roomId.value, answers = answers, membership = MEMBERSHIP, hostWelcome = signed,
            ),
        )
        s.from(hostId, AdmitMessage.Welcome(hostId.value, "Host", hostId.value, hostDevice.id, answers = answers))
        assertTrue(s.names(hostId), "rig: the joiner was admitted and holds its host")
        return Admitted(s, challenge, signed)
    }

    /** The roster copy a forger writes for [peer]: the shape a host fans out, with nothing signed. */
    private fun forgedCopy(peer: PeerId): AdmitMessage.Welcome = AdmitMessage.Welcome(
        assignedPeerId = peer.value,
        displayName = "Mallory",
        sessionId = "session-${peer.value}",
        key = TEST_KEY_A,
        roomId = roomId.value,
    )

    /**
     * The ruling's proof: a roster copy forged under the host's peer id is ignored, and the member's
     * roster is unchanged. Red before #4123, when a member took any roster copy from its host's id.
     */
    @Test
    fun aForgedRosterCopyUnderTheHostsIdIsIgnored() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = admitted().s
        val before = s.room.roster.value
        s.from(hostId, forgedCopy(mallory))
        assertAll(
            { assertTrue(!s.names(mallory), "the forged entry is not on the roster: ${s.room.roster.value.map { it.id.value }}") },
            { assertEquals(before, s.room.roster.value, "and the roster is unchanged") },
        )
        s.room.leave()
    }

    /**
     * The same forgery in a burst's shape: a member `Welcome` naming the joiner's latest Hello, whose
     * nonce travels in the clear in the Hello. Signing only the fan-out copy would leave this open.
     */
    @Test
    fun aForgedBurstWelcomeUnderTheHostsIdIsIgnored() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val admitted = admitted()
        val s = admitted.s
        s.from(hostId, forgedCopy(mallory).copy(roomId = null, answers = admitted.challenge.joinerNonce))
        assertTrue(!s.names(mallory), "the forged entry is not on the roster: ${s.room.roster.value.map { it.id.value }}")
        s.room.leave()
    }

    /**
     * Before the joiner's first `Welcome` there is no host key it has taken, only the challenges it
     * answered, and anyone can sign one for the nonce its Hello sent in the clear. A forger under the
     * host's peer id sends a challenge of its own and then a roster copy its key signed; the real host
     * then challenges and admits the joiner as usual. The forger's entry must not stay on the roster:
     * it is taken on the challenge the joiner answered, and dropped when the real `Welcome` proves
     * another key. The control is a copy the real host signed that runs ahead of the joiner's own
     * `Welcome`, as a fan-out copy down the joiner's lane can: it stays. On the first cut of #4123 the
     * forger's entry stayed too, checked against the forged challenge before the real one replaced it.
     */
    @Test
    fun anEntryPlantedBeforeTheFirstWelcomeUnderAForgedChallengeIsNotTaken() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val hello = s.hello()
        val forger = fakeDeviceKey(9)
        s.from(hostId, AdmitMessage.Challenge(challengeFor(hello, forger).wire))
        s.from(hostId, forgedCopy(mallory).rosteredBy(forger, roomId.value))
        val carol = PeerId("carol")
        admit(s, hello) {
            s.from(hostId, forgedCopy(carol).copy(displayName = "Carol").rosteredBy(hostDevice, roomId.value))
        }
        assertAll(
            { assertTrue(s.names(hostId), "rig: the real host admitted the joiner") },
            { assertTrue(!s.names(mallory), "the planted entry does not stay: ${s.room.roster.value.map { it.id.value }}") },
            { assertTrue(s.names(carol), "control: the real host's copy that ran ahead of the Welcome stays") },
        )
        s.room.leave()
    }

    /**
     * The same plant, under the id of a member the real host then names ahead of the `Welcome`. The
     * joiner already holds the forger's entry for that id when the real copy comes, so the real copy
     * changes nothing; the forger's entry must still not stay. On the first cut of the fix it stayed,
     * because the real copy's check was recorded over the forger's.
     */
    @Test
    fun anEntryPlantedUnderARealMembersIdIsNotKeptByTheRealCopy() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val hello = s.hello()
        val forger = fakeDeviceKey(9)
        val carol = PeerId("carol")
        s.from(hostId, AdmitMessage.Challenge(challengeFor(hello, forger).wire))
        s.from(hostId, forgedCopy(carol).rosteredBy(forger, roomId.value))
        assertTrue(s.room.roster.value.any { it.id == carol && it.identity.displayName == "Mallory" }, "rig: the forger's entry was taken")
        admit(s, hello) {
            s.from(hostId, forgedCopy(carol).copy(displayName = "Carol").rosteredBy(hostDevice, roomId.value))
        }
        assertAll(
            { assertTrue(s.names(hostId), "rig: the real host admitted the joiner") },
            {
                assertTrue(
                    s.room.roster.value.none { it.id == carol && it.identity.displayName == "Mallory" },
                    "the forger's entry does not stay: ${s.room.roster.value.map { it.id.value to it.identity.displayName }}",
                )
            },
        )
        s.room.leave()
    }

    /**
     * A copy that passes its check and is then dropped leaves no record behind. A forger sends the
     * real host's entry for Carol with its unsigned `answers` rewritten to an older Hello, so it checks
     * against the real challenge and is then dropped as a stale burst. It then answers the Hello's
     * nonce with a challenge of its own and sends its own entry for Carol, which is taken. When the
     * real host admits the joiner, the forger's Carol must not stay: a record written at the check
     * said Carol was checked under the real key, so the forger's key held a member's seat. Red on the
     * first cut of the recheck.
     */
    @Test
    fun aCheckedCopyThatIsDroppedLeavesNoRecord() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val hello = s.hello()
        val forger = fakeDeviceKey(9)
        val carol = PeerId("carol")
        val realCarol = forgedCopy(carol).copy(displayName = "Carol").rosteredBy(hostDevice, roomId.value)
        s.from(hostId, AdmitMessage.Challenge(challengeFor(hello).wire))
        val olderHello = ByteArray(assertNotNull(hello.joinerNonce).size) { 7 }
        s.from(hostId, realCarol.copy(answers = olderHello))
        assertTrue(!s.names(carol), "rig: the stale copy was dropped")
        s.from(hostId, AdmitMessage.Challenge(challengeFor(hello, forger).wire))
        s.from(hostId, forgedCopy(carol).rosteredBy(forger, roomId.value))
        assertTrue(s.room.roster.value.any { it.id == carol && it.identity.displayName == "Mallory" }, "rig: the forger's entry was taken")
        admit(s, hello) { s.from(hostId, realCarol) }
        assertAll(
            { assertTrue(s.names(hostId), "rig: the real host admitted the joiner") },
            {
                assertTrue(
                    s.room.roster.value.none { it.id == carol && it.identity.displayName == "Mallory" },
                    "the forger's entry does not stay: ${s.room.roster.value.map { it.id.value to it.identity.displayName }}",
                )
            },
        )
        s.room.leave()
    }

    /**
     * A real entry is judged on its own check. A planted entry that leaves before the `Welcome` leaves
     * its record behind only if nothing clears it, and the real host then seats a member under that id
     * again: the real entry must stay. Either the record leaving with its entry, or the new entry's
     * record replacing it, is enough; this reds only when both are gone.
     */
    @Test
    fun aRealEntryUnderAnIdWhosePlantLeftStays() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val hello = s.hello()
        val forger = fakeDeviceKey(9)
        val carol = PeerId("carol")
        s.from(hostId, AdmitMessage.Challenge(challengeFor(hello, forger).wire))
        s.from(hostId, forgedCopy(carol).rosteredBy(forger, roomId.value))
        s.from(hostId, AdmitMessage.Farewell(carol.value))
        assertTrue(!s.names(carol), "rig: the planted entry left")
        admit(s, hello) {
            s.from(hostId, forgedCopy(carol).copy(displayName = "Carol").rosteredBy(hostDevice, roomId.value))
        }
        assertAll(
            { assertTrue(s.names(hostId), "rig: the real host admitted the joiner") },
            {
                assertTrue(
                    s.room.roster.value.any { it.id == carol && it.identity.displayName == "Carol" },
                    "the real entry stays: ${s.room.roster.value.map { it.id.value to it.identity.displayName }}",
                )
            },
        )
        s.room.leave()
    }

    /**
     * The room id a member reads is the one its host's `Welcome` proved, never one a copy named first
     * (#4427). Before the first `Welcome` a forger under the host's peer id signs a challenge and a
     * roster copy for a room of its own; the copy is taken provisionally. The room id must not be, since
     * it is written once: it kept the forger's for the life of the room.
     */
    @Test
    fun aRoomIdPlantedBeforeTheFirstWelcomeIsNotTaken() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val hello = s.hello()
        val forger = fakeDeviceKey(9)
        val forged = Challenge.signV2(
            forger, null, "room-evil", null, hostId.value, bob.value,
            assertNotNull(hello.joinerNonce), ByteArray(Challenge.NONCE_SIZE) { 3 },
        )
        s.from(hostId, AdmitMessage.Challenge(forged.wire))
        s.from(hostId, forgedCopy(mallory).copy(roomId = "room-evil").rosteredBy(forger, "room-evil"))
        assertTrue(s.names(mallory), "rig: the forger's copy was taken")
        val planted = s.room.roomId.value
        admit(s, hello)
        assertAll(
            { assertEquals(null, planted, "no room id before the joiner is admitted") },
            { assertEquals(roomId, s.room.roomId.value, "the room id is the host's") },
        )
        s.room.leave()
    }

    /** The host's own entry on [s]'s roster, as its name and key. */
    private fun hostEntry(s: Scripted): Pair<String, us.tractat.kuilt.identity.DidKey>? =
        s.room.roster.value.firstOrNull { it.id == hostId }?.let { it.identity.displayName to it.key }

    /** The intro a forger writes under the host's peer id: the shape a host sends, naming [key]. */
    private fun forgedIntro(key: us.tractat.kuilt.identity.DidKey, hello: AdmitMessage.Hello): AdmitMessage.Welcome =
        AdmitMessage.Welcome(hostId.value, "Evil", hostId.value, key, answers = hello.joinerNonce)

    /**
     * The host's own entry is the intro, which carries no roster signature: only the key it names is
     * checked. A forger under the host's peer id answers the clear nonce of the joiner's first Hello
     * with a challenge of its own, then sends an intro naming its own key, which that challenge
     * proves. The real host then challenges and admits the joiner as usual. The joiner's roster must
     * show the host under the real host's key and name (#4429). Red before the fix, when the planted
     * intro stayed and the real one was dropped as already known.
     */
    @Test
    fun aHostIntroPlantedBeforeTheFirstWelcomeUnderAForgedChallengeIsNotKept() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val hello = s.hello()
        val forger = fakeDeviceKey(9)
        s.from(hostId, AdmitMessage.Challenge(challengeFor(hello, forger).wire))
        s.from(hostId, forgedIntro(forger.id, hello))
        admit(s, hello)
        assertEquals("Host" to hostDevice.id, hostEntry(s), "the host's entry is the real host's")
        s.room.leave()
    }

    /**
     * The same plant under the real host's key, between its challenge and its `Welcome`. The key is
     * the proven one, so a check on the key alone takes it, and the forger names the host. The real
     * host's intro must be the one kept. Red before the fix.
     */
    @Test
    fun aHostIntroPlantedBeforeTheFirstWelcomeUnderTheRealKeyIsNotKept() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val hello = s.hello()
        admit(s, hello) { s.from(hostId, forgedIntro(hostDevice.id, hello)) }
        assertEquals("Host" to hostDevice.id, hostEntry(s), "the host's entry is the real host's")
        s.room.leave()
    }

    /** Control for the two above: with nothing planted, the real host's intro is what names it. */
    @Test
    fun theRealHostIntroNamesTheHost() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = admitted().s
        assertEquals("Host" to hostDevice.id, hostEntry(s), "the host's entry is the real host's")
        s.room.leave()
    }

    /**
     * A copy a non-host peer sends under its own id was ignored before #4123 too, by the gate that
     * takes a `Welcome` only from the identified host (#1180). It stays ignored.
     */
    @Test
    fun aRosterCopyFromANonHostPeerIsIgnored() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = admitted().s
        s.from(mallory, forgedCopy(mallory))
        assertTrue(!s.names(mallory), "the entry is not on the roster: ${s.room.roster.value.map { it.id.value }}")
        s.room.leave()
    }

    /**
     * Each forgery the entry's signature is there to stop, sent under the host's peer id to its own
     * admitted joiner, adds nobody. Every row carries a real entry the host signed, or one signed as it
     * would be by another key, so only the one field named differs from a copy the member takes. The
     * controls are the host's own copy and its own burst `Welcome`, each taken.
     */
    @Test
    fun aRosterCopyIsTakenOnlyAsTheHostSignedIt() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val admitted = admitted()
        val s = admitted.s
        suspend fun taken(peer: PeerId, welcome: AdmitMessage.Welcome): Boolean {
            s.from(hostId, welcome)
            return s.names(peer)
        }
        // A fresh peer per row, so one row taken cannot make a later row read as taken.
        suspend fun genuine(peer: String) =
            forgedCopy(PeerId(peer)).copy(displayName = peer, deviceId = "device-$peer").rosteredBy(hostDevice, roomId.value)
        // A device the host let back in on its pass, named with the id it held before, or with none
        // when the host has forgotten it.
        suspend fun genuineReturn(peer: String, previous: String? = "old-$peer") =
            forgedCopy(PeerId(peer)).copy(displayName = peer, returnKind = ReturnKind.Returning, previousPeerId = previous)
                .rosteredBy(hostDevice, roomId.value)
        val signedEntry = assertNotNull(genuine("carol").rosterEntry)

        val directSignature = taken(mallory, forgedCopy(mallory).copy(rosterEntry = admitted.hostWelcome))
        val otherRoom = taken(PeerId("m2"), forgedCopy(PeerId("m2")).rosteredBy(hostDevice, "room-2"))
        val otherRoomBeside = taken(PeerId("m3"), genuine("m3").copy(roomId = "room-2"))
        val otherKey = taken(PeerId("m4"), forgedCopy(PeerId("m4")).rosteredBy(fakeDeviceKey(9), roomId.value))
        val movedPeerId = taken(PeerId("m5"), genuine("carol").copy(assignedPeerId = "m5"))
        val swappedKey = taken(PeerId("m6"), genuine("m6").copy(key = TEST_KEY_B))
        val renamed = taken(PeerId("m7"), genuine("m7").copy(displayName = "Mallory"))
        val markedReturning = taken(PeerId("m8"), genuine("m8").copy(returnKind = ReturnKind.Returning, previousPeerId = "bob"))
        val swappedPersona = taken(PeerId("m9"), genuine("m9").copy(persona = OTHER_PERSONA))
        val otherSession = taken(PeerId("m10"), genuine("m10").copy(sessionId = "session-mallory"))
        val otherDevice = taken(PeerId("m11"), genuine("m11").copy(deviceId = "device-mallory"))
        val otherPrevious = taken(PeerId("m12"), genuineReturn("m12").copy(previousPeerId = "bob"))
        // Naming no previous id, so only the mark tells this copy from a plain admission's.
        val strippedReturn = taken(PeerId("m13"), genuineReturn("m13", previous = null).copy(returnKind = null))
        val asSignedReturn = taken(PeerId("erin"), genuineReturn("erin"))
        val asSigned = taken(PeerId("carol"), genuine("carol"))
        val burst = taken(PeerId("dave"), genuine("dave").copy(roomId = null, answers = admitted.challenge.joinerNonce))
        assertAll(
            { assertTrue(signedEntry.isNotEmpty(), "rig: the genuine copy carries an entry") },
            { assertTrue(!directSignature, "a direct Welcome's signature is no roster entry") },
            { assertTrue(!otherRoom, "an entry signed for another room is refused") },
            { assertTrue(!otherRoomBeside, "and so is one naming another room beside the signed one") },
            { assertTrue(!otherKey, "an entry another key signed is refused") },
            { assertTrue(!movedPeerId, "a real entry moved to another peer id is refused") },
            { assertTrue(!swappedKey, "a real entry with its key swapped is refused") },
            { assertTrue(!renamed, "a real entry renamed is refused") },
            { assertTrue(!markedReturning, "a real entry marked returning is refused") },
            { assertTrue(!swappedPersona, "a real entry with another persona is refused") },
            { assertTrue(!otherSession, "a real entry with another session id is refused") },
            { assertTrue(!otherDevice, "a real entry with another device id is refused") },
            { assertTrue(!otherPrevious, "a real return naming another previous peer id is refused") },
            { assertTrue(!strippedReturn, "a real return with its mark stripped is refused") },
            { assertTrue(asSignedReturn, "control: the host's own copy of a return is taken") },
            { assertTrue(asSigned, "control: the host's own copy is taken") },
            { assertTrue(burst, "control: the host's own burst Welcome is taken too") },
        )
        s.room.leave()
    }

    /**
     * [welcome] encoded with its room id written as the empty string. It is encoded naming
     * [SENTINEL_ROOM], and that one CBOR text string is replaced: a `Welcome` naming a blank room
     * can no longer be built (#4432), so a forger's bytes are written by hand.
     */
    private fun withBlankRoomId(welcome: AdmitMessage.Welcome): ByteArray {
        require(welcome.roomId == SENTINEL_ROOM) { "encode the Welcome naming the sentinel room" }
        val bytes = AdmitMessage.encode(welcome)
        // The key "roomId" (a 6-byte text string, 0x66) and its value, the 1-byte text string "~" (0x61).
        val named = byteArrayOf(0x66) + "roomId".encodeToByteArray() + byteArrayOf(0x61) + SENTINEL_ROOM.encodeToByteArray()
        val at = (0..bytes.size - named.size).single { i -> named.indices.all { bytes[i + it] == named[it] } }
        // The same key, and the empty text string (0x60).
        val blank = byteArrayOf(0x66) + "roomId".encodeToByteArray() + byteArrayOf(0x60)
        return bytes.copyOfRange(0, at) + blank + bytes.copyOfRange(at + named.size, bytes.size)
    }

    private fun Scripted.proofsToHost(): Int =
        fake.directed.count { it.first == hostId && AdmitMessage.decode(it.second) is AdmitMessage.Proof }

    /**
     * A `Welcome` naming a blank room names no [RoomId], and is refused where it is decoded; the
     * joiner goes on handling frames (#4432). A forger under the host's peer id answers the clear
     * nonce of the joiner's first Hello with a challenge naming room `""`, then sends a roster copy
     * for that room signed by its own key, which the check before the first `Welcome` passes on that
     * challenge (#4123). Red before the fix: the joiner adopted the room id from the copy,
     * `RoomId("")` threw inside the frame loop, and the real host's challenge after it went
     * unanswered.
     */
    @Test
    fun aWelcomeNamingABlankRoomIsRefusedAndTheNextFrameIsHandled() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val s = unadmitted()
        val hello = s.hello()
        val forger = fakeDeviceKey(9)
        val blankRoom = Challenge.signV2(
            forger, null, "", null, hostId.value, bob.value,
            assertNotNull(hello.joinerNonce), ByteArray(Challenge.NONCE_SIZE) { 3 },
        )
        s.from(hostId, AdmitMessage.Challenge(blankRoom.wire))
        val answeredForgery = s.proofsToHost() == 1
        s.fake.deliver(hostId, withBlankRoomId(forgedCopy(mallory).copy(roomId = SENTINEL_ROOM).rosteredBy(forger, "")))
        testScheduler.runCurrent()
        s.from(hostId, AdmitMessage.Challenge(challengeFor(hello).wire))
        val answeredHost = s.proofsToHost() == 2
        assertAll(
            { assertTrue(answeredForgery, "rig: the joiner answered the forged challenge") },
            { assertTrue(answeredHost, "the real host's challenge, the frame after the refused one, is answered") },
            { assertTrue(!s.names(mallory), "the refused copy adds no one: ${s.room.roster.value.map { it.id.value }}") },
        )
        admit(s, hello)
        assertEquals(roomId, s.room.roomId.value, "the room id is the one the real host's Welcome names")
        s.room.leave()
    }

    /**
     * The other half of the rule above (#4436): only a value that will not convert costs its frame
     * alone. A handler that throws on a frame that decoded is a bug, and it ends the room, since the
     * room's state may be half-updated. Here the handler of a `Paused` reads a clock that throws, on a
     * joiner that has just refused a `Welcome` naming a blank room and carried on.
     */
    @Test
    fun aHandlerThatThrowsEndsTheRoomWhereARefusedFrameDidNot() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val now = virtualClock()
        var broken = false
        // Throws once, to the first reader: the frame loop. The host's heartbeat detector reads the clock after it.
        val s = unadmitted(clock = { if (broken) { broken = false; error("boom") } else now() })
        val events = mutableListOf<MembershipEvent>()
        backgroundScope.launch { s.room.events.collect { events += it } }
        admit(s, s.hello())
        s.fake.deliver(hostId, withBlankRoomId(forgedCopy(mallory).copy(roomId = SENTINEL_ROOM)))
        testScheduler.runCurrent()
        val endedByRefusal = events.any { it is MembershipEvent.Left }
        broken = true
        s.from(hostId, AdmitMessage.Paused(mallory.value, expiresAt = 0L))
        val left = events.filterIsInstance<MembershipEvent.Left>()
        val reason = left.singleOrNull()?.reason
        assertAll(
            { assertTrue(!endedByRefusal, "a frame naming a blank room is refused and the room goes on") },
            { assertEquals(listOf(bob), left.map { it.peerId }, "the throwing handler ends the joiner's own room, once: $events") },
            { assertTrue(reason is LeaveReason.Error && "seam reader failed" in reason.message && "boom" in reason.message, "through the frame loop, naming the throw: $reason") },
        )
    }

    private companion object {
        const val MEMBERSHIP = "membership-1"

        /** The one-character room id [withBlankRoomId] replaces with the empty string. */
        const val SENTINEL_ROOM = "~"

        /** A persona id that parses, and names a persona nobody in this room was admitted as. */
        const val OTHER_PERSONA = "persona:z29d2S7vB453rNYFdR5Ycwt7y9haRT5fwVwL9zTmBhfV2"
    }
}
