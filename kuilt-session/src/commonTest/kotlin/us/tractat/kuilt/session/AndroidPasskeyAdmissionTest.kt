@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.kotlincrypto.hash.sha2.SHA256
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.PasskeyOrigin
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.RecordedRecovery
import us.tractat.kuilt.identity.RecoveryKeySource
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StatementSignature
import us.tractat.kuilt.identity.StatementSigner
import us.tractat.kuilt.identity.WebAuthnSignature
import us.tractat.kuilt.identity.acceptingPasskeyOrigins
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Instant

/**
 * A phone recovers a persona with a passkey from inside an Android app (#4291), then joins a room as
 * that persona. The passkey's assertion names the app's `android:apk-key-hash:` origin, never
 * `https://<rpId>`, so it counts only where the key store lists that origin: on the phones, which list
 * it, and at a host whose store lists it too. A host that lists nothing refuses the claim, because the
 * new phone's key is valid only through that endorsement.
 */
class AndroidPasskeyAdmissionTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val scheme = FakeKeyScheme(Random(4291))
    private val app = PasskeyOrigin.androidApp(ByteArray(32) { it.toByte() })

    @Test
    fun aHostListingTheAppsOriginAdmitsThePersonaItsPasskeyRecovered() = runTest {
        val phone = recoveredPhone()
        val hostKeys = fakeKeyStore(40, scheme).acceptingPasskeyOrigins(setOf(app))
        val (hosted, joined) = join(phone, hostKeys)
        val admitted = assertIs<Member>(outcome(hosted, joined), "the host seats the new phone")
        assertEquals(phone.persona, admitted.persona, "as the persona")
        joined.leave()
        hosted.leave()
    }

    @Test
    fun aHostListingNothingRefusesIt() = runTest {
        val phone = recoveredPhone()
        val (hosted, joined) = join(phone, fakeKeyStore(40, scheme))
        val failed = assertIs<MembershipEvent.AdmissionFailed>(outcome(hosted, joined), "the host refuses the new phone")
        assertAll(
            { assertEquals(RejectCode.PersonaUnproven, assertIs<AdmissionFailure.Rejected>(failed.reason, "refused, not timed out").code) },
            { assertEquals(emptySet(), hosted.roster.value, "the host seats nobody") },
            { assertEquals(true, phone.actAs.personas.graph(phone.persona)?.isValid(phone.actAs.persona.key.id), "rig: the phone holds its key valid") },
        )
        joined.leave()
        hosted.leave()
    }

    /** Whichever comes first: the member [hosted] seats, or the failure [joined] reports. */
    private suspend fun TestScope.outcome(hosted: Room, joined: Room): Any {
        val decided = CompletableDeferred<Any>()
        backgroundScope.launch { decided.complete(hosted.roster.first { it.size == 1 }.single()) }
        backgroundScope.launch { decided.complete(joined.events.first { it is MembershipEvent.AdmissionFailed }) }
        return decided.await()
    }

    /** A new phone: its key store, the persona it recovered, and how it acts as that persona. */
    private class Phone(val keys: DeviceKeyStore, val persona: PersonaId, val actAs: ActAs.Persona)

    private suspend fun recoveredPhone(): Phone {
        val passkey = scheme.key(5)
        val oldKeys = fakeKeyStore(20, scheme).acceptingPasskeyOrigins(setOf(app))
        val old = PersonaStore.open(InMemoryDurableStore(), oldKeys)
        val minted = old.mint(Random(1), listOf(RecoveryKeySource { RecordedRecovery.Passkey(passkey.id, RP_ID, byteArrayOf(9)) }))

        val newKeys = fakeKeyStore(21, scheme).acceptingPasskeyOrigins(setOf(app))
        val newPhone = PersonaStore.open(InMemoryDurableStore(), newKeys)
        val key = newKeys.newPersonaKey()
        val endorsed = old.endorseAsRecovery(minted.id, AppPasskey(passkey, app), key.id, key.sealingKey, DeviceRank.Trusted)
        assertIs<PersonaWrite.Written<*>>(endorsed, "rig: the old phone keeps the app passkey's endorsement")
        val held = checkNotNull(newPhone.adopt(key, checkNotNull(old.graph(minted.id)))) { "rig: the new phone adopts the persona" }
        return Phone(newKeys, minted.id, ActAs.Persona(held, newPhone))
    }

    private suspend fun TestScope.join(phone: Phone, hostKeys: DeviceKeyStore): Pair<Room, Room> {
        val loom = InMemoryLoom()
        val admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64, hostKeys))
        val hosted = SeamHostRoomFactory(loom, backgroundScope, clock, hostKeys, actAs = { ActAs.Device }).host(Pattern("table"), admission = admission)
        val joined = SeamRoomFactory(loom, backgroundScope, clock, phone.keys, actAs = { phone.actAs }, deviceId = { "new-phone" })
            .join(InMemoryTag("table"), memberName = "Guest")
        return hosted to joined
    }

    /**
     * A passkey signing from inside the Android app [origin] names: its authenticator signs
     * `authenticatorData ‖ SHA-256(clientDataJSON)` with [device], DER-encoded, as a real one does, and
     * the client data names [origin], as Credential Manager writes it.
     */
    private class AppPasskey(private val device: DeviceKey, private val origin: PasskeyOrigin) : StatementSigner {
        override val key: DidKey get() = device.id

        override suspend fun sign(layout: ByteArray): StatementSignature {
            val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(SHA256().digest(layout))
            val authenticatorData = SHA256().digest(RP_ID.encodeToByteArray()) + byteArrayOf(0x01, 0, 0, 0, 0)
            val clientData = """{"type":"webauthn.get","challenge":"$challenge","origin":"${origin.value}"}""".encodeToByteArray()
            val raw = device.sign(authenticatorData + SHA256().digest(clientData))
            return WebAuthnSignature(RP_ID, authenticatorData, clientData, der(raw)).toStatementSignature(key)
        }

        private fun der(raw: ByteArray): ByteArray {
            fun integer(scalar: ByteArray): ByteArray {
                var magnitude = scalar.dropWhile { it == 0.toByte() }.toByteArray()
                if (magnitude.isEmpty()) magnitude = byteArrayOf(0)
                if (magnitude[0].toInt() and 0x80 != 0) magnitude = byteArrayOf(0) + magnitude
                return byteArrayOf(0x02, magnitude.size.toByte()) + magnitude
            }
            val body = integer(raw.copyOfRange(0, 32)) + integer(raw.copyOfRange(32, 64))
            return byteArrayOf(0x30, body.size.toByte()) + body
        }
    }

    private companion object {
        const val RP_ID = "board.example"
    }
}
