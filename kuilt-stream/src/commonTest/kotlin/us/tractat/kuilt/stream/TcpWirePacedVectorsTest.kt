package us.tractat.kuilt.stream

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkNotOpenedException
import us.tractat.kuilt.core.fabric.greeted
import us.tractat.kuilt.core.fabric.handshaking
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

// not wire vectors: they are in TcpWireV1Vectors.kt and TcpWireV1PacedVectors.kt

/**
 * The drift guard for a paced TCP link (`docs/tcp-wire.md`, section 8). It checks kuilt against
 * `kuilt-stream/wire/tcp-wire-v1-paced.vectors.json`, whose hex was written by hand from that page, as
 * [TcpWireVectorsTest] does for the rest of the wire.
 */
class TcpWirePacedVectorsTest {
    private val vectors: JsonObject = Json.parseToJsonElement(TCP_WIRE_V1_PACED_VECTORS).jsonObject

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
    private fun JsonObject.num(key: String): Int = getValue(key).jsonPrimitive.int
    private fun JsonObject.arr(key: String): JsonArray = getValue(key).jsonArray
    private fun section(key: String): List<JsonObject> =
        vectors.arr(key).map { it.jsonObject }.also { assertTrue(it.isNotEmpty(), "no $key vectors") }

    /** The far end of a TCP link, played a frame at a time. Every byte goes through the real [framed]. */
    private class FarEnd(private val conn: Connection = framed(Buffer(), Buffer())) : Connection by conn {
        private val said = Channel<String>(Channel.UNLIMITED)
        private val heard = Channel<ByteArray>(Channel.UNLIMITED)

        override suspend fun send(frame: ByteArray) {
            val wire = Buffer()
            framed(source = Buffer(), sink = wire).send(frame)
            heard.send(wire.readByteArray())
        }

        override val incoming: Flow<ByteArray> = said.consumeAsFlow().map { framed(bufferOf(it), Buffer()).incoming.single() }

        fun says(frame: String) = check(said.trySend(frame).isSuccess)
        fun leaves() = said.close()
        suspend fun hears(): ByteArray = heard.receive()
    }

    private suspend fun TestScope.open(conn: Connection, selfId: String): Seam =
        greeted(conn, PeerId(selfId), StandardTestDispatcher(testScheduler), roles = emptySet())

    /** An end that asks for nothing. */
    private suspend fun TestScope.openUnpaced(conn: Connection, selfId: String): Seam =
        handshaking(conn, PeerId(selfId), StandardTestDispatcher(testScheduler))

    /**
     * Each side of each exchange in turn is a real seam, and the other is played by hand from the vectors. What the
     * seam writes has to be its half, byte for byte and in this order, and it has to receive the other side's messages.
     */
    @Test
    fun anExchangeReadsAsTheVectorsSayFromBothSides(): TestResult = runTest {
        section("exchanges").forEach { exchange ->
            listOf("a" to "b", "b" to "a").forEach { (self, other) ->
                val steps = exchange.arr("steps").map { it.jsonObject }
                val name = "${exchange.str("name")}, ${exchange.str(self)}'s side"
                val far = FarEnd()
                lateinit var seam: Seam
                val asks = steps.first { it.str("from") == self }.str("frame").drop(18).startsWith(vectors.str("flag"))
                val opening = launch {
                    seam = if (asks) open(far, exchange.str(self)) else openUnpaced(far, exchange.str(self))
                }
                val received = mutableListOf<String>()
                steps.forEach { step ->
                    if (step.str("from") == other) {
                        far.says(step.str("frame"))
                        step["message"]?.let { sent ->
                            opening.join()
                            received += seam.incoming.first().toByteArray().toHexString()
                            assertEquals(sent.jsonPrimitive.content, received.last(), name)
                        }
                    } else {
                        step["message"]?.let {
                            opening.join()
                            seam.broadcast(it.jsonPrimitive.content.hexToByteArray())
                        }
                        assertEquals(step.str("frame"), far.hears().toHexString(), "$name: ${step.str("is")}")
                    }
                }
                assertEquals(setOf(PeerId(exchange.str(other)), PeerId(exchange.str(self))), seam.peers.value, name)
                seam.close()
            }
        }
    }

