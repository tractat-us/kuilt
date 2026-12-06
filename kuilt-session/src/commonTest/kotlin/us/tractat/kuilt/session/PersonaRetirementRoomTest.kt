@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class) // runCurrent

package us.tractat.kuilt.session

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.Retirement
import us.tractat.kuilt.identity.RetirementOutcome
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Retirement end to end through real rooms (personas Task 8.2): a phone retires its persona with
 * [PersonaStore.retire], offline, and the laptop it endorsed, which never hears, comes back to a host
 * on the pass it was given. A host that heard the retirement refuses it; a host that never did still
 * lets it in. That second arm is the honest seam the spec names (§ *What this protects against*),
 * and why [RetirementOutcome.Retired.hostsToTell] exists.
 *
 * Both the phone and the laptop are admitted as the persona first, so each holds this host's pass and
 * the host's cache holds the persona. The phone hears the retirement to the host by joining again as
 * the retired persona, which it still holds: the host refuses it and keeps the retirement.
 */
class PersonaRetirementRoomTest {
    private val phone = PeerId("phone")
    private val phoneAgain = PeerId("phone-again")
    private val laptop = PeerId("laptop")
    private val laptopAgain = PeerId("laptop-again")

    /**
     * The phone retires the persona, names this host among the hosts to tell, and tells it by joining
     * again as the persona. The host refuses that room and keeps the retirement, and then refuses the
     * laptop coming back on its pass, whose own statements say nothing of a retirement.
     */
    @Test
    fun retiredPersonaIsRefusedByAHostThatHeardIt() = runTest {
        val f = admittedPhoneAndLaptop()

        val outcome = assertIs<RetirementOutcome.Retired>(f.phoneStore.retire(f.onPhone.id, f.onPhone.key))
        val phoneBack = f.join(phoneAgain, f.phoneKeys, f.onPhone, f.phoneStore)
        val cachedRetired = f.cache.isRetired(f.onPhone.id)
        val laptopBack = f.join(laptopAgain, f.laptopKeys, f.onLaptop, f.laptopStore)

        assertAll(
            { assertEquals(listOf(f.hostAuthority), outcome.hostsToTell, "rig: the phone is told to tell this host") },
            { assertTrue(f.phoneShowed(phoneAgain).any { PersonaStatement.decode(it) is Retirement }, "rig: the phone's room showed the retirement") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), f.rejectsTo(phoneAgain), "rig: the retired phone was refused") },
            { assertNull(phoneBack.seatedAs, "rig: and not seated") },
            { assertTrue(cachedRetired, "the host keeps the retirement from the room it refused") },
            { assertEquals(false, f.laptopStore.graph(f.onLaptop.id)?.isRetired, "rig: the laptop never heard of the retirement") },
            { assertEquals(listOf<GrantSubject>(GrantSubject.Persona(f.onLaptop.id)), laptopBack.presented, "rig: the laptop came back on its pass to the persona") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), f.rejectsTo(laptopAgain), "the laptop is refused") },
            { assertNull(laptopBack.seatedAs, "and seated nowhere") },
        )
        f.host.leave()
    }

    /**
     * The same retirement, which the phone never takes to the host. The laptop comes back on its pass
     * and is let in as the persona: retirement reaches a host only when someone shows it, so the host
     * is among the hosts to tell.
     */
    @Test
    fun retiredPersonaIsStillAdmittedByAHostThatNeverHeard() = runTest {
        val f = admittedPhoneAndLaptop()

        val outcome = assertIs<RetirementOutcome.Retired>(f.phoneStore.retire(f.onPhone.id, f.onPhone.key))
        val laptopBack = f.join(laptopAgain, f.laptopKeys, f.onLaptop, f.laptopStore)

        assertAll(
            { assertEquals(true, f.phoneStore.graph(f.onPhone.id)?.isRetired, "rig: the phone retired the persona") },
            { assertEquals(listOf(f.hostAuthority), outcome.hostsToTell, "the host is among the hosts to tell") },
            { assertEquals(false, f.cache.isRetired(f.onPhone.id), "rig: the host never heard") },
            { assertEquals(listOf<GrantSubject>(GrantSubject.Persona(f.onLaptop.id)), laptopBack.presented, "rig: the laptop came back on its pass to the persona") },
            { assertEquals(emptyList(), f.rejectsTo(laptopAgain), "the laptop is not refused") },
            { assertEquals(f.onLaptop.id, laptopBack.seatedAs, "it is seated as the persona") },
        )
        f.host.leave()
    }

    // ── Rigs ──────────────────────────────────────────────────────────────────

    /** What one join did: the subjects of the passes its Proof presented, and the persona the host seated it as, if it did. */
    private class Joined(val presented: List<GrantSubject>, val seatedAs: PersonaId?)

    private class Fixture(
        val scope: TestScope,
        val board: Switchboard,
        val host: Room,
        val cache: PersonaCache,
        val phoneKeys: DeviceKeyStore,
        val phoneStore: PersonaStore,
        val onPhone: StoredPersona,
        val laptopKeys: DeviceKeyStore,
        val laptopStore: PersonaStore,
        val onLaptop: StoredPersona,
    ) {
        val hostAuthority: GrantAuthority = GrantAuthority.Key(fakeDeviceKey(HOST_DEVICE).id)

        /** [id] joins the host from [keys] acting as [persona] from [personas], and leaves once settled. */
        suspend fun join(id: PeerId, keys: DeviceKeyStore, persona: StoredPersona, personas: PersonaStore): Joined {
            val room = scope.boardRoom(board, id, keys, SessionRole.Joiner, actAs = ActAs.Persona(persona, personas))
            settle()
            val proof = board.sent(from = id, to = KEY_SEAT_HOST).filterIsInstance<AdmitMessage.Proof>().first()
            val seatedAs = host.roster.value.firstOrNull { it.id == id }?.persona
            room.leave()
            settle()
            return Joined(proof.grants.map { wire -> checkNotNull(Grant.decode(wire)).subject }, seatedAs)
        }

        /** What [id]'s Proof showed the host about the persona. */
        fun phoneShowed(id: PeerId): List<ByteArray> =
            board.sent(from = id, to = KEY_SEAT_HOST).filterIsInstance<AdmitMessage.Proof>().first().personaStatements

        fun rejectsTo(id: PeerId): List<RejectCode> =
            board.sent(from = KEY_SEAT_HOST, to = id).filterIsInstance<AdmitMessage.Reject>().map { it.code }

        fun settle() {
            scope.testScheduler.runCurrent()
            scope.testScheduler.advanceTimeBy(1)
            scope.testScheduler.runCurrent()
        }
    }

    /**
     * A persona minted on a phone, which endorsed a laptop that adopted it. Each joins the host as the
     * persona, is admitted, keeps its pass and leaves; the host's cache holds the persona.
     */
    private suspend fun TestScope.admittedPhoneAndLaptop(): Fixture {
        val board = Switchboard(setOf(KEY_SEAT_HOST, phone, phoneAgain, laptop, laptopAgain))
        val cache = fakePersonaCache()
        val host = boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), cache))
        val phoneKeys = fakeKeyStore(41, virtualTimeClock())
        val phoneStore = PersonaStore.open(InMemoryDurableStore(), phoneKeys, phoneKeys.keyScheme)
        val onPhone = phoneStore.mint(Random(1))
        val laptopKeys = fakeKeyStore(42, virtualTimeClock())
        val laptopStore = PersonaStore.open(InMemoryDurableStore(), laptopKeys, laptopKeys.keyScheme)
        val laptopKey = laptopKeys.newPersonaKey()
        assertIs<PersonaWrite.Written<*>>(phoneStore.endorse(onPhone.id, onPhone.key, laptopKey.id, laptopKey.sealingKey, DeviceRank.Trusted))
        val onLaptop = assertNotNull(laptopStore.adopt(laptopKey, checkNotNull(phoneStore.graph(onPhone.id))), "rig: the laptop holds the persona")
        val f = Fixture(this, board, host, cache, phoneKeys, phoneStore, onPhone, laptopKeys, laptopStore, onLaptop)
        val phoneFirst = f.join(phone, phoneKeys, onPhone, phoneStore)
        val laptopFirst = f.join(laptop, laptopKeys, onLaptop, laptopStore)
        val phonePasses = phoneKeys.grants()
        val laptopPasses = laptopKeys.grants()
        assertAll(
            { assertEquals(listOf(onPhone.id, onPhone.id), listOf(phoneFirst.seatedAs, laptopFirst.seatedAs), "rig: both devices were seated as the persona") },
            { assertTrue(phonePasses.any { it.subject == GrantSubject.Persona(onPhone.id) }, "rig: the phone holds a pass to the persona") },
            { assertTrue(laptopPasses.any { it.subject == GrantSubject.Persona(onPhone.id) }, "rig: the laptop holds a pass to the persona") },
            { assertNotNull(cache.graph(onPhone.id), "rig: the host's cache holds the persona") },
        )
        return f
    }
}
