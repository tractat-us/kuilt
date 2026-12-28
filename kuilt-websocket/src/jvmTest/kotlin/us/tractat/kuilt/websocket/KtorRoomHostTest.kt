package us.tractat.kuilt.websocket

import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.testing.testApplication
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.HelloUnexpectedPeerException
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.MembershipEvent
import us.tractat.kuilt.session.Principal
import us.tractat.kuilt.session.PrincipalAttested
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.closingAll
import us.tractat.kuilt.test.testCapability
import us.tractat.kuilt.test.withoutJobOrHandler
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tests for [KtorRoomHost]. Drives a Ktor [testApplication] server in-process,
 * mirrors the harness shape of [WebSocketSeamRoundTripTest].
 */
class KtorRoomHostTest {
    private val serverPath = "/ws/room-test"
    private val serverPeerId = PeerId("test-room-server")
    private val serverPattern = Pattern("test-room")

    @Test
    fun `accepted WS connection produces a Room with serverPeerId`() =
        testApplication {
            val host =
                KtorRoomHost(
                    application = application,
                    path = serverPath,
                    serverPeerId = serverPeerId,
                    pattern = serverPattern,
                    deviceKeyStore = InMemoryDeviceKeyStore(),
                    actAs = { ActAs.Device },
                    admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)),
                )
            val clientLoom = KtorClientLoom(createClient { install(ClientWebSockets) })
            val firstRoom = CompletableDeferred<Room>()

            coroutineScope {
                val hostJob = launch { host.start { room -> firstRoom.complete(room) } }
                val advertisement =
                    WebSocketAdvertisement(
                        url = "ws://localhost$serverPath",
                        serverPeerId = serverPeerId,
                        sessionName = "client",
                    )
                val clientLink = clientLoom.join(advertisement)
                val room = withTimeout(5_000) { firstRoom.await() }
                assertEquals(serverPeerId, room.selfId)
                clientLink.close(CloseReason.Normal)
                hostJob.cancel()
            }
        }

    @Test
    fun `verified principal from the call rides the accepted connection`() =
        testApplication {
            val loom =
                KtorServerLoom(
                    application = application,
                    path = serverPath,
                    selfPeerId = serverPeerId,
                    principalExtractor = { Principal("device-9") },
                )
            val clientLoom = KtorClientLoom(createClient { install(ClientWebSockets) })

            coroutineScope {
                val seamDeferred = async { loom.nextLink() }
                val advertisement =
                    WebSocketAdvertisement(
                        url = "ws://localhost$serverPath",
                        serverPeerId = serverPeerId,
                        sessionName = "client",
                    )
                val clientLink = clientLoom.join(advertisement)
                val seam = withTimeout(5_000) { seamDeferred.await() }
                assertIs<PrincipalAttested>(seam, "accepted seam must carry the verified principal")
                assertEquals(Principal("device-9"), seam.principal)
                clientLink.close(CloseReason.Normal)
            }
        }

    /**
     * The relay path's half of #3779: an extractor that suspends before it answers, as one checking
     * a signature does. It parks until the test has seen it entered with no seam handed out; its
     * answer must then be the accepted seam's principal. A loom that hands the seam out before the
     * answer, or without it, fails the principal check; an extractor that cannot suspend does not
     * compile.
     */
    @Test
    fun `principal from a suspending extractor rides the accepted connection`() =
        testApplication {
            val entered = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Principal>()
            val loom =
                KtorServerLoom(
                    application = application,
                    path = serverPath,
                    selfPeerId = serverPeerId,
                    principalExtractor = {
                        entered.complete(Unit)
                        answer.await()
                    },
                )
            val clientLoom = KtorClientLoom(createClient { install(ClientWebSockets) })

            coroutineScope {
                val seamDeferred = async { loom.nextLink() }
                val advertisement =
                    WebSocketAdvertisement(
                        url = "ws://localhost$serverPath",
                        serverPeerId = serverPeerId,
                        sessionName = "client",
                    )
                val clientLink = async { clientLoom.join(advertisement) }
                withTimeout(5_000) { entered.await() }
                assertFalse(seamDeferred.isCompleted, "rig: no seam is handed out while the extractor is suspended")

                answer.complete(Principal("device-9"))
                val seam = withTimeout(5_000) { seamDeferred.await() }
                assertEquals(Principal("device-9"), (seam as? PrincipalAttested)?.principal)
                clientLink.await().close(CloseReason.Normal)
            }
        }

    /**
     * A host made to act as a persona hosts every room it accepts as that persona: a client told
     * [KtorRoomHost.advertisedPeerId] is admitted, and sees the persona's key, and not the key in the
     * host's device store.
     */
    @OptIn(us.tractat.kuilt.identity.IdentityInternalApi::class)
    @Test
    fun `a host acting as a persona hosts as its key`() =
        testApplication {
            val hostStore = InMemoryDeviceKeyStore()
            val personas = PersonaStore.open(InMemoryDurableStore(), hostStore, hostStore.keyScheme)
            val persona = ActAs.Persona(personas.mint(Random(7)), personas)
            val host = KtorRoomHost(
                application = application,
                path = serverPath,
                serverPeerId = serverPeerId,
                pattern = serverPattern,
                deviceKeyStore = hostStore,
                actAs = { persona },
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)),
            )
            val advertised = host.advertisedPeerId(persona)
            val clientLoom = KtorClientLoom(createClient { install(ClientWebSockets) })
            val advertisement = WebSocketAdvertisement(url = "ws://localhost$serverPath", serverPeerId = advertised, sessionName = "client")

            val clientScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            closingAll(clientScope) { coroutineScope {
                val hostJob = launch { host.start { awaitCancellation() } }
                val joined = withTimeout(10_000) {
                    SeamRoomFactory.systemClock(clientLoom, clientScope, InMemoryDeviceKeyStore(), actAs = { ActAs.Device }, deviceId = { "client-device" })
                        .join(advertisement)
                }
                val outcome = admissionOutcome(joined)
                val hostSeen = joined.roster.value.singleOrNull()?.key
                val hostDeviceKey = hostStore.deviceKey().id
                assertAll(
                    { assertTrue(advertised.value.startsWith("kp-"), "rig: the advertised id is the persona's derived one, got $advertised") },
                    { assertNotEquals(hostDeviceKey, persona.persona.key.id, "rig: the persona's key is not the host's device key") },
                    { assertEquals(Admitted, outcome, "a client told the advertised id is admitted") },
                    { assertEquals(persona.persona.key.id, hostSeen, "the client sees the host's persona key") },
                )
                joined.leave()
                clientScope.cancel()
                hostJob.cancel()
            } }
        }

    /**
     * The control for the test above: a client told the host's `serverPeerId` refuses a host that greets it by
     * its persona's derived id, so the advertisement must carry [KtorRoomHost.advertisedPeerId].
     */
    @OptIn(us.tractat.kuilt.identity.IdentityInternalApi::class)
    @Test
    fun `a client told serverPeerId of a persona host is refused`() =
        testApplication {
            val hostStore = InMemoryDeviceKeyStore()
            val personas = PersonaStore.open(InMemoryDurableStore(), hostStore, hostStore.keyScheme)
            val persona = ActAs.Persona(personas.mint(Random(7)), personas)
            val host = KtorRoomHost(
                application = application,
                path = serverPath,
                serverPeerId = serverPeerId,
                pattern = serverPattern,
                deviceKeyStore = hostStore,
                actAs = { persona },
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)),
            )
            val clientLoom = KtorClientLoom(createClient { install(ClientWebSockets) })
            val advertisement = WebSocketAdvertisement(url = "ws://localhost$serverPath", serverPeerId = serverPeerId, sessionName = "client")

            val clientScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            closingAll(clientScope) { coroutineScope {
                val hostJob = launch { host.start { awaitCancellation() } }
                val refused = assertFailsWith<HelloUnexpectedPeerException> {
                    withTimeout(10_000) {
                        SeamRoomFactory.systemClock(clientLoom, clientScope, InMemoryDeviceKeyStore(), actAs = { ActAs.Device }, deviceId = { "client-device" })
                            .join(advertisement)
                    }
                }
                assertAll(
                    { assertEquals(serverPeerId, refused.expected, "the id it was told") },
                    { assertEquals(host.advertisedPeerId(persona), refused.received, "the id the host presents") },
                )
                clientScope.cancel()
                hostJob.cancel()
            } }
        }

    /** A host acting as the device presents, and so advertises, the `serverPeerId` it was built with. */
    @Test
    fun `a device host advertises serverPeerId`() =
        testApplication {
            val host = KtorRoomHost(application, serverPath, serverPeerId, serverPattern, InMemoryDeviceKeyStore(), actAs = { ActAs.Device }, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))
            assertEquals(serverPeerId, host.advertisedPeerId(ActAs.Device))
        }

    /**
     * Whether [joined] was admitted ([Admitted]), or how its admission failed, whichever comes first. A
     * refusal is a value here rather than a timeout, so the control above reds on the reason it
     * names.
     */
    private suspend fun admissionOutcome(joined: Room): Any =
        withTimeout(10_000) {
            merge(
                joined.roster.filter { it.isNotEmpty() }.map { Admitted },
                joined.events.filterIsInstance<MembershipEvent.AdmissionFailed>().map { it.reason },
            ).first()
        }

    private data object Admitted

    @Test
    fun `start a second time on same host throws IllegalStateException`() =
        testApplication {
            val host = KtorRoomHost(application, serverPath, serverPeerId, serverPattern, InMemoryDeviceKeyStore(), actAs = { ActAs.Device }, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))
            coroutineScope {
                val job = launch { host.start { awaitCancellation() } }
                // Yield twice so the launched coroutine reaches `withLock`.
                yield()
                yield()
                val ex = runCatchingCancellable { host.start { } }.exceptionOrNull()
                assertNotNull(ex, "second start() must throw")
                assertTrue(
                    ex is IllegalStateException,
                    "expected IllegalStateException, got ${ex::class.simpleName}: ${ex.message}",
                )
                job.cancel()
            }
        }

    @Test
    fun `accept loop tears down cleanly when scope is cancelled`() =
        testApplication {
            val host = KtorRoomHost(application, serverPath, serverPeerId, serverPattern, InMemoryDeviceKeyStore(), actAs = { ActAs.Device }, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))
            coroutineScope {
                val job = launch { host.start { awaitCancellation() } }
                yield()
                job.cancel()
                // Job must complete promptly; if it hangs, the loop is stuck.
                withTimeout(2_000) { job.join() }
            }
        }

    /**
     * #449 regression guard: a non-cancellation error from the accept loop must
     * propagate out of [KtorRoomHost.start], not be swallowed or cause a silent
     * return.
     *
     * Uses the internal constructor to inject a `nextClient` that always throws. With the pre-fix `break` behaviour, [start]
     * would return normally (silently swallowing the error). With the fix (`throw e`),
     * it rethrows — this test is RED against a hypothetical revert to `break` and
     * GREEN with the current `throw e` production code.
     */
    @Test
    fun `accept loop non-cancellation error propagates out of start`() =
        aFailureOfTheHostPropagatesOutOfStart { error -> OnlyClient(FailingLoom(error), accepting = { throw error }) }

    /** A room that cannot be made, though its client is a good one. It fails in that client's own coroutine. */
    @Test
    fun `a room that cannot be made propagates out of start`() =
        aFailureOfTheHostPropagatesOutOfStart { error -> OnlyClient(FailingLoom(error)) }

    private fun aFailureOfTheHostPropagatesOutOfStart(clients: (Throwable) -> OnlyClient) =
        runBlocking {
            val error = IllegalStateException("loom accept failed")
            val host = KtorRoomHost(
                path = serverPath,
                serverPeerId = serverPeerId,
                pattern = serverPattern,
                deviceKeyStore = InMemoryDeviceKeyStore(),
                actAs = { ActAs.Device },
                loom = FailingLoom(error),
                nextClient = clients(error)::next,
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)),
            )
            val result = runCatchingCancellable {
                coroutineScope {
                    host.start { awaitCancellation() }
                }
            }
            val thrown = result.exceptionOrNull()
            assertIs<IllegalStateException>(
                thrown,
                "start() must rethrow the accept-loop failure, not return normally",
            )
            assertEquals(error.message, thrown.message)
        }

    /**
     * Cancelling the accept scope must still leave every room already handed to `onRoom` — the leave
     * is *not* optional cleanup.
     *
     * Scope cancellation is this host's whole documented shutdown ([KtorRoomHost.close] is a no-op and
     * says so), and it also arrives on the accept-failure path, where a rethrow out of the loop fails
     * the enclosing `coroutineScope` and cancels every sibling room handler. Either way the per-room
     * `launch` is cancelled while `onRoom` is suspended, so its `finally` runs on an
     * already-cancelled coroutine. [Room.leave] is a suspending call into the transport, so unshielded
     * it throws at that suspension point and the leave never completes: `seam.close` is never reached
     * and the room silently vanishes off the fabric rather than departing, leaving peers to time it
     * out as a transport drop (#2286).
     *
     * **`onRoom` must stay suspended, and the seam's `close` must suspend — or this test is vacuous.**
     * The two other exits from that `try` — `onRoom` returning normally, and `onRoom` throwing a
     * non-cancellation failure into the swallowing `catch` — both reach the `finally` *uncancelled*,
     * where even an unshielded leave works fine. Hence `awaitCancellation()` inside `onRoom`. And the
     * throw comes from the transport's own suspension inside `close`, not from [Room.leave] itself
     * (its `Mutex.withLock` fast path never checks cancellation), so a `FakeSeam` alone — whose
     * `close` never suspends — is green with or without the shield. [SuspendingCloseSeam] supplies the
     * suspension every real transport has: a WebSocket close handshake here, an
     * `NwConnection` cancel.
     */
    @Test
    fun `cancelling the accept scope still leaves a room already handed to onRoom`() =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val seam = SuspendingCloseSeam(FakeSeam(selfId = serverPeerId))
            val loom = PreparedSeamLoom(seam)
            val host = KtorRoomHost(
                path = serverPath,
                serverPeerId = serverPeerId,
                pattern = serverPattern,
                deviceKeyStore = InMemoryDeviceKeyStore(),
                actAs = { ActAs.Device },
                loom = loom,
                nextClient = OnlyClient(loom)::next,
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)),
            )
            val accepted = CompletableDeferred<Unit>()

            val hostJob = backgroundScope.launch {
                host.start {
                    accepted.complete(Unit)
                    awaitCancellation()
                }
            }
            accepted.await()

            hostJob.cancelAndJoin()

            assertEquals(
                listOf(CloseReason.Normal),
                seam.closes,
                "leave(Normal) must run to completion on the way out of a cancelled accept loop",
            )
        }

    /** An app that has run out of memory, say, is not well enough to serve the next client. */
    @Test
    fun `an Error from onRoom ends the host and its room is left`() =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val seams = twoSeams()
            val host = hostOf(seams)
            val served = mutableListOf<Room>()
            val hosting = async {
                runCatchingCancellable {
                    host.start { room ->
                        served += room
                        throw AppBroke()
                    }
                }.exceptionOrNull()
            }
            val ended = withTimeoutOrNull(5.seconds) { hosting.await() }
            hosting.cancel()
            assertAll(
                { assertIs<AppBroke>(ended, "start goes on without a word") },
                { assertEquals(listOf(CloseReason.Normal), seams.first().closes, "its room is left") },
                { assertEquals(1, served.size, "rooms served") },
            )
        }

    /** One room's failure is that room's. */
    @Test
    fun `an Exception from onRoom leaves its room and the host takes the next client`() =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val seams = twoSeams()
            val host = hostOf(seams)
            val served = Channel<Room>(Channel.UNLIMITED)
            val hosting = backgroundScope.launch {
                host.start { room ->
                    served.send(room)
                    error("this room only")
                }
            }
            repeat(2) { served.receive() }
            testScheduler.runCurrent()
            assertAll(
                { assertEquals(seams.map { listOf(CloseReason.Normal) }, seams.map { it.closes }, "each room is left") },
                { assertTrue(hosting.isActive, "the host still serves") },
            )
        }

    private class AppBroke : Error("the app is broken")

    private fun twoSeams() = List(2) { SuspendingCloseSeam(FakeSeam(selfId = serverPeerId)) }

    /** A host that is given a client for each of [seams], and then no other. */
    private fun hostOf(seams: List<Seam>): KtorRoomHost {
        val clients = seams.map { PreparedSeamLoom(it) }
        val coming = clients.iterator()
        return KtorRoomHost(
            path = serverPath,
            serverPeerId = serverPeerId,
            pattern = serverPattern,
            deviceKeyStore = InMemoryDeviceKeyStore(),
            actAs = { ActAs.Device },
            loom = clients.first(),
            nextClient = {
                // Each client's own coroutine runs before the next client comes.
                yield()
                if (coming.hasNext()) coming.next() else awaitCancellation()
            },
            admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)),
        )
    }
}