    /** The `Open` in the exchange is what the layout table composes, so the two halves of the fixture agree. */
    @Test
    fun theOpenFollowsTheFixtureLayout() {
        val composed = Buffer()
        section("openLayout").forEach { field ->
            when (val name = field.str("field")) {
                "type" -> composed.write(field.str("value").hexToByteArray())
                else -> composed.writeInt(vectors.num(name))
            }
        }
        val opens = section("exchanges").flatMap { it.arr("steps") }.map { it.jsonObject }.filter { it.str("is") == "Open" }
        assertEquals(2, opens.size)
        val body = composed.readByteArray()
        opens.forEach { assertEquals("00000009" + body.toHexString(), it.str("frame")) }
    }

    @Test
    fun aLargeMessageIsCutWhereTheVectorsSayAndPutTogetherAgain(): TestResult = runTest {
        section("pieces").forEach { v ->
            val name = v.str("name")
            val fill = v.str("fill")
            val message = ByteArray(v.num("size")) { fill.hexToByteArray().single() }
            val frames = v.arr("frames").map { it.jsonObject }.map { it.str("head") + fill.repeat(it.num("payload")) }

            val reader = FarEnd().also { it.greets(v["largestMessage"]?.jsonPrimitive?.int) }
            val sender = open(reader, "alice").also { it.broadcast(message) }
            repeat(2) { reader.hears() }
            val sent = frames.map { reader.hears().toHexString() }

            val writer = FarEnd().also { it.greets() }
            frames.forEach(writer::says)
            val receiver = open(writer, "alice")
            val got = receiver.incoming.first().toByteArray()
            assertAll(
                { assertTrue(frames == sent, "$name: cut into ${sent.map { it.length / 2 }}") },
                { assertTrue(message.contentEquals(got), "$name: put together to ${got.size} bytes") },
            )
            sender.close()
            receiver.close()
        }
    }

    /** Bob's Hello and `Open`, which ends with the [largestMessage] he takes. */
    private fun FarEnd.greets(largestMessage: Int? = null) {
        val (hello, open) = section("exchanges").first().arr("steps").map { it.jsonObject }.filter { it.str("from") == "b" }
        says(hello.str("frame"))
        says(if (largestMessage == null) open.str("frame") else open.str("frame").dropLast(8) + largestMessage.toHexString())
    }

    @Test
    fun aStreamEndsAsTheVectorsSay(): TestResult = runTest {
        val streams = section("streams")
        assertEquals(setOf("clean-close", "truncated-message", "refused"), streams.map { it.str("end") }.toSet())
        streams.forEach { v ->
            val name = v.str("name")
            val seam = open(framed(bufferOf(vectors.str("farGreeting") + v.str("bytes")), Buffer()), "alice")
            val received = seam.incoming.toList().map { it.toByteArray().toHexString() }
            assertEquals(v.arr("messages").map { it.jsonPrimitive.content }, received, name)
            val reason = assertIs<SeamState.Torn>(seam.state.first { it is SeamState.Torn }, name).reason
            when (v.str("end")) {
                "clean-close" -> assertEquals(CloseReason.RemoteRequested, reason, name)
                else -> assertIs<CloseReason.Error>(reason, name)
            }
        }
    }

    @Test
    fun aBadOpenIsRefused(): TestResult = runTest {
        section("openRefusals").forEach { v ->
            val name = v.str("name")
            val far = FarEnd()
            far.says(section("exchanges").first().arr("steps").map { it.jsonObject }.first { it.str("from") == "b" }.str("frame"))
            val body = v.str("body")
            far.says((body.length / 2).toHexString() + body)
            assertFailsWith<LinkNotOpenedException>(name) { open(far, "alice") }
        }
    }
}

private fun bufferOf(hex: String): Buffer = Buffer().apply { write(hex.hexToByteArray()) }
