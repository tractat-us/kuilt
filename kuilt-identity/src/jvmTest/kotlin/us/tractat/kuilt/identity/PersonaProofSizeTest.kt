package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * How big a persona's proof gets, and how long the hub URL gets, measured on the real writer with
 * real P-256 keys (Task 5.0, #3944). The ruling those sizes settled (spec, Decided 32):
 *
 * - the minimal proof travels as a list of statement wires beside the signed admission proof;
 * - news gets [NEWS_BUDGET] bytes in all, and what does not fit is dropped, never chunked;
 * - a host refuses a minimal proof over [PROOF_CEILING] with a typed reject.
 *
 * Each honest shape's minimal proof must stay under a quarter of the ceiling, so the ceiling only
 * ever refuses a history no honest persona writes without compacting. The URL a hub dial carries must
 * stay under Netty's 4,096-byte initial line.
 *
 * Measured on 2026-12-03, JVM, real P-256 (each statement's own wire, no list framing):
 *
 * | Shape | Graph | Minimal proof |
 * |---|---|---|
 * | fresh | 1 statement | 1 statement, 260 B |
 * | fresh, 2 recovery methods | 1 | 1, 324 B |
 * | 5 devices, star, proving the last added | 5 | 5, 1,812 B |
 * | 5 devices, chain, proving the 5th | 5 | 5, 1,716 B |
 * | the recovery method replaces 50 lost phones, proving the last | 101 | 100, 32,733 B |
 * | the owner adds and revokes 50, proving a device added after | 103 | 103, 37,986 B |
 * | the same, proving a device added before | 103 | 2, 648 B |
 *
 * The hub request line, for a 46-character path: 703 bytes today, 793 with a v2 proof and a
 * persona-to-persona pass, and 861 with a separate persona parameter as well, of 4,096.
 *
 * Not here: a removed key's 1,000 junk revocations. That shape measures how [PersonaGraph.proofFor]
 * answers a host that has seen a junk key, which is a defect of its own (#4047), and its test lands
 * with that fix.
 */
class PersonaProofSizeTest {
    private val keys = InMemoryDeviceKeyStore()

    private fun <S : PersonaStatement> written(write: PersonaWrite<S>): S =
        (write as? PersonaWrite.Written)?.statement ?: fail("expected a written statement, got $write")

    private suspend fun PersonaGraph.with(write: PersonaWrite<*>): PersonaGraph = merge(listOf(written(write)), KeyScheme.P256).graph

    private suspend fun PersonaGraph.endorsing(by: PersonaDeviceKey, key: PersonaDeviceKey): PersonaGraph =
        with(endorse(by, key.id, key.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))

    private suspend fun recoveryMethod(): StatementSigner = DeviceKey.generate().asStatementSigner()

    /** One shape's measurement: the minimal proof for [key], and the graph a host rebuilds from it. */
    private class Measured(val name: String, val graph: PersonaGraph, val key: DidKey, val proof: PersonaProof, val rebuilt: PersonaGraph) {
        override fun toString(): String =
            "$name: graph ${graph.statements.size} statements (${graph.statements.sumOf { it.wire.size }} B), " +
                "minimal proof ${proof.statements.size} statements (${proof.wireSize} B)"
    }

    private suspend fun measure(name: String, graph: PersonaGraph, key: DidKey): Measured {
        val proof = graph.proofFor(key, hostHasSeen = emptySet(), budgetBytes = 0)
        val inception = graph.statements.filterIsInstance<Inception>().single()
        val rebuilt = PersonaGraph.of(inception, KeyScheme.P256)?.merge(proof.statements, KeyScheme.P256)?.graph
            ?: fail("$name: the inception does not verify")
        return Measured(name, graph, key, proof, rebuilt).also { println("PersonaProofSizeTest: $it") }
    }

    @Test
    fun honestMinimalProofsStayWellUnderTheCeiling() = runTest {
        val shapes = ArrayList<Measured>()

        // A fresh persona: the inception alone.
        val fresh = keys.newPersonaKey()
        shapes += measure("fresh", incept(fresh, emptyList(), Random(1)), fresh.id)

        // A fresh persona committing two recovery methods: the inception carries both commitments.
        val guarded = keys.newPersonaKey()
        val methods = listOf(recoveryMethod(), recoveryMethod())
        shapes += measure("fresh, 2 recovery methods", incept(guarded, methods.map { m -> RecoveryKeySource { RecordedRecovery.P256(m.key) } }, Random(2)), guarded.id)

        // Five devices as a star: the first key endorses the other four, and the last added proves.
        val hub = keys.newPersonaKey()
        var star = incept(hub, emptyList(), Random(3))
        var lastOfStar = hub
        repeat(4) {
            val next = keys.newPersonaKey()
            star = star.endorsing(hub, next)
            lastOfStar = next
        }
        shapes += measure("5 devices, star", star, lastOfStar.id)

        // Five devices as a chain: each endorses the next, and the fifth proves.
        val head = keys.newPersonaKey()
        var chain = incept(head, emptyList(), Random(4))
        var lastOfChain = head
        repeat(4) {
            val next = keys.newPersonaKey()
            chain = chain.endorsing(lastOfChain, next)
            lastOfChain = next
        }
        shapes += measure("5 devices, chain", chain, lastOfChain.id)

        // The recovery method replaces 50 lost phones: it endorses each new one and revokes the one before.
        val recovery = recoveryMethod()
        var phone = keys.newPersonaKey()
        var replaced = incept(phone, listOf(RecoveryKeySource { RecordedRecovery.P256(recovery.key) }), Random(5))
        repeat(LOST_PHONES) {
            val next = keys.newPersonaKey()
            replaced = replaced.with(replaced.endorseAsRecovery(recovery, next.id, next.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
            replaced = replaced.with(replaced.revokeAsRecovery(recovery, phone.id))
            phone = next
        }
        shapes += measure("recovery replaces 50 phones", replaced, phone.id)

        // The owner adds a device, then adds and revokes 50 more, then adds one last device.
        val owner = keys.newPersonaKey()
        val before = keys.newPersonaKey()
        var churned = incept(owner, emptyList(), Random(6)).endorsing(owner, before)
        repeat(CHURNED_DEVICES) {
            val passing = keys.newPersonaKey()
            churned = churned.endorsing(owner, passing)
            churned = churned.with(churned.revoke(owner, passing.id))
        }
        val after = keys.newPersonaKey()
        churned = churned.endorsing(owner, after)
        val churnedAfter = measure("owner churns 50, proving a device added after", churned, after.id)
        val churnedBefore = measure("owner churns 50, proving a device added before", churned, before.id)
        shapes += churnedAfter
        shapes += churnedBefore

        assertAll(
            // The rigs: each shape is the history it claims to be, and its proof proves the key.
            { assertEquals(1 + 2 * LOST_PHONES, replaced.statements.size, "the rig: 50 endorsements and 50 revocations by the recovery method") },
            { assertEquals(3 + 2 * CHURNED_DEVICES, churned.statements.size, "the rig: 50 endorsements and 50 revocations by the owner") },
            { assertEquals(5, star.validKeys.size, "the rig: five valid devices in the star") },
            { assertEquals(5, chain.validKeys.size, "the rig: five valid devices in the chain") },
            *shapes.map { m -> { assertTrue(m.graph.isValid(m.key) && m.rebuilt.isValid(m.key), "the rig: $m proves its key valid") } }.toTypedArray(),
            // A minimal proof is the key's causal past, not the whole graph: a device added before the
            // churn carries none of it.
            { assertTrue(churnedBefore.proof.statements.none { it is Revocation }, "a device added before the churn carries no revocation: $churnedBefore") },
            { assertTrue(churnedAfter.proof.statements.size > churnedBefore.proof.statements.size * 10, "the rig: a device added after carries the churn: $churnedAfter") },
            // The ruled limit, with room: a quarter of the ceiling.
            *shapes.map { m -> { assertTrue(m.proof.wireSize <= PROOF_CEILING / 4, "$m is over a quarter of the $PROOF_CEILING-byte ceiling") } }.toTypedArray(),
            // News fills the ruled budget and no more, once the minimal proof fits it.
            *shapes.filter { it.proof.wireSize <= NEWS_BUDGET }.map { m ->
                { assertTrue(m.graph.proofFor(m.key, emptySet(), NEWS_BUDGET).wireSize <= NEWS_BUDGET, "$m: news overruns the $NEWS_BUDGET-byte budget") }
            }.toTypedArray(),
        )
    }

    @Test
    fun hubUrlFitsTheRequestLine() = runTest {
        // What a hub dial carries today (DeviceProofDialer): a v1 device proof and a key-to-key pass.
        val device = DeviceKey.generate()
        val host = DeviceKey.generate()
        val nonce = Random(7).nextBytes(ProofNonces.NONCE_SIZE)
        val v1Proof = DeviceProof.sign(device, AUDIENCE, HUB_PATH, nonce)
        val v1Pass = Grant.issue(host, device.id, GrantScope.Room(ROOM_ID), issuedAt = 1_000, notAfter = Grant.NO_EXPIRY)

        // What 7.1 will carry: a v2 proof, which is v1's fields and the persona id's 32-byte hash, and
        // a persona-to-persona pass.
        val joinerKeys = InMemoryDeviceKeyStore()
        val joinerKey = joinerKeys.newPersonaKey()
        val joiner = incept(joinerKey, emptyList(), Random(8)).persona
        val hostPersona = incept(InMemoryDeviceKeyStore().newPersonaKey(), emptyList(), Random(9)).persona
        val v2Layout = Layout.encode(
            "kuilt/device-proof",
            2,
            listOf(StatementCodec.key(device.id), StatementCodec.text(AUDIENCE), StatementCodec.text(HUB_PATH), nonce, ByteArray(0), joiner.hashBytes()),
        )
        val v2Proof = StatementCodec.signed(device, v2Layout)
        val v2Pass = Grant.issue(
            host,
            GrantAuthority.Persona(hostPersona, host.id),
            GrantSubject.Persona(joiner),
            GrantScope.Room(ROOM_ID),
            issuedAt = 1_000,
            notAfter = Grant.NO_EXPIRY,
        )

        val today = requestLine(v1Proof.wire, v1Pass.wire)
        val v2 = requestLine(v2Proof, v2Pass.wire)
        val v2WithPersona = requestLine(v2Proof, v2Pass.wire, persona = joiner.value)
        println("PersonaProofSizeTest: hub request line, ${HUB_PATH.length}-character path: today ${today.length} B, v2 ${v2.length} B, v2 with a persona parameter ${v2WithPersona.length} B, of $REQUEST_LINE_LIMIT")
        assertAll(
            { assertTrue(v2Proof.size > v1Proof.wire.size, "the rig: the v2 proof carries the persona") },
            { assertTrue(v2Pass.wire.size > v1Pass.wire.size, "the rig: a persona pass names both personas") },
            { assertTrue(today.length < REQUEST_LINE_LIMIT, "today's line is ${today.length} bytes") },
            { assertTrue(v2.length < REQUEST_LINE_LIMIT / 2, "the v2 line is ${v2.length} bytes, past half of $REQUEST_LINE_LIMIT") },
            { assertTrue(v2WithPersona.length < REQUEST_LINE_LIMIT / 2, "the v2 line with a persona parameter is ${v2WithPersona.length} bytes, past half of $REQUEST_LINE_LIMIT") },
        )
    }

    /** The upgrade's request line, as `DeviceProofDialer` builds its query and Netty counts it. */
    private fun requestLine(proof: ByteArray, pass: ByteArray, persona: String? = null): String = buildString {
        append("GET ").append(HUB_PATH)
        append("?kuilt-proof=").append(BASE64.encode(proof))
        append("&kuilt-pass=").append(BASE64.encode(pass))
        if (persona != null) append("&kuilt-persona=").append(persona)
        append(" HTTP/1.1")
    }

    private companion object {
        /** The ruled ceiling on a minimal proof (spec, Decided 32). */
        const val PROOF_CEILING = 256 * 1024

        /** The ruled budget for a proof's news, in all (spec, Decided 32). */
        const val NEWS_BUDGET = 16_384

        /** Netty's default initial-line limit, which a server's request line must fit. */
        const val REQUEST_LINE_LIMIT = 4_096

        const val LOST_PHONES = 50
        const val CHURNED_DEVICES = 50

        const val AUDIENCE = "https://boards.example"
        const val ROOM_ID = "3f2a9c4e-7b1d-4e8a-9f60-2c5d8e1a4b7f"

        /** A 46-character path, as the measurement on #3944 used: a room id and a suffix. */
        const val HUB_PATH = "/board/$ROOM_ID/ws"

        /** The dialer's query encoding: base64url, no padding. */
        val BASE64: Base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    }
}
