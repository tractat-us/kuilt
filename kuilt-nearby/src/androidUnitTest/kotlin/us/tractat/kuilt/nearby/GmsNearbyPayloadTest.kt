package us.tractat.kuilt.nearby

import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.PayloadTransferUpdate.Status
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import us.tractat.kuilt.test.assertAll
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the Play services client gives and takes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [ReadyGoogleApiAvailability::class])
class GmsNearbyPayloadTest {

    /** The client has a limit of its own, which has changed between versions. A larger payload would not go out. */
    @Test
    fun thisVersionTakesOurLargestPayload() = assertAll(
        { assertTrue(MAX_PAYLOAD_BYTES <= ConnectionsClient.MAX_BYTES_DATA_SIZE, "it takes ${ConnectionsClient.MAX_BYTES_DATA_SIZE}") },
        { assertEquals(32_768, MAX_PAYLOAD_BYTES, "what every version takes. The far end may have an older one") },
    )

    /** The callback runs on the main thread and does not wait. 64 payloads used to be all that a slow reader could be behind (#4657). */
    @Test
    fun noPayloadIsLostWhenTheReaderIsFarBehind() = runTest {
        val api = GmsNearbyApi(RuntimeEnvironment.getApplication(), backgroundScope)
        val gate = CompletableDeferred<Unit>()
        val reading = async(start = CoroutineStart.UNDISPATCHED) {
            api.payloadReceived.onEach { gate.await() }.take(COUNT).toList().map { it.bytes.decodeToString().toInt() }
        }

        repeat(COUNT) { api.payloadCallback.onPayloadReceived("ep", Payload.fromBytes("$it".encodeToByteArray())) }
        gate.complete(Unit)

        assertEquals(List(COUNT) { it }, reading.await())
        api.close()
    }

    /** `sendPayload` says only that the client has taken it. */
    @Test
    fun aPayloadThatDidNotArriveIsTold() = runTest {
        val api = GmsNearbyApi(RuntimeEnvironment.getApplication(), backgroundScope)
        val told = async(start = CoroutineStart.UNDISPATCHED) { api.payloadLost.take(2).toList() }

        for (status in listOf(Status.IN_PROGRESS, Status.SUCCESS, Status.FAILURE, Status.CANCELED)) {
            api.payloadCallback.onPayloadTransferUpdate("ep", PayloadTransferUpdate.Builder().setPayloadId(7).setStatus(status).build())
        }

        assertEquals(listOf(PayloadLost("ep", "failure of payload 7"), PayloadLost("ep", "cancel of payload 7")), told.await())
        api.close()
    }

    private companion object {
        const val COUNT = 1_000
    }
}
