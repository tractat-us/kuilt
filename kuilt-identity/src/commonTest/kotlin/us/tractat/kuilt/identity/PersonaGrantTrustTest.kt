@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Graphs.device
import us.tractat.kuilt.identity.Graphs.endorse
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.retire
import us.tractat.kuilt.identity.Graphs.revoke
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [GrantTrust] for passes that name a persona, as issuer or as subject. Every refusal is the one good
 * pass with one thing changed, and every arm asserts the good pass's verdict in the same fixture, so a
 * refusal cannot come from some defect riding along.
 *
 * Two personas, each with its first key and two endorsed devices: the host's H (O, A, B) and the
 * guest's G (P, Q, R). The host's cache holds both, as a host that admitted G's devices does.
 */
class PersonaGrantTrustTest {
    private val o = key(1)
    private val a = key(2)
    private val b = key(3)
    private val p = key(11)
    private val q = key(12)
    private val r = key(13)

    /** A persona with three devices: its first key [first] endorsing [second], then [third]. */
    private class Trio(val inception: Inception, val second: Endorsement, val third: Endorsement) {
        val persona: PersonaId get() = inception.persona
        val all: List<PersonaStatement> get() = listOf(inception, second, third)
    }

    private suspend fun trio(first: DeviceKey, second: DeviceKey, third: DeviceKey, index: Int): Trio {
        val inception = incept(index)
        val e2 = endorse(inception.persona, first, device(first, inception), second.id)
        val e3 = endorse(inception.persona, first, device(first, e2), third.id)
        return Trio(inception, e2, e3)
    }

    private inner class World(val h: Trio, val g: Trio) {
        val cache = PersonaCache.inMemory(bound = 8, scheme)
        val revocations = RevocationList.inMemory()
        val asPersona = GrantTrust(GrantHost.Persona(h.persona, cache), revocations, scheme)

        /** A host device hosting as itself, for passes it issued to a persona. */
        val asKey = GrantTrust(GrantHost.Key(o.id), revocations, scheme)

        suspend fun admitBoth() {
            assertNotNull(cache.merge(h.persona, h.all, presenterAdmitted = true), "rig: the host's persona is cached")
            assertNotNull(cache.merge(g.persona, g.all, presenterAdmitted = true), "rig: the guest's persona is cached")
        }

        fun graphOf(persona: PersonaId): PersonaGraph = assertNotNull(cache.graph(persona), "rig: $persona is cached")

        /** The guest's device [device] presenting as G, with the host's current graph of G. */
        fun asGuest(device: DeviceKey): GrantPresenter = GrantPresenter.PersonaKey(device.id, graphOf(g.persona))

        /** A pass in H's name signed by [signer], to [subject]. */
        suspend fun personaPass(
            signer: DeviceKey = a,
            subject: GrantSubject = GrantSubject.Persona(g.persona),
            persona: PersonaId = h.persona,
            scope: GrantScope = GrantScope.Room(ROOM),
            issuedAt: Long = ISSUED_AT,
            notAfter: Long = NOT_AFTER,
        ): Grant = Grant.issue(signer, GrantAuthority.Persona(persona, signer.id), subject, scope, issuedAt, notAfter)

        suspend fun verify(trust: GrantTrust, grant: Grant, presenter: GrantPresenter, roomId: String = ROOM, now: Long = NOW): GrantVerdict =
            trust.verify(grant, presenter, roomId, now)
    }

    private suspend fun world(): World = World(trio(o, a, b, index = 1), trio(p, q, r, index = 11)).also { it.admitBoth() }

    @Test
    fun personaPassAdmitsASecondDeviceOfThatPersona() = runTest {
        // A issued it in H's name; Q, G's second device, never saw it issued.
        val w = world()
        val pass = w.personaPass()
        val fromQ = w.verify(w.asPersona, pass, w.asGuest(q))
        val fromP = w.verify(w.asPersona, pass, w.asGuest(p))
        assertAll(
            { assertEquals(GrantVerdict.Valid, fromQ, "G's second device") },
            { assertEquals(GrantVerdict.Valid, fromP, "and its first") },
        )
    }

