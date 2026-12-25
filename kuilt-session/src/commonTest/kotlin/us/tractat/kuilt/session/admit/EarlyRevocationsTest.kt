@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.CommittedKey
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.Inception
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaSealingKey
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.SignatureKind
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.asStatementSigner
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** The lists a host keeps while it decides about an agent (#4458): whose, for how long, and how many. */
class EarlyRevocationsTest {
    private val agent = PeerId("agent")
    private val other = PeerId("other")

    /** A person's device. Each [signer] keeps its own store, so its list names only the agents it revoked itself. */
    private class Person(private val store: PersonaStore, private val stored: StoredPersona) {
        val id get() = stored.id

        suspend fun listRevoking(vararg agents: PersonaId, at: Long = 0): EarlyList {
            val clock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(at)
            }
            agents.forEach { store.revokeAgent(id, it, clock) }
            return EarlyList(store.publishRevocations(id, stored.key, clock), emptyList())
        }

        /** The same person on a second device, which this one endorsed. */
        suspend fun laptop(): Person {
            val keys = fakeKeyStore(45)
            val laptops = PersonaStore.open(InMemoryDurableStore(), keys, keys.keyScheme)
            val key = keys.newPersonaKey()
            assertIs<PersonaWrite.Written<*>>(store.endorse(id, stored.key, key.id, key.sealingKey, DeviceRank.Trusted))
            return Person(laptops, assertNotNull(laptops.adopt(key, assertNotNull(store.graph(id)))))
        }
    }

    private suspend fun person(seed: Int): Person {
        val keys = fakeKeyStore(seed)
        val store = PersonaStore.open(InMemoryDurableStore(), keys, keys.keyScheme)
        return Person(store, store.mint(Random(seed)))
    }

    private suspend fun agents(count: Int): List<PersonaId> = (1..count).map { person(100 + it).id }

    /** The same person's device in [count] states that never met: each list says what no other does. */
    private suspend fun disjointLists(seed: Int, count: Int): List<EarlyList> = agents(count).map { person(seed).listRevoking(it) }

    private fun EarlyRevocations.wires(person: PersonaId) = of(person).map { it.list }

    @Test
    fun aListIsKeptOnlyWhileItsPersonIsAwaited() = runTest {
        val early = EarlyRevocations()
        val ada = person(1)
        val list = ada.listRevoking(person(9).id)
        val before = early.keep(list)
        early.await(agent, 1, person(2).id)
        val whileAnother = early.keep(list)
        early.await(other, 2, ada.id)
        val whileAwaited = early.keep(list)
        val kept = early.retained
        early.done(other, 2)
        assertAll(
            { assertFalse(before, "nobody is awaited") },
            { assertFalse(whileAnother, "someone else is") },
            { assertTrue(whileAwaited) },
            { assertEquals(1, kept) },
            { assertEquals(0, early.retained, "gone with the exchange") },
            { assertFalse(early.keep(list), "and not kept again") },
        )
    }

    @Test
    fun listsLastUntilTheLastExchangeThatNamesTheirPerson() = runTest {
        val early = EarlyRevocations()
        val ada = person(1)
        early.await(agent, 1, ada.id)
        early.await(other, 2, ada.id)
        early.keep(ada.listRevoking(person(9).id))
        early.done(agent, 1)
        val withOne = early.retained
        early.done(other, 2)
        assertAll({ assertEquals(1, withOne) }, { assertEquals(0, early.retained) })
    }

    /** One entry per sender: a newer knock takes the older one's place, keeps its lists, and outlives its end. */
    @Test
    fun aNewerKnockTakesTheOlderOnesPlace() = runTest {
        val early = EarlyRevocations()
        val (ada, bob) = listOf(person(1), person(2))
        early.await(agent, 1, ada.id)
        early.keep(ada.listRevoking(person(9).id))
        early.await(agent, 2, ada.id)
        early.done(agent, 1)
        val afterOldEnds = early.retained
        early.await(agent, 1, bob.id)
        val lateOldOne = early.isAwaited(bob.id)
        early.await(agent, 3, bob.id)
        assertAll(
            { assertEquals(1, afterOldEnds, "the newer knock still awaits her") },
            { assertFalse(lateOldOne, "an older exchange that comes late changes nothing") },
            { assertFalse(early.isAwaited(ada.id), "a knock for somebody else ends the wait for Ada") },
            { assertEquals(0, early.retained) },
        )
    }

    /** Full, it drops the newcomer and no kept list; and one person's lists take no room from another's. */
    @Test
    fun aPersonsRoomIsBoundedAndTheirOwn() = runTest {
        val early = EarlyRevocations()
        val lists = disjointLists(seed = 1, count = EarlyRevocations.MAX_LISTS + 1)
        val stranger = lists.first().list.issuer.persona
        val ada = person(2)
        early.await(agent, 1, stranger)
        early.await(other, 2, ada.id)
        val answers = lists.map(early::keep)
        val adas = ada.listRevoking(person(9).id)
        val adasKept = early.keep(adas)
        assertAll(
            { assertEquals(1, lists.map { it.list.issuer }.toSet().size, "rig: one person, one signer") },
            { assertEquals(List(EarlyRevocations.MAX_LISTS) { true } + false, answers) },
            { assertEquals(lists.dropLast(1).map { it.list }, early.wires(stranger), "the kept ones stay") },
            { assertTrue(adasKept) },
            { assertEquals(listOf(adas.list), early.wires(ada.id)) },
        )
    }

    /** A device's newer list replaces its older one, whichever comes first, so a phone that asks often fills nothing. */
    @Test
    fun aListThatCoversAnotherReplacesIt() = runTest {
        val (one, two) = agents(2)
        val ada = person(1)
        val lists = listOf(ada.listRevoking(one), ada.listRevoking(one, at = 50), ada.listRevoking(two, at = 60))
        fun keptOf(order: List<EarlyList>) = EarlyRevocations().run {
            await(agent, 1, ada.id)
            order.forEach { assertTrue(keep(it)) }
            wires(ada.id)
        }
        assertAll(
            { assertEquals(3, lists.map { it.list }.toSet().size, "rig: three lists") },
            { assertEquals(listOf(lists.last().list), keptOf(lists)) },
            { assertEquals(listOf(lists.last().list), keptOf(lists.reversed())) },
        )
    }

    /** A stolen laptop, revoked in what the host has yet to learn, cannot take the phone's list away by saying more. */
    @Test
    fun aListNeverReplacesAnotherDevices() = runTest {
        val early = EarlyRevocations()
        val phone = person(1)
        val agent9 = person(9).id
        val phones = phone.listRevoking(agent9)
        val laptops = phone.laptop().listRevoking(agent9, at = 50)
        early.await(agent, 1, phone.id)
        early.keep(phones)
        early.keep(laptops)
        early.keep(phones)
        assertEquals(listOf(phones.list, laptops.list), early.wires(phone.id))
    }

    /**
     * The statements are one set within their own room: showing them again adds nothing, what does not fit is
     * dropped whole with every kept one staying, and neither the lists nor another person's give up any room.
     */
    @Test
    fun newsIsOneBoundedSetPerPerson() = runTest {
        val early = EarlyRevocations()
        val (ada, bob) = listOf(person(1), person(2))
        val some = statement(1, keys = 1)
        val filler = statement(2, keys = EarlyRevocations.MAX_NEWS_BYTES / 32 - 100)
        val over = statement(3, keys = 200)
        val before = early.keep(ada.id, listOf(some))
        early.await(agent, 1, ada.id)
        early.await(other, 2, bob.id)
        val answers = listOf(listOf(some), listOf(some), listOf(some, filler), listOf(over, some)).map { early.keep(ada.id, it) }
        val kept = early.newsOf(ada.id)
        val beside = early.keep(ada.listRevoking(person(9).id)) to early.keep(bob.id, listOf(over))
        val all = early.retained
        early.done(agent, 1)
        assertAll(
            { assertTrue(filler.wire.size < EarlyRevocations.MAX_NEWS_BYTES && filler.wire.size + over.wire.size > EarlyRevocations.MAX_NEWS_BYTES, "rig") },
            { assertFalse(before, "nobody is awaited") },
            { assertEquals(listOf(true, true, true, false), answers) },
            { assertEquals(setOf(some.hash, filler.hash), kept.map { it.hash }.toSet()) },
            { assertEquals(2, kept.size) },
            { assertEquals(true to true, beside, "the lists, and Bob, have their own room") },
            { assertEquals(4, all) },
            { assertEquals(emptyList(), early.newsOf(ada.id), "gone with the exchange") },
            { assertEquals(1, early.retained, "Bob's stays") },
        )
    }

    /** Some statement of about 32 bytes for each of [keys]: this class never reads what it keeps. */
    private suspend fun statement(seed: Int, keys: Int): PersonaStatement = Inception.create(
        fakeDeviceKey(seed).asStatementSigner(),
        PersonaSealingKey(fakeDidKey(seed + 10).compressedPoint()),
        recoveryKeys = (1..keys).map { CommittedKey(fakeDidKey(1_000 + it), SignatureKind.P256, rpId = "") },
    )
}