/** Test stub: always throws [error] from [Loom.weave], simulating an accept-loop failure. */
private class FailingLoom(private val error: Throwable) : ClientLoom {
    override fun capability(): TransportCapability = testCapability()

    override suspend fun weave(rendezvous: Rendezvous): Seam = throw error

    override fun letGo() = Unit
}

/** A client whose [Seam] is prepared. */
private class PreparedSeamLoom(private val seam: Seam) : ClientLoom {
    override fun capability(): TransportCapability = testCapability()

    override suspend fun weave(rendezvous: Rendezvous): Seam = seam

    override fun letGo() = Unit
}

/**
 * A server with one [client], and then no other.
 *
 * The suspend-forever second [next] is what a real accept does between connections, and it is load
 * bearing here: [KtorRoomHost.start]'s accept loop is a `while (true)`, so one that kept returning
 * clients would spin it, and no client's own coroutine would ever run on the one thread of a test.
 */
private class OnlyClient(private val client: ClientLoom, private val accepting: () -> Unit = {}) {
    private var handedOut = false

    suspend fun next(): ClientLoom {
        accepting()
        if (handedOut) awaitCancellation()
        handedOut = true
        return client
    }
}

/**
 * A [Seam] whose `close` suspends *before* it takes effect, and records the reasons it completed for.
 *
 * The suspension stands in for the round trip a real transport's close performs, and it is the only
 * thing that makes an unshielded teardown observable — the recording happens after it, so a `close`
 * that throws at that suspension point records nothing.
 */
private class SuspendingCloseSeam(private val delegate: FakeSeam) : Seam by delegate {
    private val _closes = mutableListOf<CloseReason>()

    /** Reasons for which `close` ran to completion, in call order. */
    val closes: List<CloseReason> get() = _closes.toList()

    override suspend fun close(reason: CloseReason) {
        yield()
        _closes += reason
        delegate.close(reason)
    }
}
