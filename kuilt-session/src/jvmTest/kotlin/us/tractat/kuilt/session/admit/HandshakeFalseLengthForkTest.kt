package us.tractat.kuilt.session.admit

import org.junit.Test
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A handshake frame that states two billion items does not end the process that reads it.
 *
 * A room reads a proof from a peer it has not admitted, and a welcome from a host it has not checked. `decode` answers
 * `null` for a malformed frame and for an `OutOfMemoryError` alike, so no assertion in this process tells the two apart. A child JVM does: it runs with
 * `-XX:+ExitOnOutOfMemoryError`, which ends it at the failed allocation, before any catch.
 */
class HandshakeFalseLengthForkTest {
    @Test
    fun aFrameClaimingTwoBillionItemsLeavesTheProcessRunning() = assertAll(
        *frames.keys.map { name -> { assertSurvives(name) } }.toTypedArray(),
    )

    private fun assertSurvives(name: String) {
        val child = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path,
            "-Xmx64m", "-XX:+ExitOnOutOfMemoryError",
            // ALLOW-selfSkipGate: the child's classpath, not a gate.
            "-cp", System.getProperty("java.class.path"),
            "us.tractat.kuilt.session.admit.HandshakeFalseLengthForkTestKt", name,
        ).redirectErrorStream(true).start()
        val output = child.inputStream.bufferedReader().readText()
        assertTrue(child.waitFor(30, TimeUnit.SECONDS), "$name: the child did not exit")
        assertEquals(0, child.exitValue(), "$name: $output")
        assertTrue("decoded to null" in output, "$name: the child never got past the decode: $output")
    }
}

/** `[<type>, {<list>: <an array that states 2^31 - 1 items>}]` behind the admit prefix. */
private fun claimingTwoBillion(type: String, list: String): ByteArray =
    byteArrayOf(AdmitMessage.PREFIX_BYTE, 0x82.toByte()) + text(type) + byteArrayOf(0xA1.toByte()) + text(list) +
        byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)

private fun text(value: String): ByteArray = byteArrayOf((0x60 + value.length).toByte()) + value.encodeToByteArray()

private val frames: Map<String, () -> Any?> = mapOf(
    "proof-grants" to { AdmitMessage.decode(claimingTwoBillion("proof", "grants")) },
    "proof-persona-statements" to
        { AdmitMessage.decode(claimingTwoBillion("proof", "personaStatements")) },
    "welcome-host-persona-statements" to
        { AdmitMessage.decode(claimingTwoBillion("welcome", "hostPersonaStatements")) },
)

/** The child: decodes the frame named by its one argument, and says what came of it. */
internal fun main(args: Array<String>) {
    println("decoded to ${frames.getValue(args.single())()}")
}
