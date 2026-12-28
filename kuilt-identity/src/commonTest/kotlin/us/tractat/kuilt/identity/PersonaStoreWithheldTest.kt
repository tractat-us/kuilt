@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [PersonaStore.withheldPersonas], the personas [PersonaStore.personas] leaves out and why, and
 * [PersonaStore.keyHandles], each persona's keys on this device, shown and withheld alike (#4560).
 */
class PersonaStoreWithheldTest {
    private val scheme = FakeKeyScheme(Random(4560))
    private val medium = InMemoryDeviceKeyStore.Medium()
    private val keys = RefusingErase(
        InMemoryDeviceKeyStore.over(medium, scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) },
    )
    private val durable = InMemoryDurableStore()

    private suspend fun open(): PersonaStore = PersonaStore.open(durable, keys, scheme)

    private suspend fun stored(): ByteArray? = durable.read(PersonaStore.DEFAULT_STORE_KEY)

    private fun PersonaStore.shown(): List<PersonaId> = personas().map { it.id }

    private fun PersonaStore.withheld(): Map<PersonaId, WithheldReason> = withheldPersonas().associate { it.id to it.reason }

    @Test
    fun aPersonaWhoseCurrentKeyDoesNotReadOrIsGoneIsListedUntilForgotten() = runTest {
        val store = open()
        val shown = store.mint(Random(1))
        val damaged = store.mint(Random(2))
        val gone = store.mint(Random(3))
        val whileAllRead = store.withheld()
        val before = stored()
        medium.damage(damaged.key.handle)
        keys.forgetPersonaKey(gone.key.handle)

        val reopened = open()
        val listed = reopened.withheld()
        val handles = listOf(shown, damaged, gone).map { reopened.keyHandles(it.id) }
        val afterReading = stored()
        val shownBeside = reopened.shown()
        reopened.forget(damaged.id)
        reopened.forget(gone.id)
        val again = open()

        assertAll(
            { assertEquals(emptyMap(), whileAllRead, "control: nothing is withheld while every key reads") },
            { assertEquals(listOf(shown.id), shownBeside, "rig: the other two are left out") },
            {
                val notRead = WithheldReason.CurrentKeyNotRead
                assertEquals(mapOf(damaged.id to notRead, gone.id to notRead), listed)
            },
            { assertEquals(listOf(shown, damaged, gone).map { listOf(it.key.handle) }, handles, "each one's key is listed, read or not") },
            { assertContentEquals(before, afterReading, "and nothing new is stored") },
            { assertEquals(emptyMap(), reopened.withheld(), "forgotten by the listed id") },
            { assertEquals(emptyMap(), again.withheld(), "and still after a reopen") },
            { assertEquals(listOf(shown.id), again.shown()) },
            { assertEquals(emptyList(), again.keyHandles(damaged.id), "a persona not here has no keys") },
        )
    }

    @Test
    fun aForgetTheKeyStoreRefusedIsListedUntilAForgetFinishesIt() = runTest {
        unfinishedForgetIsListedUntil { store, id -> store.also { it.forget(id) } }
    }

    @Test
    fun aForgetTheKeyStoreRefusedIsListedUntilAnOpenFinishesIt() = runTest {
        unfinishedForgetIsListedUntil { _, _ -> open() }
    }

    private suspend fun unfinishedForgetIsListedUntil(finish: suspend (PersonaStore, PersonaId) -> PersonaStore) {
        val store = open()
        val shown = store.mint(Random(1))
        val p = store.mint(Random(2))
        keys.refusals = 2
        val refusal = assertFailsWith<IllegalStateException> { store.forget(p.id) }
        val afterRefusal = store.withheld()
        val reopened = open() // refused again, so the mark stays
        val refusalsLeft = keys.refusals
        val afterOpen = reopened.withheld()
        val graph = reopened.graph(p.id)
        val handles = reopened.keyHandles(p.id)
        val finished = finish(reopened, p.id)
        val listed = keys.personaKeyHandles()

        assertAll(
            { assertEquals(RefusingErase.MESSAGE, refusal.message, "rig: the forget was refused") },
            { assertEquals(0, refusalsLeft, "rig: and so was the open's") },
            { assertNull(graph, "the persona's graph is hidden too") },
            { assertEquals(mapOf(p.id to WithheldReason.ForgetUnfinished), afterRefusal) },
            { assertEquals(mapOf(p.id to WithheldReason.ForgetUnfinished), afterOpen) },
            { assertEquals(listOf(p.key.handle), handles, "its key is still listed") },
            { assertEquals(emptyMap(), finished.withheld(), "finished, it is listed nowhere") },
            { assertEquals(listOf(shown.id), finished.shown()) },
            { assertEquals(emptyList(), finished.keyHandles(p.id)) },
            { assertEquals(listOf(shown.key.handle), listed, "and its key is erased") },
        )
    }

    /** Both reasons hold: the forget is the one given, since [PersonaStore.graph] answers `null`. */
    @Test
    fun anUnfinishedForgetOfAPersonaWhoseKeyDoesNotReadIsListedAsAForget() = runTest {
        val p = open().mint(Random(1))
        medium.damage(p.key.handle)
        val store = open()
        val before = store.withheld()
        keys.refusals = 1
        assertFailsWith<IllegalStateException> { store.forget(p.id) }
        assertAll(
            { assertEquals(mapOf(p.id to WithheldReason.CurrentKeyNotRead), before, "rig: the key did not read") },
            { assertEquals(mapOf(p.id to WithheldReason.ForgetUnfinished), store.withheld()) },
        )
    }

    /** A refused [PersonaStore.forgetPersonas] marks every persona, so each is listed. */
    @Test
    fun aForgetPersonasTheKeyStoreRefusedListsEveryPersonaLeft() = runTest {
        val store = open()
        val ids = List(2) { store.mint(Random(it + 1)).id }
        keys.refusals = 1
        assertFailsWith<IllegalStateException> { store.forgetPersonas() }
        val left = store.withheld()
        store.forgetPersonas()
        assertAll(
            { assertEquals(ids.associateWith { WithheldReason.ForgetUnfinished }, left) },
            { assertEquals(emptyMap(), store.withheld()) },
        )
    }

    /**
     * The gap [PersonaStore.withheldPersonas] documents: a [PersonaStore.forgetAll] mark names only
     * what it keeps, so what it is erasing is in neither list, and [PersonaStore.pending] has the keys.
     */
    @Test
    fun aForgetAllUnderWayListsWhatItErasesOnlyAsPendingKeys() = runTest {
        val store = open()
        val kept = store.mint(Random(1))
        val erased = store.mint(Random(2))
        keys.refusals = 1
        assertFailsWith<IllegalStateException> { store.forgetAll(keep = setOf(kept.id)) }
        val pending = store.pending()
        assertAll(
            { assertEquals(listOf(kept.id), store.shown()) },
            { assertEquals(emptyMap(), store.withheld()) },
            { assertEquals(listOf(erased.key.handle), pending) },
        )
    }

    /**
     * A former key [PersonaStore.open] found and bound is listed with its persona while it reads, once
     * it does not, and once it is gone. [StoredPersona.generation] counts none of them.
     */
    @Test
    fun aFormerKeyOpenBoundIsListedWhetherItReadsOrIsGone() = runTest {
        val p = open().mint(Random(1))
        val found = keys.newPersonaKey()
        val store = open()
        assertIs<PersonaWrite.Written<*>>(store.endorse(p.id, p.key, found.id, found.sealingKey, DeviceRank.Trusted))
        val third = scheme.generate().id
        val graph = assertNotNull(store.graph(p.id))
        val sealing = PersonaSealingKey(third.compressedPoint())
        assertIs<PersonaWrite.Written<*>>(graph.endorse(found, third, sealing, DeviceRank.Ordinary, emptyList()), "rig: the found key signed for p")
        val beforeBound = store.keyHandles(p.id)

        val bound = open()
        val reading = bound.keyHandles(p.id)
        val generation = bound.personas().single().generation
        medium.damage(found.handle)
        val unreadable = open().keyHandles(p.id)
        keys.forgetPersonaKey(found.handle)
        val gone = open().keyHandles(p.id)
        val listed = keys.personaKeyHandles()
        medium.damage(p.key.handle)
        val withheld = open()

        val both = listOf(found.handle, p.key.handle)
        assertAll(
            { assertEquals(listOf(p.key.handle), beforeBound, "rig: open is what binds it") },
            { assertEquals(1, generation, "rig: bound as a former key, so the generation says nothing") },
            { assertEquals(both, reading, "the current key is last") },
            { assertEquals(both, unreadable) },
            { assertEquals(listOf(p.key.handle), listed, "rig: the key is gone from the key store") },
            { assertEquals(both, gone) },
            { assertEquals(mapOf(p.id to WithheldReason.CurrentKeyNotRead), withheld.withheld(), "rig: now p is withheld") },
            { assertEquals(both, withheld.keyHandles(p.id), "a withheld persona's former keys are listed too") },
        )
    }

    /** A key store whose next [refusals] erases, of one persona key or of the device, throw before erasing. */
    private class RefusingErase(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        var refusals = 0

        override suspend fun forgetPersonaKey(handle: PersonaKeyHandle) {
            refuse()
            inner.forgetPersonaKey(handle)
        }

        override suspend fun forget(keep: Set<KeptPersona>) {
            refuse()
            inner.forget(keep)
        }

        private fun refuse() {
            if (refusals == 0) return
            refusals--
            throw IllegalStateException(MESSAGE)
        }

        companion object {
            const val MESSAGE = "the key store refused to erase"
        }
    }
}
