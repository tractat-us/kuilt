package us.tractat.kuilt.nw

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real Network.framework sockets on loopback, which no virtual clock can drive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.conformance.CancelledCallerFixture
import us.tractat.kuilt.conformance.ConnectionSendConformanceSuite
import us.tractat.kuilt.conformance.StalledLinkFixture
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.test.RealThreadTestScope
import kotlin.test.AfterTest
import kotlin.time.Duration.Companion.seconds

/** [ConnectionSendConformanceSuite] over [RealNwApi], with a real TLS-PSK link on `127.0.0.1`. */
abstract class RealNwConnectionSendConformanceRig : ConnectionSendConformanceSuite() {
    private val rendezvous = NwLoopbackRendezvous()
    private val reading = RealThreadTestScope(Dispatchers.Default)
    internal val host = api(dial = false)
    internal val sender = api(dial = true)

    private fun api(dial: Boolean) = RealNwApi(NwPsk.derive("room", SERVICE_TYPE), NwLoopbackConfig(dial, rendezvous))

    @AfterTest
    fun tearDown() = runBlocking {
        listOf(host, sender).forEach { api ->
            api.connectionStates.value.keys.forEach { api.disconnect(it) }
            api.stopListening()
            api.stopBrowsing()
            api.cancelPathMonitor()
        }
        reading.close()
    }

    /** The sender's end of an open link. The sender reads, as a mesh does, or it would not hear that the host has closed. Nothing collects the host's `bytesReceived`, and so it stops reading its socket. */
    internal suspend fun link(): NwConnection = onRealTime {
        host.startListening("host", SERVICE_TYPE)
        reading.launch { sender.bytesReceived.collect { } }
        sender.startBrowsing(SERVICE_TYPE)
        sender.connect(NwEndpoint(id = "loopback-peer", serviceName = "loopback-peer"))
        host.viable()
        NwConnection(sender.viable(), sender, sender.connectionStates)
    }

    internal suspend fun NwApi.viable(): NwConnectionId =
        connectionStates.first { states -> states.values.any { it is NwConnState.Viable } }.entries.first { it.value is NwConnState.Viable }.key

    internal suspend fun <T> onRealTime(body: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(CEILING) { body() } }

    override suspend fun stalledLink(): StalledLinkFixture = StalledLinkFixture.Waits(link())

    override fun cancelledCaller(): CancelledCallerFixture = REFUSED_AT_ONCE

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
        val CEILING = 20.seconds
    }
}

class RealNwLocalCloseSendConformanceTest : RealNwConnectionSendConformanceRig() {
    override suspend fun deadLink(): Connection = link().also { it.close() }
}

class RealNwRemoteCloseSendConformanceTest : RealNwConnectionSendConformanceRig() {
    override suspend fun deadLink(): Connection = link().also { link ->
        onRealTime {
            host.disconnect(host.viable())
            sender.connectionStates.first { it[link.id] is NwConnState.Closed }
        }
    }
}