    @Test
    fun devicePassToPersonaAdmitsItsSecondDevice() = runTest {
        // A host hosting as its own key issued the pass to G.
        val w = world()
        val pass = Grant.issue(o, GrantAuthority.Key(o.id), GrantSubject.Persona(w.g.persona), GrantScope.Room(ROOM), ISSUED_AT, NOT_AFTER)
        assertEquals(GrantVerdict.Valid, w.verify(w.asKey, pass, w.asGuest(q)))
    }

    @Test
    fun passSignedByARevokedSiblingIsUntrusted() = runTest {
        // B issued a pass in H's name, then O revoked B. The host reads its cache at the check, so
        // the same trust that took the pass before the revocation refuses it after.
        val w = world()
        val pass = w.personaPass(signer = b)
        val before = w.verify(w.asPersona, pass, w.asGuest(q))
        val revocation = revoke(w.h.persona, o, device(o, w.h.third), b.id)
        w.cache.merge(w.h.persona, listOf(revocation), presenterAdmitted = true)
        val graph = w.graphOf(w.h.persona)
        val after = w.verify(w.asPersona, pass, w.asGuest(q))
        val sibling = w.verify(w.asPersona, w.personaPass(signer = a), w.asGuest(q))
        assertAll(
            { assertEquals(GrantVerdict.Valid, before, "rig: good while B spoke for H") },
            { assertTrue(graph.hasAuthority(b.id), "rig: B keeps authority in its own context, so only isValid can refuse it") },
            { assertEquals(false, graph.isValid(b.id), "rig: the revocation counts") },
            { assertEquals(GrantVerdict.UntrustedIssuer, after, "B no longer speaks for H") },
            { assertEquals(GrantVerdict.Valid, sibling, "control: A's pass is still good") },
        )
    }

    @Test
    fun aRetiredPersonasPassesAreUntrusted() = runTest {
        val w = world()
        val pass = w.personaPass()
        val before = w.verify(w.asPersona, pass, w.asGuest(q))
        val retirement = retire(w.h.persona, o, device(o, w.h.third))
        w.cache.merge(w.h.persona, listOf(retirement), presenterAdmitted = true)
        val after = w.verify(w.asPersona, pass, w.asGuest(q))
        assertAll(
            { assertEquals(GrantVerdict.Valid, before, "rig: good before H retired") },
            { assertTrue(w.cache.isRetired(w.h.persona), "rig: the retirement counts") },
            { assertEquals(GrantVerdict.UntrustedIssuer, after, "no key speaks for a retired persona") },
        )
    }

    @Test
    fun anUnknownPersonaIsUntrusted() = runTest {
        // The same host, but its cache never heard of H: refused, never trusted.
        val w = world()
        val empty = PersonaCache.inMemory(bound = 8, scheme)
        empty.merge(w.g.persona, w.g.all, presenterAdmitted = true)
        val blind = GrantTrust(GrantHost.Persona(w.h.persona, empty), w.revocations, scheme)
        val pass = w.personaPass()
        val presenter = GrantPresenter.PersonaKey(q.id, assertNotNull(empty.graph(w.g.persona)))
        val knowing = w.verify(w.asPersona, pass, w.asGuest(q))
        val unknowing = w.verify(blind, pass, presenter)
        assertAll(
            { assertNull(empty.graph(w.h.persona), "rig: H is unknown here") },
            { assertEquals(GrantVerdict.Valid, knowing, "control: a cache that knows H") },
            { assertEquals(GrantVerdict.UntrustedIssuer, unknowing, "a cache that does not") },
        )
    }

