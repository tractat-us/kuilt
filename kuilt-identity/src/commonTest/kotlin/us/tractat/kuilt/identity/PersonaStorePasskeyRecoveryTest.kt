@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakePersonaKeyStore
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A passkey as a persona's recovery method, from its source to the store (#3958): the inception
 * commits it under its rpId, and the mint records that rpId in the same write as the inception, so
 * #4105's guard never depends on an app remembering to call [PersonaStore.recordRecovery].
 */
class PersonaStorePasskeyRecoveryTest {
    private val scheme = FakeKeyScheme(Random(3958))
    private val keys = fakePersonaKeyStore(scheme)
    private val durable = CountingWrites()

    private suspend fun open(): PersonaStore = PersonaStore.open(durable, keys, scheme)

    private fun passkeySource(passkey: FakePasskey, rpId: String, credentialId: ByteArray = byteArrayOf(9, 9)) =
        RecoveryKeySource { RecordedRecovery.Passkey(passkey.key, rpId, credentialId) }

    private fun refusedAsPasskey(write: PersonaWrite<*>): Boolean = (write as? PersonaWrite.Refused)?.reason.orEmpty().contains("passkey")

    /**
     * The mint writes twice: its plan, before the key signs, and then the persona with its passkey's
     * rpId together, so there is no window in which the persona is held and the guard is blind. The
     * guard then refuses to endorse the passkey's key with no `recordRecovery` call at all, here and
     * after a reopen. The control endorses another key.
     */
    @Test
    fun mintRecordsAPasskeysRpIdInTheInceptionsWrite() = runTest {
        val store = open()
        val passkey = FakePasskey(1, "a.example")
        val before = durable.writes
        val p = store.mint(Random(1), listOf(passkeySource(passkey, "a.example")))
        val mintWrites = durable.writes - before
        val reopened = open()
        val graph = requireNotNull(store.graph(p.id))
        val asDevice = store.endorse(p.id, p.key, passkey.key, PersonaSealingKey(fakeDeviceKey(2).id.compressedPoint()), DeviceRank.Trusted)
        val asDeviceAfterReopen = reopened.endorse(p.id, p.key, passkey.key, PersonaSealingKey(fakeDeviceKey(2).id.compressedPoint()), DeviceRank.Trusted)
        val other = keys.newPersonaKey()
        val control = store.endorse(p.id, p.key, other.id, other.sealingKey, DeviceRank.Trusted)
        assertAll(
            { assertEquals(2, mintWrites, "the mint writes its plan, then the persona and its methods in one write") },
            { assertTrue(graph.committedAsPasskey(passkey.key, setOf("a.example")), "rig: the inception commits the passkey under its rpId") },
            {
                assertEquals(
                    listOf<RecordedRecovery>(RecordedRecovery.Passkey(passkey.key, "a.example", byteArrayOf(9, 9))),
                    reopened.recoveryMethods(p.id),
                    "the write held the rpId and the credential id",
                )
            },
            { assertTrue(refusedAsPasskey(asDevice), "the guard refuses the passkey's key with nothing recorded by hand: $asDevice") },
            { assertTrue(refusedAsPasskey(asDeviceAfterReopen), "and after a reopen: $asDeviceAfterReopen") },
            { assertIs<PersonaWrite.Written<*>>(control, "control: another key is endorsed") },
        )
    }

    /** A P-256 source is committed and recorded as one, with neither an rpId nor a credential id. */
    @Test
    fun mintRecordsAP256MethodToo() = runTest {
        val store = open()
        val method = scheme.generate().id
        val p = store.mint(Random(2), listOf(RecoveryKeySource { RecordedRecovery.P256(method) }))
        val read = open().recoveryMethods(p.id)
        assertAll(
            { assertEquals(listOf<RecordedRecovery>(RecordedRecovery.P256(method)), read) },
            { assertTrue(!requireNotNull(store.graph(p.id)).committedAsPasskey(method, setOf("a.example")), "it is not committed as a passkey") },
        )
    }

    /**
     * A mint whose persona write failed after its key signed is finished by the next one, which
     * records the passkey the first call's source gave, from the plan that call kept. The retry here
     * passes a fresh source, as an app that rebuilt its sources would, and it is never asked: asking
     * it would make a second passkey.
     */
    @Test
    fun aFinishedMintRecordsItsPasskey() = runTest {
        val store = open()
        val passkey = FakePasskey(3, "a.example")
        durable.failWriteAfter(1)
        val failure = assertFailsWith<IllegalStateException> { store.mint(Random(3), listOf(passkeySource(passkey, "a.example"))) }
        // A key whose mint kept its plan is the next mint's, not pending: read it off the key store.
        val unfinished = keys.personaKeyHandles().single()
        val pendingAfterFailure = store.pending()
        var freshAsks = 0
        val fresh = RecoveryKeySource {
            freshAsks++
            RecordedRecovery.Passkey(FakePasskey(30, "a.example").key, "a.example", byteArrayOf(3))
        }
        val p = store.mint(Random(4), listOf(fresh))
        val read = open().recoveryMethods(p.id)
        assertAll(
            { assertEquals(1, durable.failures, "rig: the first mint's persona write failed: ${failure.message}") },
            { assertEquals(emptyList(), pendingAfterFailure, "a planned key is not pending") },
            { assertEquals(unfinished, p.key.handle, "the retry finished the first call's persona, on its key") },
            { assertEquals(0, freshAsks, "and asked no source again") },
            { assertEquals(listOf<RecordedRecovery>(RecordedRecovery.Passkey(passkey.key, "a.example", byteArrayOf(9, 9))), read) },
        )
    }

