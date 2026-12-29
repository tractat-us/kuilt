@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.serializer
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.BoundedCounter
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.quilter.VersionRoom.Companion.DISAGREE
import us.tractat.kuilt.quilter.VersionRoom.Companion.NEVER_STOPS
import us.tractat.kuilt.quilter.VersionRoom.Companion.STATES_GO_ROUND
import us.tractat.kuilt.quilter.VersionRoom.Companion.UNACKED
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The current build as the *older* member of a room, one test for each change that the table in
 * `docs/architecture/session.md` (*The floor covers `Quilter` and Raft too*) allows a later build to
 * make (#4572). Once this build is out, nothing can mend how it treats a newer one.
 *
 * Every test runs its session twice. The first time with the change as the table allows it. The
 * second with the change made wrongly, to show that the session would notice.
 */
class OlderMemberTest {

    private val current = Entries.build()
    private val envelope = QuiltCodec(Entries.Serializer())

    /** The room's three members write, two writes are lost on their way to the older one, and what is wrong at the end. */
    private suspend fun TestScope.session(newer: Build<Entries>, older: Build<Entries> = current): VersionRoom<Entries> {
        val room = VersionRoom(this, older, newer).open()
        room.all.forEach { it.write("hello") }
        room.settle()
        val (first, second) = room.newer
        room.older.deaf = true
        first.write("lost, and the next one shows it")
        second.write("lost, and nothing shows it but a digest")
        room.settle()
        room.older.deaf = false
        first.write("after the gap")
        room.older.write("from the older one")
        room.settle()
        return room
    }

    private fun VersionRoom<Entries>.Member.write(note: String) = quilter.mutate { it.plus(quilter.replica, note) }

    /** Whether every member knows that every other has all of [author]'s entries, so a clean-up may drop what they replace. */
    private fun VersionRoom<Entries>.mayCleanUpAfter(author: VersionRoom<Entries>.Member): Boolean = all.all {
        it.quilter.cutFrontier.value.stableCut[author.quilter.replica] >= author.state.next(author.quilter.replica).seq - 1
    }

    // ---- "a new optional field in a QuiltMessage" ----

    @Test
    fun aFieldNobodyKnowsInEveryFrameChangesNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val newer = Entries.build(sends = { listOf(withUnknownField(it)) })
        val strict = Entries.build(reads = { frame -> frame.takeIf { readsStrictly(it) } })

        val problems = session(newer).problems()
        val whenStrict = session(newer, older = strict).problems()

        assertAll(
            { assertEquals(emptyList(), problems) },
            { assertContains(whenStrict, DISAGREE, "rig: a reader that refuses the field loses every frame") },
        )
    }

    /** The kinds come from the sealed serializer, so a new one cannot be left out. */
    @Test
    fun everyKindOfFrameWithAFieldNobodyKnowsReadsAsIfItWereAbsent() {
        val frames = QuiltMessageGoldenVectorTest.everyFrame()
        assertAll(
            { assertEquals(namesOfKinds(QuiltMessage.serializer()), frames.keys, "every kind is here") },
            *frames.map { (kind, frame) ->
                {
                    val grown = withUnknownField(frame)
                    assertEquals(frame.toHexString(), envelope.encode(envelope.decode(grown)).toHexString(), kind)
                    assertTrue(!readsStrictly(grown), "rig: a strict codec refuses the field in $kind")
                }
            }.toTypedArray(),
        )
    }

    // ---- "a new kind of QuiltMessage" ----

    @Test
    fun aKindNobodyKnowsBesideTheOldOnesChangesNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        fun inPlaceOf(kind: String?) = Entries.build(
            sends = { frame ->
                val news = unknownKind("bulkAck")
                if (kind != null && envelope.decode(frame).isA(kind)) listOf(news) else listOf(frame, news)
            },
        )

        val room = session(inPlaceOf(null))
        val problems = room.problems()
        val cleansUp = room.mayCleanUpAfter(room.older)
        val withoutAck = session(inPlaceOf("ack")).problems()
        val muted = session(inPlaceOf("delivered")).apply { problems() }

        assertAll(
            { assertEquals(emptyList(), problems) },
            { assertTrue(cleansUp, "and every member can clean up") },
            { assertContains(withoutAck, "old $UNACKED", "rig: without Ack the older one keeps its deltas") },
            { assertTrue(!muted.mayCleanUpAfter(muted.older), "rig: without Delivered nobody cleans up") },
        )
    }

    // ---- "a clean-up that needs to hear something new from every member" ----

    /** The newer build's clean-up runs once every member has said a new word. The older one never does. */
    @Test
    fun aCleanUpThatWaitsForANewWordWaitsForTheOlderMember() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        class Listener {
            var heard = 0
            val build = Entries.build(
                sends = { listOf(it, unknownKind("readyToPurge")) },
                reads = { frame ->
                    if (kindOf(frame) == "readyToPurge") heard++
                    frame
                },
            )
        }

        val mixed = Listener()
        val room = session(mixed.build)
        val problems = room.problems()
        val heardFromOld = room.older.sentKinds.count { it == "readyToPurge" }
        // The same session with no older member in it: now the word comes from all three.
        val allNew = Listener()
        val oldToo = session(allNew.build, older = allNew.build)
        oldToo.problems()

        assertAll(
            { assertEquals(emptyList(), problems, "the group shares its data meanwhile") },
            { assertTrue(mixed.heard > 0, "rig: the newer ones do say it") },
            { assertEquals(0, heardFromOld, "the older one never does, whatever it was sent") },
            { assertTrue(allNew.heard > mixed.heard, "rig: and a newer one in its place would") },
        )
    }

    // ---- "a new field in a CRDT's encoding … only with a higher `needs`" ----

    /**
     * A newer member writes something that an older build must not half understand. The older one
     * takes nothing of it, says so, and the rest of the room goes on.
     */
    @Test
    fun aStateThatNeedsANewerBuildStopsTheOlderMemberAndNobodyElse() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = session(needingBuild(saysSo = true))
        room.rounds()
        val agreed = room.all.map { it.state }.toSet().size
        val aheadBefore = room.older.quilter.peersAhead.value
        val (first, second) = room.newer

        first.write("$NEW thing")
        first.write("plain, but after it")
        second.write("plain, from another")
        room.older.write("from the one left behind")
        room.settle()
        val aheadAtOnce = room.older.quilter.peersAhead.value
        val problems = room.problems()
        val statesFromNewer = room.wholeStatesFromNewer { room.rounds() }

        val notes = room.older.state.notes.values
        val silent = session(needingBuild(saysSo = false))
        silent.newer.first().write("$NEW thing")
        silent.problems()

        assertAll(
            { assertEquals(1, agreed, "rig: they agreed before the new thing") },
            { assertEquals(emptySet(), aheadBefore, "and nobody was ahead") },
            { assertEquals(setOf(first.id), aheadAtOnce, "the one that wrote it is named") },
            { assertEquals(room.newer.map { it.id }.toSet(), room.older.quilter.peersAhead.value, "and later the one that sent it on") },
            { assertTrue(notes.none { it.startsWith(NEW) }, "none of it was taken: $notes") },
            { assertTrue("plain, but after it" !in notes, "nor what its author wrote afterwards") },
            { assertTrue("plain, from another" in notes, "what others write is") },
            { assertEquals(1, room.newer.map { it.state }.toSet().size, "the newer ones agree") },
            { assertTrue("from the one left behind" in first.state.notes.values, "and hear the older one") },
            { assertEquals(0, statesFromNewer, "nobody goes on sending it a state that it cannot read") },
            { assertTrue(problems.none { NEVER_STOPS in it }, "$problems") },
            { assertTrue(silent.older.state.notes.values.any { it.startsWith(NEW) }, "rig: without needs it takes the new thing") },
        )
    }

    /**
     * A member that writes nothing new still sends states that hold what another wrote, and the older
     * one cannot read those. It can read that member's deltas, so a lost one must not cut it off.
     */
    @Test
    fun aLostDeltaOfAMemberWhoseStatesCannotBeReadComesInTheEnd() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        class Outcome(val name: String, val lacks: Int, val unacked: Int, val states: Int)

        suspend fun losing(minutes: Int, writesMeanwhile: Boolean): Outcome {
            var losing = false
            val isPlain = { frame: ByteArray -> (envelope.decode(frame) as? QuiltMessage.Delta)?.sender == ReplicaId("new-2") }
            val older = Entries.build(reads = { frame -> frame.takeUnless { losing && isPlain(it) } })
            val room = VersionRoom(this, older, needingBuild(saysSo = true)).open()
            val (tooNew, plain) = room.newer
            tooNew.write("$NEW thing")
            room.rounds()
            val written = mutableSetOf<String>()
            fun VersionRoom<Entries>.Member.note(text: String) { written += text; write(text) }

            losing = true
            plain.note("lost")
            repeat(minutes) {
                if (writesMeanwhile) repeat(10) { again -> plain.note("lost too $it $again") }
                room.rounds(1)
            }
            losing = false
            val states = room.wholeStatesFromNewer {
                repeat(60) {
                    plain.note("later $it")
                    room.rounds(1)
                }
            }
            room.rounds()
            return Outcome(
                "$minutes minutes, ${written.size} writes",
                (written - room.older.state.notes.values.toSet()).size,
                plain.quilter.pendingDeltasForTest.size,
                states,
            )
        }

        val outcomes = listOf(losing(3, false), losing(10, false), losing(3, true), losing(10, true))

        assertAll(
            *outcomes.flatMap { outcome ->
                listOf(
                    { assertEquals(0, outcome.lacks, "${outcome.name}: how many the older one lacks") },
                    { assertEquals(0, outcome.unacked, "${outcome.name}: deltas kept back") },
                    { assertTrue(outcome.states <= 90, "${outcome.name}: ${outcome.states} whole states in 60 rounds") },
                )
            }.toTypedArray(),
        )
    }

    /**
     * A member that is out of the room for longer than [QuilterConfig.evictionAfter] is forgotten, and
     * comes back with a state that cannot be read and with its old deltas gone. The older one has those
     * already, so it goes on where it was.
     */
    @Test
    fun aMemberWhoseStatesCannotBeReadIsHeardAgainAfterAnAbsence() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        suspend fun lacksAfter(minutes: Int, newWhileAway: Boolean = false, whoIsAway: (VersionRoom<Entries>) -> VersionRoom<Entries>.Member): Int {
            val room = VersionRoom(this, current, needingBuild(saysSo = true), comesAndGoes = true).open()
            val (tooNew, plain) = room.newer
            if (!newWhileAway) tooNew.write("$NEW thing")
            repeat(5) { plain.write("before $it") }
            room.rounds()
            val before = room.older.state.notes.values.count { it.startsWith("before") }
            val absent = whoIsAway(room)
            absent.away = true
            if (newWhileAway) tooNew.write("$NEW thing")
            room.rounds(minutes)
            absent.away = false
            room.rounds(1)
            repeat(30) {
                plain.write("after $it")
                room.rounds(1)
            }
            room.rounds()
            assertEquals(5, before, "rig: it held all of them")
            return 35 - room.older.state.notes.values.count { it.startsWith("before") || it.startsWith("after") }
        }

        val short = lacksAfter(3) { it.newer.last() }
        val long = lacksAfter(8) { it.newer.last() }
        val newMeanwhile = lacksAfter(8, newWhileAway = true) { it.newer.last() }
        val olderAway = lacksAfter(8) { it.older }

        assertAll(
            { assertEquals(0, short, "3 minutes") },
            { assertEquals(0, long, "8 minutes") },
            { assertEquals(0, newMeanwhile, "8 minutes, and the first new thing meanwhile") },
            { assertEquals(0, olderAway, "the older one itself was away, and missed nothing") },
        )
    }

    /** A gap in the deltas of a member whose states cannot be read is asked about once, and then now and then. */
    @Test
    fun aLongGapIsNotReplayedToTheRoomForEachLaterDelta() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        suspend fun replaying(backlog: Int): Pair<Int, Int> {
            val weather = Random(backlog)
            var rough = false
            val room = VersionRoom(this, current, needingBuild(saysSo = true)) { seam ->
                object : Seam by seam {
                    override val incoming = channelFlow {
                        seam.incoming.collect { frame ->
                            if (!rough) return@collect send(frame)
                            if (weather.nextInt(10) == 0) return@collect
                            launch { delay(200); send(frame) }
                        }
                    }
                }
            }.open()
            val (tooNew, plain) = room.newer
            tooNew.write("$NEW thing")
            room.rounds()
            room.older.deaf = true
            repeat(backlog) {
                plain.write("backlog $it")
                testScheduler.runCurrent() // or several writes would go out as one delta
            }
            room.settle()
            room.older.deaf = false
            rough = true
            val deltas = room.deltasFromNewer {
                repeat(20) {
                    plain.write("later $it")
                    room.settle()
                }
                room.rounds()
            }
            rough = false
            room.rounds()
            return deltas to backlog + 20 - room.older.state.notes.keys.count { it.replica == plain.quilter.replica }
        }

        assertAll(
            *listOf(100, 300).flatMap { backlog ->
                val (deltas, lacks) = replaying(backlog)
                listOf(
                    { assertEquals(0, lacks, "backlog $backlog: how many the older one lacks") },
                    { assertTrue(deltas <= 3 * (backlog + 20), "backlog $backlog: $deltas deltas sent to the room") },
                )
            }.toTypedArray(),
        )
    }

    /** After the older member has updated, it takes everything it missed. */
    @Test
    fun aMemberThatUpdatesTakesWhatItMissed() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val newer = needingBuild(saysSo = true)
        var updated = false
        // The older member's own build, until it is updated in place: from then on it knows the higher number.
        val older = Entries.build(reads = { if (updated) newer.reads(it) else it }, sends = { if (updated) newer.sends(it) else listOf(it) })
        val room = session(newer, older)
        room.newer.first().write("$NEW thing")
        room.rounds()
        val before = room.older.state.notes.values.any { it.startsWith(NEW) }

        updated = true
        room.newer.first().write("and one more") // another root, so a whole state is asked for again
        val problems = room.problems()

        assertAll(
            { assertTrue(!before, "rig: it had not got the new thing") },
            { assertEquals(emptyList(), problems) },
        )
    }

    // ---- "an operation that writes something else than before, but valid" ----

    @Test
    fun aWriteOfAnotherShapeThatEveryBuildReadsIsTakenLikeAnyOther() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        // The newer build sends all of its author's entries with each new one.
        fun VersionRoom<Entries>.Member.writeAll(note: String) = quilter.mutate { state ->
            val own = state.notes.filterKeys { it.replica == quilter.replica }
            Patch(state.plus(quilter.replica, note).delta.with(own))
        }

        val room = session(current)
        room.newer.forEach { it.writeAll("all of mine") }
        val problems = room.problems()
        // The same, in a form that the older one refuses.
        val refused = session(Entries.build(sends = { frame -> listOf(envelope.encode(grownState(envelope.decode(frame)))) }))

        assertAll(
            { assertEquals(emptyList(), problems) },
            { assertContains(refused.problems(), DISAGREE, "rig: a write that the older one refuses is lost") },
        )
    }

    // ---- "refusing a state or message that was read before" ----

    @Test
    fun aNewerBuildMayRefuseWhatThisOneNeverSends() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        fun refusing(isBad: (QuiltMessage) -> Boolean) =
            Entries.build(reads = { frame -> frame.takeUnless { isBad(envelope.decode(it)) } })

        val room = session(
            refusing { message ->
                when (message) {
                    is QuiltMessage.Delta -> message.seq < 1L || message.needs != 0
                    is QuiltMessage.Ack -> message.seq < 1L
                    is QuiltMessage.FullState -> message.upThrough < 0L || message.needs != 0
                    is QuiltMessage.StateReply -> message.upThrough < 0L || message.needs != 0
                    is QuiltMessage.Resend -> message.fromSeq < 1L || message.toSeq < message.fromSeq
                    is QuiltMessage.VectorDigest, is QuiltMessage.FullStateRequest, is QuiltMessage.Delivered -> false
                }
            },
        )
        val problems = room.problems()
        val kinds = room.older.sentKinds.toSet()
        // And one that refuses what this build does send: a state from a member that has written nothing.
        val tooStrict = session(refusing { it is QuiltMessage.FullState && it.upThrough == 0L })

        assertAll(
            { assertEquals(emptyList(), problems) },
            { assertEquals(listOf(0, 0), room.newer.map { it.refused }, "nothing of the older one's was refused") },
            { assertTrue(kinds.containsAll(setOf("delta", "ack", "fullState", "resend", "vectorDigest", "delivered")), "rig: it sent $kinds") },
            { assertTrue(tooStrict.newer.any { it.refused > 0 }, "rig: a refusal is counted") },
        )
    }

    // ---- "another result from `piece`" ----

    /** Two notes under one dot: no build writes that, so two builds may settle it in two ways. */
    @Test
    fun anotherResultForAStateNobodyWritesChangesNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val newer = Entries.build(Entries.Rules(tie = { mine, theirs -> maxOf(mine, theirs) }))

        val problems = session(newer).problems()
        val pair = session(newer)
        val twice = pair.older.state.next(pair.older.quilter.replica)
        pair.older.quilter.apply(Patch(Entries.build().initial.with(mapOf(twice to "a"))))
        pair.newer.first().quilter.apply(Patch(Entries.build().initial.with(mapOf(twice to "b"))))

        assertAll(
            { assertEquals(emptyList(), problems) },
            { assertContains(pair.problems(), DISAGREE, "rig: such a pair does part them") },
        )
    }

    // ---- "a fix to how a state is read" ----

    /** The newer build shows notes in capitals. The bytes and the merge are the same. */
    @Test
    fun anotherReadingOfTheSameStateChangesNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        fun newReading(state: Entries) = state.notes.filterValues { it != "hello" }

        val room = session(current)
        val problems = room.problems()
        // The same reading, but now it decides what a clean-up drops.
        val cleaning = session(Entries.build(Entries.Rules(keeps = { _, note -> note != "hello" })))
        val whenItCleans = cleaning.problems()

        assertAll(
            { assertEquals(emptyList(), problems) },
            { assertTrue(newReading(room.newer.first().state) != room.older.state.notes, "rig: the two readings differ") },
            { assertContains(whenItCleans, DISAGREE, "rig: a clean-up by the new reading parts them") },
            { assertContains(whenItCleans, STATES_GO_ROUND, "rig: for good, and at a cost in every round") },
        )
    }

    // ---- "another choice of what a clean-up drops" ----

    /** The newer build keeps the last two lines and the older one the last four. Both kinds of drop merge. */
    @Test
    fun anotherChoiceOfWhatACleanUpDropsStillMerges() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val lines = Build(Rga.empty(), Rga.wireSerializer(serializer<Int>()))
        val room = VersionRoom(this, lines, lines).open()
        fun VersionRoom<Rga<Int>>.Member.keepLast(count: Int) = RgaGcCoordinator(
            state = quilter.state,
            cutFrontier = quilter.cutFrontier,
            delivered = quilter.deliveredLocal,
            applyCompaction = { patch -> quilter.apply(patch) },
            windowPolicy = WindowPolicy.byCount(count),
            scope = backgroundScope,
        )
        room.older.keepLast(OLD_WINDOW)
        room.newer.forEach { it.keepLast(NEW_WINDOW) }
        repeat(6) { line ->
            val writer = room.all[line % room.all.size].quilter
            writer.mutate { rga -> Patch(Rga.empty<Int>().apply(rga.insertAfter(writer.replica, rga.sequence.lastOrNull() ?: RgaId.HEAD, line).second)) }
            room.settle()
        }

        val problems = room.problems()

        assertAll(
            { assertEquals(emptyList(), problems) },
            { assertEquals(listOf(4, 5), room.older.state.toList(), "the older one takes the newer one's drops") },
        )
    }

    // ---- the transfer coordinator's one message follows the same table ----

    @Test
    fun aTransferRequestWithAFieldNobodyKnowsIsStillAnswered() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val self = PeerId("holder")
        val asker = PeerId("asker")
        val request = Cbor.encodeToByteArray(
            BoundedCounterCoordMessage.serializer(),
            BoundedCounterCoordMessage.TransferRequest(ReplicaId(asker.value), 5L),
        )
        suspend fun transfersAfter(frame: ByteArray): Int {
            val seam = FakeSeam(self, setOf(self, asker))
            var transfers = 0
            BoundedCounterTransferCoordinator(
                coordSeam = seam,
                state = MutableStateFlow(BoundedCounter.init(mapOf(ReplicaId(self.value) to 100L))),
                self = ReplicaId(self.value),
                applyTransfer = { transfers++ },
                scope = backgroundScope,
            )
            testScheduler.runCurrent()
            seam.deliver(asker, frame)
            testScheduler.runCurrent()
            return transfers
        }

        val transfers = listOf(request, withUnknownField(request), unknownKind("offer")).map { transfersAfter(it) }

        assertAll(
            { assertFailsWith<SerializationException>("rig: a strict codec refuses it") { Cbor.decodeFromByteArray(BoundedCounterCoordMessage.serializer(), withUnknownField(request)) } },
            { assertEquals(listOf(1, 1, 0), transfers, "as sent, grown, and of an unknown kind") },
        )
    }

    // ---- when two members can never agree ----

    /**
     * Two states that merge to different results never have one root. That is a fault of whoever
     * wrote them. The older member must still not turn it into whole states sent without a pause:
     * they compare digests once in a round, and send a state or two for it.
     */
    @Test
    fun membersThatCanNeverAgreeSendStatesNoFasterThanTheRounds() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = session(current)
        val twice = room.older.state.next(room.older.quilter.replica)
        room.older.quilter.apply(Patch(room.older.state.with(mapOf(twice to "a"))))
        room.newer.first().quilter.apply(Patch(room.older.state.with(mapOf(twice to "b"))))

        val problems = room.problems()

        assertAll(
            { assertContains(problems, DISAGREE, "rig: they never agree") },
            { assertContains(problems, STATES_GO_ROUND, "rig: and send states for it") },
            { assertTrue(problems.none { NEVER_STOPS in it }, "but not without a pause: $problems") },
        )
    }

    // ---- made-up builds ----

    /** A build whose states with a [NEW] note need a newer reader. It [saysSo] in `needs`, unless rigged. */
    private fun needingBuild(saysSo: Boolean) = Entries.build(
        sends = { frame ->
            val message = envelope.decode(frame)
            listOf(envelope.encode(message.withState(change = { it }, needs = { if (saysSo && isNew(it)) KNOWN_NEEDS + 1 else 0 })))
        },
        reads = { frame -> envelope.encode(envelope.decode(frame).withState(change = { it }, needs = { 0 })) },
    )

    private fun isNew(state: ByteArray): Boolean = envelope.decodeState(state).notes.values.any { it.startsWith(NEW) }

    private fun grownState(message: QuiltMessage) = message.withState(change = ::stateWithUnknownField, needs = { 0 })

    private fun readsStrictly(frame: ByteArray): Boolean =
        runCatchingCancellable { Cbor.decodeFromByteArray(QuiltMessage.serializer(), frame) }.isSuccess

    private fun kindOf(frame: ByteArray): String = frame.decodeToString(2, 2 + (frame[1] - 0x60))

    private fun QuiltMessage.isA(kind: String): Boolean = kindOf(envelope.encode(this)) == kind

    private companion object {
        /** How a note starts that only a newer build understands. */
        const val NEW = "new:"
        const val OLD_WINDOW = 4
        const val NEW_WINDOW = 2
    }
}