    @Test
    fun aPassInAnotherPersonasNameIsUntrusted() = runTest {
        // A speaks for H, and signs a pass in G's name: A's validity in H is not G's.
        val w = world()
        val inG = w.personaPass(persona = w.g.persona)
        val signedByKey = Grant.issue(a, GrantAuthority.Key(a.id), GrantSubject.Persona(w.g.persona), GrantScope.Room(ROOM), ISSUED_AT, NOT_AFTER)
        val inH = w.verify(w.asPersona, w.personaPass(), w.asGuest(q))
        val inGVerdict = w.verify(w.asPersona, inG, w.asGuest(q))
        val asKeyVerdict = w.verify(w.asPersona, signedByKey, w.asGuest(q))
        assertAll(
            { assertEquals(GrantVerdict.Valid, inH, "control: in H's name") },
            { assertEquals(GrantVerdict.UntrustedIssuer, inGVerdict, "in G's name") },
            { assertEquals(GrantVerdict.UntrustedIssuer, asKeyVerdict, "as A's own key, not H") },
        )
    }

    @Test
    fun personaPassFromSkewedSiblingHonouredWithinAllowance() = runTest {
        // A's clock runs ahead of the host device's: its pass is dated exactly the allowance past now.
        val w = world()
        val ahead = w.personaPass(issuedAt = NOW + SKEW, notAfter = NOW + SKEW + 3_600_000)
        assertEquals(GrantVerdict.Valid, w.verify(w.asPersona, ahead, w.asGuest(q)))
    }

    @Test
    fun personaPassFromSkewedSiblingRefusedPastAllowance() = runTest {
        val w = world()
        val tooFar = w.personaPass(issuedAt = NOW + SKEW + 1, notAfter = NOW + SKEW + 3_600_000)
        val atIt = w.personaPass(issuedAt = NOW + SKEW, notAfter = NOW + SKEW + 3_600_000)
        val pastIt = w.verify(w.asPersona, tooFar, w.asGuest(q))
        val atItVerdict = w.verify(w.asPersona, atIt, w.asGuest(q))
        assertAll(
            { assertEquals(GrantVerdict.NotYetValid, pastIt, "one millisecond past the allowance") },
            { assertEquals(GrantVerdict.Valid, atItVerdict, "control: at it") },
        )
    }

    @Test
    fun personaSubjectPresentedByAKeyPresenterIsWrongSubject() = runTest {
        // Q is G's device, but presents as its key alone: a pass to G names nobody's key.
        val w = world()
        val pass = w.personaPass()
        val asG = w.verify(w.asPersona, pass, w.asGuest(q))
        val asItsKey = w.verify(w.asPersona, pass, GrantPresenter.Key(q.id))
        assertAll(
            { assertEquals(GrantVerdict.Valid, asG, "control: as G") },
            { assertEquals(GrantVerdict.WrongSubject, asItsKey, "as its key") },
        )
    }

    @Test
    fun aKeyValidInAnotherPersonaIsWrongSubject() = runTest {
        // B speaks for H, and presents H's graph against a pass to G.
        val w = world()
        val pass = w.personaPass()
        val asH = GrantPresenter.PersonaKey(b.id, w.graphOf(w.h.persona))
        val presentedAsH = w.verify(w.asPersona, pass, asH)
        assertAll(
            { assertTrue(w.graphOf(w.h.persona).isValid(b.id), "rig: B is valid where it claims") },
            { assertEquals(GrantVerdict.WrongSubject, presentedAsH, "a pass to G is not a pass to H") },
        )
    }

    @Test
    fun aRevokedDeviceOfThePersonaIsWrongSubject() = runTest {
        // P revokes R; R then presents G's current graph against a pass to G.
        val w = world()
        val pass = w.personaPass()
        val before = w.verify(w.asPersona, pass, w.asGuest(r))
        val revocation = revoke(w.g.persona, p, device(p, w.g.third), r.id)
        w.cache.merge(w.g.persona, listOf(revocation), presenterAdmitted = true)
        val after = w.verify(w.asPersona, pass, w.asGuest(r))
        val fromQ = w.verify(w.asPersona, pass, w.asGuest(q))
        assertAll(
            { assertEquals(GrantVerdict.Valid, before, "rig: good while R spoke for G") },
            { assertEquals(GrantVerdict.WrongSubject, after, "R no longer speaks for G") },
            { assertEquals(GrantVerdict.Valid, fromQ, "control: Q still does") },
        )
    }

