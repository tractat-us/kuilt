@file:OptIn(TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * #4109, end to end through a server's [DeviceProofGate]: under an open policy, a member who joins as
 * many throwaway personas must not be able to push a persona's revocation out of the host's cache, or
 * the revoked device comes back on the statements it held before.
 *
 * The server admits every device that proves its persona, as an open policy does, and issues no
 * passes, so nothing but the revocation itself can keep P's entry. P's laptop is admitted, P's first
 * key revokes it, and the laptop is refused. Then the throwaways arrive, each proving a persona of its
 * own and admitted as it, until the cache is past its bound and has evicted some of them. The laptop
 * knocks again with the statements it showed the first time.
 */
class PersonaCacheOpenFloodTest {
    @Test
    fun revokedKeyIsRefusedAfterAFloodOfAdmittedThrowaways() = runTest {
        val server = server()
        val first = Graphs.key(P_FIRST)
        val laptop = fakeDeviceKey(LAPTOP)
        val inception = Graphs.incept(P_FIRST)
        val p = inception.persona
        val endorsement = Graphs.endorse(p, first, Graphs.device(first, inception), fakeDidKey(LAPTOP))
        val revocation = Graphs.revoke(p, first, Graphs.device(first, endorsement), fakeDidKey(LAPTOP))
        val stale = listOf(inception, endorsement)

        val laptopBefore = server.admit(laptop, p, stale)
        val firstWithNews = server.admit(first, p, stale + revocation)
        val laptopRightAfter = server.judge(laptop, p, stale)
        val throwaways = (0 until FLOOD).map { Graphs.incept(THROWAWAY_FIRST + it) }
        val throwawayVerdicts = throwaways.mapIndexed { i, t -> server.admit(Graphs.key(THROWAWAY_FIRST + i), t.persona, listOf(t)) }
        val laptopAfterFlood = server.judge(laptop, p, stale)
        assertAll(
            { assertEquals(p, assertIs<PersonaVerdict.Proven>(laptopBefore).persona, "the control: the laptop proved P before the revocation") },
            { assertIs<PersonaVerdict.Proven>(firstWithNews, "the rig: P's first key, carrying the revocation, was admitted") },
            { assertIs<PersonaVerdict.Unproven>(laptopRightAfter, "the control: with the revocation cached, the laptop is refused") },
            { assertTrue(throwawayVerdicts.all { it is PersonaVerdict.Proven }, "the rig: every throwaway proved its persona and was admitted") },
            { assertNull(server.cache.graph(throwaways.first().persona), "the rig: the flood filled the cache past its bound, evicting its own first") },
            { assertTrue(server.cache.evictions >= FLOOD - BOUND, "the rig: eviction ran on the other entries, ${server.cache.evictions} times") },
            { assertNotNull(server.cache.graph(p), "P's entry outlived the flood") },
            { assertIs<PersonaVerdict.Unproven>(laptopAfterFlood, "and the revoked laptop is still refused on its stale statements") },
        )
    }

    private suspend fun TestScope.server(): Server {
        val wall = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(T + testScheduler.currentTime)
        }
        return Server(wall, ProofNonces.create(1.seconds, ProofNonces.DEFAULT_CAPACITY, testScheduler.timeSource, wall))
    }

    /** A server with one gate over one [cache], admitting every device that proves its persona. */
    private class Server(private val wall: Clock, private val nonces: ProofNonces) {
        private val keyStore = fakeKeyStore(SERVER)
        val cache = PersonaCache.inMemory(bound = BOUND, keyStore.keyScheme)
        private val gate = DeviceProofGate(keyStore, RevocationList.inMemory(), cache, setOf(AUDIENCE), nonces, ROOM)

        /** What the gate says of [device] claiming [persona] and presenting [frame]; caches nothing. */
        suspend fun judge(device: DeviceKey, persona: PersonaId, frame: List<PersonaStatement>): PersonaVerdict {
            val now = wall.now().toEpochMilliseconds()
            val proof = DeviceProof.sign(device, AUDIENCE, RESOURCE, nonces.issue(), persona).wire
            val verdict = assertIs<DeviceProofVerdict.Proven>(gate.verify(proof, null, RESOURCE, now), "the rig: the device proved its key")
            return gate.judgePersona(verdict, frame, now)
        }

        /** [judge], and on a proof, admits the device: what it presented is merged whole, as an open policy's host does. */
        suspend fun admit(device: DeviceKey, persona: PersonaId, frame: List<PersonaStatement>): PersonaVerdict =
            judge(device, persona, frame).also { if (it is PersonaVerdict.Proven) cache.merge(persona, frame, presenterAdmitted = true, now = 0) }
    }

    private companion object {
        const val SERVER = 0
        const val LAPTOP = 1
        const val P_FIRST = 21
        const val THROWAWAY_FIRST = 600
        const val BOUND = 3
        const val FLOOD = 10
        const val AUDIENCE = "https://boards.example"
        const val RESOURCE = "/board"
        const val ROOM = "board-1"
        const val T = 1_700_000_000_000L
    }
}
