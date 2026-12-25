@file:OptIn(TestOnlyKeyScheme::class, IdentityInternalApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Graphs.device
import us.tractat.kuilt.identity.Graphs.endorse
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [DelegationJudgement.stands]: `false` as soon as anything the verdict was read from has changed, and
 * `true` while nothing has. The person H (O, then A endorsed) delegates to the agent G (P, then Q).
 */
class DelegationJudgementTest {
    private val o = key(1)
    private val a = key(2)
    private val p = key(11)
    private val q = key(12)

    private inner class World(val h: Inception, val oa: Endorsement, val g: Inception, val pq: Endorsement, val cache: PersonaCache) {
        suspend fun judge(): DelegationJudgement {
            val delegation = Delegation.issue(o, GrantAuthority.Persona(h.persona, o.id), GrantSubject.Persona(g.persona), emptySet(), NOW, NOW + 100)
            return DelegationTrust(cache, scheme).judge(delegation, GrantPresenter.PersonaKey(p.id, g.persona), listOf(h), listOf(g), emptySet(), NOW)
        }

        suspend fun merge(vararg statements: PersonaScopedStatement) =
            cache.merge(statements.first().persona, statements.toList(), presenterAdmitted = true, now = NOW)

        suspend fun hear(cutoffs: Map<PersonaId, Long>): HearOutcome =
            cache.hear(PublishedRevocations.issue(o, GrantAuthority.Persona(h.persona, o.id), cutoffs).wire, null, emptyList())
    }

    private suspend fun world(): World {
        val h = incept(1)
        val g = incept(11)
        return World(h, endorse(h.persona, o, device(o, h), a.id), g, endorse(g.persona, p, device(p, g), q.id), PersonaCache.inMemory(bound = 8, scheme))
            .also {
                it.merge(h)
                it.merge(g)
            }
    }

    @Test
    fun aJudgementStandsUntilWhatItReadChanges() = runTest {
        suspend fun after(change: suspend World.() -> Unit): Boolean {
            val w = world()
            val judged = w.judge()
            assertIs<DelegationVerdict.Valid>(judged.verdict, "rig: good when judged")
            w.change()
            return judged.stands(NOW)
        }
        val untouched = after {}
        val person = after { merge(oa) }
        val agent = after { merge(pq) }
        val heard = after { assertEquals(HearOutcome.Merged, hear(mapOf(g.persona to NOW + 1)), "rig") }
        val elsewhere = after { merge(incept(21)) }
        assertAll(
            { assertTrue(untouched, "control: nothing changed") },
            { assertFalse(person, "the person's graph changed") },
            { assertFalse(agent, "the agent's graph changed") },
            { assertFalse(heard, "a cutoff was heard") },
            { assertTrue(elsewhere, "control: a third persona's news is not about this one") },
        )
    }

    @Test
    fun aValidJudgementStopsStandingWhenTheDelegationRunsOut() = runTest {
        val judged = world().judge()
        assertAll(
            { assertTrue(judged.stands(NOW + 99), "control: its last millisecond") },
            { assertFalse(judged.stands(NOW + 100)) },
        )
    }

    private companion object {
        const val NOW = 1_000_000L
    }
}
