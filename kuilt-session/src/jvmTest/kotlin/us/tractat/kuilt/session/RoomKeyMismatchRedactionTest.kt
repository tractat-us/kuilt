@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Instant

/**
 * A room key is a secret on some fabrics — on kuilt-nw it is the code the TLS pre-shared key is
 * derived from — so the room gate that refuses a joiner naming another room says only that the
 * rooms differ (#4122). Neither the host's key nor the joiner's target may reach the `Reject` the
 * joiner is sent, or any line the room logs, since `:kuilt-otel-logging` can carry a log off the
 * device.
 *
 * The log is read through a Logback [ListAppender] on every `us.tractat.kuilt` logger at DEBUG, so
 * this is a `jvmTest`; the gate itself is `commonMain`. The test counts the gate's own log line, so
 * a run in which the gate never logged cannot pass by finding no key in an empty list.
 */
class RoomKeyMismatchRedactionTest {
    private val hostRoomKey = "host-room-secret-7f3a91"
    private val joinerRoomKey = "joiner-room-secret-c04e2b"

    @Test
    fun aRoomMismatchRejectAndItsLogNameNeitherRoomKey() = runTest {
        val logged = capturingKuiltLogs {
            val loom = InMemoryLoom()
            val host = SeamRoomFactory(
                loom,
                backgroundScope,
                clock = { Instant.fromEpochMilliseconds(0L) },
                deviceKeyStore = fakeKeyStore(0),
                actAs = { ActAs.Device },
                deviceId = { "test-device" },
            ).host(
                Pattern("HostA", roomKey = hostRoomKey),
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
            )
            val joinerSeam = loom.join(InMemoryTag("Bob", roomKey = joinerRoomKey))
            joinerSeam.broadcast(AdmitMessage.encode(currentHello(displayName = "Bob", targetRoom = joinerRoomKey)))
            val reject = joinerSeam.incoming
                .mapNotNull { AdmitMessage.decode(it.toByteArray()) as? AdmitMessage.Reject }
                .first()
            joinerSeam.close()
            host.leave()
            reject
        }
        val (reject, lines) = logged
        assertAll(
            { assertEquals(RejectCode.RoomMismatch, reject.code, "the rig: the room gate refused the Hello") },
            { assertEquals("room-mismatch: the target is not this room's key", reject.reason, "the rig: the positive-mismatch gate, not the cannot-echo one") },
            { assertEquals(1, lines.count { "room-mismatch (the target is not this room's key)" in it }, "the rig: the gate logged its refusal once: $lines") },
            { assertFalse(hostRoomKey in reject.reason, "the Reject names the host's room key: ${reject.reason}") },
            { assertFalse(joinerRoomKey in reject.reason, "the Reject names the joiner's room key: ${reject.reason}") },
            { assertEquals(emptyList(), lines.filter { hostRoomKey in it || joinerRoomKey in it }, "lines naming a room key") },
        )
    }

    /** Runs [block] with every `us.tractat.kuilt` logger captured at DEBUG; answers its result and each line, throwable included. */
    private suspend fun <T> capturingKuiltLogs(block: suspend () -> T): Pair<T, List<String>> {
        val logger = LoggerFactory.getLogger("us.tractat.kuilt") as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val result = try {
            block()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
            logger.level = previousLevel
        }
        val lines = appender.list.map { event ->
            event.formattedMessage + event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) }.orEmpty()
        }
        return result to lines
    }
}