    @Test
    fun aRetiredSubjectPersonaIsWrongSubject() = runTest {
        val w = world()
        val pass = w.personaPass()
        val before = w.verify(w.asPersona, pass, w.asGuest(q))
        w.cache.merge(w.g.persona, listOf(retire(w.g.persona, p, device(p, w.g.third))), presenterAdmitted = true)
        val afterRetiring = w.verify(w.asPersona, pass, w.asGuest(q))
        assertAll(
            { assertEquals(GrantVerdict.Valid, before, "rig: good before G retired") },
            { assertTrue(w.cache.isRetired(w.g.persona), "rig: the retirement counts") },
            { assertEquals(GrantVerdict.WrongSubject, afterRetiring, "no device speaks for a retired persona") },
        )
    }

    @Test
    fun aPersonaSubjectIsRevokedBySubject() = runTest {
        // The host revokes G in its RevocationList: every pass to G issued before the cutoff is void,
        // and one issued at the cutoff is good. Revoking a device key of G voids no pass to G.
        val w = world()
        val pass = w.personaPass()
        w.revocations.revoke(GrantSubject.Key(q.id), notBefore = NOT_AFTER)
        val keyRevokedOnly = w.verify(w.asPersona, pass, w.asGuest(q))
        w.revocations.revoke(GrantSubject.Persona(w.g.persona), notBefore = ISSUED_AT + 1)
        val revoked = w.verify(w.asPersona, pass, w.asGuest(q))
        val fresh = w.verify(w.asPersona, w.personaPass(issuedAt = ISSUED_AT + 1), w.asGuest(q))
        val byKeyHost = w.verify(w.asKey, Grant.issue(o, GrantAuthority.Key(o.id), GrantSubject.Persona(w.g.persona), GrantScope.Room(ROOM), ISSUED_AT, NOT_AFTER), w.asGuest(q))
        assertAll(
            { assertEquals(GrantVerdict.Valid, keyRevokedOnly, "a key's cutoff is not its persona's") },
            { assertEquals(GrantVerdict.Revoked, revoked, "issued before G's cutoff") },
            { assertEquals(GrantVerdict.Valid, fresh, "issued at it") },
            { assertEquals(GrantVerdict.Revoked, byKeyHost, "a key host reads G's cutoff too") },
        )
    }

