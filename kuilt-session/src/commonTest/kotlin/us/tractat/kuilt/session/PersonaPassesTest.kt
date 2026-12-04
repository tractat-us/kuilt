@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class) // runCurrent

package us.tractat.kuilt.session

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

/**
 * A device keeps its own passes and each persona's side by side in one store (personas Task 3.9),
 * so a room must pick the ones it presents by who it acts as ([ActAs]): a persona room presents only
 * that persona's passes, and a device room only the device's. Presented together, two of them would
 * tell the host the device and the persona, or two personas, are one.
 */
class PersonaPassesTest {
    private val bob = PeerId("bob")

    /**
     * Bob's store holds this host's passes to his device key, to his work persona's key, to the work
     * persona itself and to his home persona, and another host's pass to the work persona. Each join
     * presents the passes naming who that room acts as, and only this host's.
     */
    @Test
    fun passesFromOffersAPersonaPassOnlyToThatPersonasKeys() = runTest {
        val store = fakeKeyStore(1, virtualTimeClock())
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val work = personas.mint(Random(1))
        val home = personas.mint(Random(2))
        val device = store.deviceKey().id
        val held = listOf(
            pass(GrantSubject.Key(device)),
            pass(GrantSubject.Key(work.key.id)),
            pass(GrantSubject.Persona(work.id)),
            pass(GrantSubject.Persona(home.id)),
            pass(GrantSubject.Persona(work.id), issuer = ANOTHER_HOST),
        ).onEach { store.keepGrant(it) }
        val heldNow = store.grants().toSet()

        val asDevice = presentedJoining(store, ActAs.Device)
        val asWork = presentedJoining(store, ActAs.Persona(work, personas))
        val asHome = presentedJoining(store, ActAs.Persona(home, personas))
        val thisHost = GrantAuthority.Key(fakeDeviceKey(HOST_DEVICE).id)

        assertAll(
            { assertEquals(held.toSet(), heldNow, "rig: Bob's store holds all five passes at once") },
            { assertEquals(setOf(thisHost to GrantSubject.Key(device)), asDevice, "as the device: the device's pass alone") },
            {
                assertEquals(
                    setOf(thisHost to GrantSubject.Key(work.key.id), thisHost to GrantSubject.Persona(work.id)),
                    asWork,
                    "as the work persona: its key's pass and its own, from this host only",
                )
            },
            { assertEquals(setOf(thisHost to GrantSubject.Persona(home.id)), asHome, "as the home persona: its pass alone") },
        )
    }

    /**
     * A room acting as a persona keeps the pass its host hands it, beside the device's own from the
     * same host: the store keeps one per issuer, scope and subject. Both joins go to one room of one
     * host, so before 3.9 the second pass took the first's place, or was not kept at all. Since
     * personas Task 5.5 the persona room's pass names the persona itself, so any device of it can
     * come back on it.
     */
    @Test
    fun personaRoomKeepsItsPassBesideTheDevicesOwn() = runTest {
        val store = fakeKeyStore(41, virtualTimeClock())
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val work = personas.mint(Random(1))
        val device = store.deviceKey().id

        joinAndLeave(store, ActAs.Device)
        val afterDevice = store.grants().map { it.subject }.toSet()
        joinAndLeave(store, ActAs.Persona(work, personas))
        val afterPersona = store.grants().map { it.subject }.toSet()

        assertAll(
            { assertEquals(setOf<GrantSubject>(GrantSubject.Key(device)), afterDevice, "rig: the host handed the device a pass, which it kept") },
            {
                assertEquals(
                    setOf<GrantSubject>(GrantSubject.Key(device), GrantSubject.Persona(work.id)),
                    afterPersona,
                    "the persona room keeps its pass to the persona, and the device's stays",
                )
            },
        )
    }

    /** What Bob's first Proof presents when he joins this host acting as [actAs]: each pass's issuer and subject. */
    private suspend fun TestScope.presentedJoining(store: DeviceKeyStore, actAs: ActAs): Set<Pair<GrantAuthority, GrantSubject>> {
        val board = Switchboard(setOf(KEY_SEAT_HOST, bob))
        val host = boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host)
        val joined = boardRoom(board, bob, store, SessionRole.Joiner, actAs = actAs)
        testScheduler.runCurrent()
        val proof = board.sent(from = bob, to = KEY_SEAT_HOST).filterIsInstance<AdmitMessage.Proof>().first()
        joined.leave()
        host.leave()
        return proof.grants.map { wire -> checkNotNull(Grant.decode(wire)).let { it.issuer to it.subject } }.toSet()
    }

    /** Bob joins this host's room acting as [actAs], is admitted, and leaves once his pass has had time to land. */
    private suspend fun TestScope.joinAndLeave(store: DeviceKeyStore, actAs: ActAs) {
        val board = Switchboard(setOf(KEY_SEAT_HOST, bob))
        val host = boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host)
        val joined = boardRoom(board, bob, store, SessionRole.Joiner, actAs = actAs)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()
        joined.leave()
        host.leave()
    }

    /** This host's pass ([issuer]'s, when given) to [subject], good in this room for an hour from now. */
    private suspend fun TestScope.pass(subject: GrantSubject, issuer: Int = HOST_DEVICE): Grant {
        val signer = fakeDeviceKey(issuer)
        val now = testScheduler.currentTime
        return Grant.issue(signer, GrantAuthority.Key(signer.id), subject, GrantScope.Room(KEY_SEAT_ROOM.value), now, now + 1.hours.inWholeMilliseconds)
    }

    private companion object {
        const val ANOTHER_HOST = 7
    }
}
