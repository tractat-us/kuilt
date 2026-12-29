@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.game

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.raft.ClientId
import us.tractat.kuilt.raft.DedupKey
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll

/**
 * How a [TurnSequencer] writes an action when the app gives it no format: a [ByteArray] as a byte string, and in older builds as a
 * list of numbers. These bytes stay in stored logs.
 */
class TurnSequencerDefaultFormatTest {

    @Serializable
    private class Drawing(val player: Int, val strokes: ByteArray)

    @Serializable
    private enum class Suit { Red, Blue }

    @Serializable
    private sealed interface Move {
        @Serializable
        @SerialName("play")
        data class Play(val card: Int, val suit: Suit, val note: String? = null) : Move

        @Serializable
        @SerialName("discard")
        data class Discard(val cards: List<Long>, val counts: Map<String, Int>, val last: Boolean) : Move
    }

    @Test
    fun anActionWithAByteArrayGoesIntoTheLogAsAByteString() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val drawing = Drawing(player = 1, strokes = byteArrayOf(0, 23, 24, -128, -1))
        val committed = eventsAfter(Drawing.serializer(), DRAWING).single()
        val writtenDrawing = written(Drawing.serializer(), drawing)
        assertAll(
            { assertEquals(DRAWING, writtenDrawing) },
            { assertContentEquals(drawing.strokes, committed.getOrThrow().strokes) },
        )
    }

    /** What an older build stored for such an action is still right for every other one. */
    @Test
    fun anActionWithoutAByteArrayKeepsItsBytes() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val play = Move.Play(card = 300, suit = Suit.Blue, note = "Rosa's")
        val discard = Move.Discard(cards = listOf(1L, -500L), counts = mapOf("red" to 2), last = true)
        val writtenPlay = written(Move.serializer(), play)
        val writtenDiscard = written(Move.serializer(), discard)
        assertAll(
            { assertEquals(PLAY, writtenPlay) },
            { assertEquals(DISCARD, writtenDiscard) },
            { assertEquals(Cbor.encodeToByteArray(Move.serializer(), play).toHexString(), writtenPlay) },
            { assertEquals(Cbor.encodeToByteArray(Move.serializer(), discard).toHexString(), writtenDiscard) },
        )
    }

    /** To skip it would leave this player with another game than the rest. */
    @Test
    fun aStoredActionFromBeforeStopsTheStreamAndIsNotSkipped() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        for (old in listOf(DRAWING_BEFORE, EMPTY_DRAWING_BEFORE)) {
            val live = eventsAfter(Drawing.serializer(), DRAWING, old, DRAWING)
            val replayed = eventsAfter(Drawing.serializer(), DRAWING, old, DRAWING) { it.eventsFrom(1L) }
            assertAll(
                { assertEquals(listOf(true, false), live.map { it.isSuccess }, "$old, live") },
                { assertIs<SerializationException>(live.last().exceptionOrNull()) },
                { assertEquals(listOf(true, false), replayed.map { it.isSuccess }, "$old, replayed") },
                { assertIs<SerializationException>(replayed.last().exceptionOrNull()) },
            )
        }
    }

    @Test
    fun aSpeculativeSequencerFailsItsScopeAtSuchAnAction() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val failure = CompletableDeferred<Throwable>()
        val scope = CoroutineScope(coroutineContext + Job() + CoroutineExceptionHandler { _, thrown -> failure.complete(thrown) })
        val node = FakeRaftNode()
        val counting = object : SpeculativeGame<Int, Drawing> {
            override fun apply(state: Int, action: Drawing): Int = state + 1
            override fun snapshot(state: Int): Int = state
            override fun restore(snapshot: Int): Int = snapshot
        }
        val sequencer = SpeculativeSequencer(TurnSequencer(node, Drawing.serializer()), counting, initialState = 0, scope = scope)
        node.pushCommitted(entry(1L, DRAWING_BEFORE))
        assertIs<SerializationException>(failure.await())
        assertEquals(0, sequencer.confirmedCount.value)
    }

    /** An app that needs its old log goes on with the format that wrote it. */
    @Test
    fun aFormatOfTheAppsOwnIsKept() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val drawing = Drawing(player = 1, strokes = byteArrayOf(0, 23, 24, -128, -1))
        val read = eventsAfter(Drawing.serializer(), DRAWING_BEFORE, format = Cbor).single()
        assertAll(
            { assertContentEquals(drawing.strokes, read.getOrThrow().strokes) },
            { assertEquals(DRAWING_BEFORE, Cbor.encodeToByteArray(Drawing.serializer(), drawing).toHexString()) },
        )
    }

    private suspend fun <A> written(serializer: KSerializer<A>, action: A): String {
        val node = FakeRaftNode()
        node.setRole(RaftRole.Leader)
        TurnSequencer(node, serializer).propose(action)
        return node.proposals.single().toHexString()
    }

    /** What a [TurnSequencer] says to a log of [commands]: each action, and what it failed with if it did. */
    private suspend fun <A> eventsAfter(
        serializer: KSerializer<A>,
        vararg commands: String,
        format: Cbor? = null,
        stream: (TurnSequencer<A>) -> Flow<TurnEvent<A>> = { it.events },
    ): List<Result<A>> {
        val node = FakeRaftNode()
        commands.forEachIndexed { i, command -> node.pushCommitted(entry(i + 1L, command)) }
        node.close()
        val sequencer = if (format == null) TurnSequencer(node, serializer) else TurnSequencer(node, serializer, format)
        val seen = mutableListOf<Result<A>>()
        stream(sequencer).catch { seen += Result.failure(it) }.collect { event ->
            seen += Result.success(assertIs<TurnEvent.Committed<A>>(event).indexed.action)
        }
        return seen
    }

    private fun entry(index: Long, command: String) =
        LogEntry(index, term = 1L, command = command.hexToByteArray(), dedupKey = DedupKey(ClientId("peer"), index))

    private companion object {
        // wire vectors: an action in the log, in the default format
        const val DRAWING = "bf66706c6179657201677374726f6b65734500171880ffff"
        const val PLAY = "9f64706c6179bf646361726419012c647375697464426c7565646e6f746566526f73612773ffff"
        const val DISCARD = "9f6764697363617264bf6563617264739f013901f3ff66636f756e7473bf6372656402ff646c617374f5ffff"

        // not wire vectors: from before the floor
        const val DRAWING_BEFORE = "bf66706c6179657201677374726f6b65739f00171818387f20ffff"
        const val EMPTY_DRAWING_BEFORE = "bf66706c6179657201677374726f6b65739fffff"
    }
}