    @Test
    fun keyPassesBehaveAsBefore() = runTest {
        // A key host, the key-to-key pass and the five ways it fails, through the new arms and the old
        // overloads alike; and a persona's device presenting a pass to its own key.
        val w = world()
        val host = key(20)
        val phone = key(21)
        val other = key(22)
        val oldTrust = GrantTrust(host.id, w.revocations, scheme)
        val newTrust = GrantTrust(GrantHost.Key(host.id), w.revocations, scheme)
        w.revocations.revoke(GrantSubject.Key(phone.id), notBefore = ISSUED_AT)
        val good = Grant.issue(host, phone.id, GrantScope.Room(ROOM), ISSUED_AT, NOT_AFTER)
        val cases = listOf(
            good to phone.id,
            Grant.issue(other, phone.id, GrantScope.Room(ROOM), ISSUED_AT, NOT_AFTER) to phone.id,
            good.withDamagedSignature() to phone.id,
            good to other.id,
            Grant.issue(host, phone.id, GrantScope.Room("table-8"), ISSUED_AT, NOT_AFTER) to phone.id,
            Grant.issue(host, phone.id, GrantScope.Room(ROOM), ISSUED_AT - 1, NOT_AFTER) to phone.id,
            Grant.issue(host, phone.id, GrantScope.Room(ROOM), NOW + SKEW + 1, NOW + SKEW + 2) to phone.id,
            Grant.issue(host, phone.id, GrantScope.Room(ROOM), ISSUED_AT, NOW) to phone.id,
        )
        val expected = listOf(
            GrantVerdict.Valid, GrantVerdict.UntrustedIssuer, GrantVerdict.BadSignature, GrantVerdict.WrongSubject,
            GrantVerdict.WrongScope, GrantVerdict.Revoked, GrantVerdict.NotYetValid, GrantVerdict.Expired,
        )
        val viaOld = cases.map { (grant, subject) -> oldTrust.verify(grant, subject, ROOM, NOW) }
        val viaNew = cases.map { (grant, subject) -> newTrust.verify(grant, GrantPresenter.Key(subject), ROOM, NOW) }
        val toOwnKey = Grant.issue(o, GrantAuthority.Key(o.id), GrantSubject.Key(q.id), GrantScope.Room(ROOM), ISSUED_AT, NOT_AFTER)
        val ownKey = w.verify(w.asKey, toOwnKey, w.asGuest(q))
        assertAll(
            { assertEquals(expected, viaOld, "the DidKey overloads") },
            { assertEquals(expected, viaNew, "GrantHost.Key and GrantPresenter.Key") },
            { assertEquals(GrantVerdict.Valid, ownKey, "a persona's device presenting a pass to its key") },
        )
    }

    @Test
    fun checkOrderUnchanged() = runTest {
        // Start from a persona pass with all six defects, clear them one at a time in the documented
        // order, and each step must report the first left: the order of GrantTrustTest's key walk.
        val w = world()
        val revocation = revoke(w.h.persona, o, device(o, w.h.third), b.id)
        w.cache.merge(w.h.persona, listOf(revocation), presenterAdmitted = true)
        w.revocations.revoke(GrantSubject.Persona(w.g.persona), notBefore = ISSUED_AT + 1)
        val stranger = GrantPresenter.PersonaKey(a.id, w.graphOf(w.h.persona))

        suspend fun withDefects(vararg present: GrantVerdict): GrantVerdict {
            val signer = if (GrantVerdict.UntrustedIssuer in present) b else a
            val scope = if (GrantVerdict.WrongScope in present) GrantScope.Room("table-8") else GrantScope.Room(ROOM)
            val issuedAt = if (GrantVerdict.Revoked in present) ISSUED_AT else ISSUED_AT + 1
            var grant = w.personaPass(signer = signer, scope = scope, issuedAt = issuedAt)
            if (GrantVerdict.BadSignature in present) grant = grant.withDamagedSignature()
            val presenter = if (GrantVerdict.WrongSubject in present) stranger else w.asGuest(q)
            val now = if (GrantVerdict.Expired in present) NOT_AFTER else NOW
            return w.verify(w.asPersona, grant, presenter, now = now)
        }

        val order = listOf(
            GrantVerdict.UntrustedIssuer,
            GrantVerdict.BadSignature,
            GrantVerdict.WrongSubject,
            GrantVerdict.WrongScope,
            GrantVerdict.Revoked,
            GrantVerdict.Expired,
        )
        val observed = order.indices.map { withDefects(*order.drop(it).toTypedArray()) }
        val noneLeft = withDefects()
        assertAll(
            { assertEquals(order, observed, "each step reports the first defect left") },
            { assertEquals(GrantVerdict.Valid, noneLeft, "and with none left, the pass is good") },
        )
    }

    private companion object {
        const val ROOM = "table-7"
        const val ISSUED_AT = 1_700_000_000_000L
        const val NOT_AFTER = ISSUED_AT + 3_600_000L
        const val NOW = ISSUED_AT + 60_000L
        const val SKEW = GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
    }
}