    /**
     * The passkey a mint committed signs the persona's retirement as its recovery method
     * ([PersonaStore.retireAsRecovery], 8.2), and the store offers it for removal afterwards. A
     * WebAuthn signer composes with the recovery writer as a P-256 one does.
     */
    @Test
    fun aMintedPasskeyRetiresItsPersona() = runTest {
        val store = open()
        val passkey = FakePasskey(4, "a.example")
        val p = store.mint(Random(5), listOf(passkeySource(passkey, "a.example")))
        val byDevice = store.retire(p.id, p.key)
        val retired = assertIs<RetirementOutcome.Retired>(store.retireAsRecovery(p.id, passkey))
        assertAll(
            { assertIs<RetirementOutcome.Refused>(byDevice, "control: the device alone cannot") },
            { assertTrue(requireNotNull(store.graph(p.id)).isRetired, "the passkey retired it") },
            { assertEquals(listOf(passkey.key), retired.recoveryMethodsToOffer) },
        )
    }

    /**
     * A recovery signature the persona's rules drop is a refusal, never a write: here the persona's
     * own passkey, signing from `https://www.a.example`, whose assertion opens the commitment and
     * fails the origin pin. Nothing is kept, the persona is not retired, and the same passkey on its
     * own origin is the control.
     */
    @Test
    fun aRecoverySignatureThatDoesNotCountIsRefused() = runTest {
        val store = open()
        val passkey = FakePasskey(5, "a.example")
        val onSubdomain = FakePasskey(5, "a.example", origin = "https://www.a.example")
        val p = store.mint(Random(7), listOf(passkeySource(passkey, "a.example")))
        val newcomer = keys.newPersonaKey()
        val statementsBefore = requireNotNull(store.graph(p.id)).statements.size
        val endorsed = store.endorseAsRecovery(p.id, onSubdomain, newcomer.id, newcomer.sealingKey, DeviceRank.Trusted)
        val retired = store.retireAsRecovery(p.id, onSubdomain)
        val after = requireNotNull(store.graph(p.id))
        val control = store.retireAsRecovery(p.id, passkey)
        assertAll(
            { assertEquals(onSubdomain.key, passkey.key, "the rig: the same passkey, so its signature opens the commitment") },
            { assertIs<PersonaWrite.Refused>(endorsed, "an endorsement that would not count: $endorsed") },
            { assertIs<RetirementOutcome.Refused>(retired, "a retirement that would not count: $retired") },
            { assertEquals(statementsBefore, after.statements.size, "nothing was kept") },
            { assertTrue(!after.isRetired && !after.isValid(newcomer.id)) },
            { assertIs<RetirementOutcome.Retired>(control, "control: from its own origin it retires the persona") },
        )
    }

    /**
     * A P-256 record is checked against the inception as a passkey's is: one the persona does not
     * commit as a P-256 key is refused, and so is one that would replace a passkey's record of the
     * same key, which would drop the rpId #4105's guard reads. The persona here commits the passkey's
     * key both ways, so only the second check stands between the record and the guard.
     */
    @Test
    fun aP256RecordIsCheckedAndNeverReplacesAPasskey() = runTest {
        val store = open()
        val passkey = FakePasskey(6, "a.example")
        val method = scheme.generate().id
        val sources = listOf(passkeySource(passkey, "a.example"), RecoveryKeySource { RecordedRecovery.P256(passkey.key) }, RecoveryKeySource { RecordedRecovery.P256(method) })
        val p = store.mint(Random(8), sources)
        val minted = store.recoveryMethods(p.id)
        val stranger = assertFailsWith<IllegalArgumentException> { store.recordRecovery(p.id, RecordedRecovery.P256(scheme.generate().id)) }
        val overPasskey = assertFailsWith<IllegalArgumentException> { store.recordRecovery(p.id, RecordedRecovery.P256(passkey.key)) }
        store.recordRecovery(p.id, RecordedRecovery.P256(method))
        assertAll(
            { assertTrue(requireNotNull(store.graph(p.id)).namesARecoveryMethod(passkey.key), "the rig: the inception commits the passkey's key as a P-256 key too") },
            { assertIs<RecordedRecovery.Passkey>(minted.single { it.method == passkey.key }, "the rig: the mint recorded it as a passkey") },
            { assertTrue("commits no P-256" in stranger.message.orEmpty(), stranger.message) },
            { assertTrue("passkey" in overPasskey.message.orEmpty(), overPasskey.message) },
            { assertEquals(minted, store.recoveryMethods(p.id), "the index is as the mint left it; the control records again what it holds") },
        )
    }

    /** The first key is a device, never a recovery method, under either kind. Nothing is signed. */
    @Test
    fun theFirstKeyIsNeverAPasskeyMethod() = runTest {
        val first = keys.newPersonaKey()
        assertFailsWith<IllegalArgumentException> {
            incept(first, listOf(RecoveryKeySource { RecordedRecovery.Passkey(first.id, "a.example", null) }), Random(6), scheme)
        }
        assertEquals(null, first.lastSigned(), "the key signed nothing")
    }

    /** A durable store that counts its writes, and whose write after [failWriteAfter]'s count of good ones can be made to fail. */
    private class CountingWrites : DurableStore {
        private val inner = InMemoryDurableStore()
        private var goodBeforeFailure = -1
        var writes = 0
            private set
        var failures = 0
            private set

        fun failWriteAfter(goodWrites: Int) {
            goodBeforeFailure = goodWrites
        }

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (goodBeforeFailure == 0) {
                goodBeforeFailure = -1
                failures++
                throw IllegalStateException("the test store refused a write")
            }
            if (goodBeforeFailure > 0) goodBeforeFailure--
            writes++
            inner.write(key, bytes)
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }
}
