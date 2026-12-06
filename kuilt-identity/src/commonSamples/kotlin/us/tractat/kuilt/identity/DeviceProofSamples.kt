package us.tractat.kuilt.identity

import kotlin.random.Random

/** @suppress — sample only */
internal suspend fun sampleDeviceProofForAPersona(keys: DeviceKeyStore, secureRandom: Random): DeviceProof {
    // The device holds a persona: its first key, and the graph that names it.
    val key = keys.newPersonaKey()
    val graph = incept(key, recovery = emptyList(), random = secureRandom)

    // About to dial wss://boards.example/board as the persona, over a nonce the server served. The
    // persona is signed with the rest, so nobody on the way can move the proof into another persona.
    val nonce = "a nonce the server served".encodeToByteArray()
    val proof = DeviceProof.sign(key, audience = "https://boards.example", resource = "/board", nonce = nonce, persona = graph.persona)

    // The URL carries the proof alone. The graph goes in the first frame after the upgrade, unless
    // the server already holds it.
    val received = checkNotNull(DeviceProof.decode(proof.wire))
    check(received.persona == graph.persona && received.subject == key.id && received.isSignedBySubject())
    return proof
}

/** @suppress — sample only */
internal suspend fun samplePersonaDeviceProofGate(server: DeviceKeyStore, phone: DeviceKeyStore, secureRandom: Random) {
    // The server's gate reads the persona graphs its rooms keep, and never writes them.
    val personas = PersonaCache.inMemory(bound = 500) // PersonaCache.open on a real server
    val nonces = ProofNonces.create()
    val gate = DeviceProofGate(server, RevocationList.inMemory(), personas, setOf("https://boards.example"), nonces, roomId = "board-1")
    val now = 1_700_000_000_000L

    val key = phone.newPersonaKey()
    val graph = incept(key, recovery = emptyList(), random = secureRandom)

    // First dial. At the upgrade the gate proves the key and spends the nonce; the persona the
    // proof claims is recorded, not yet judged.
    val first = DeviceProof.sign(key, audience = "https://boards.example", resource = "/board", nonce = nonces.issue(), persona = graph.persona)
    val upgraded = gate.verify(first.wire, pass = null, resource = "/board", now = now)
    check(upgraded is DeviceProofVerdict.Proven && upgraded.claimed == graph.persona)

    // The server knows nothing of the persona, so the phone sends its graph in the first frame, and
    // the gate judges the claim against it. A claim the graph does not back is Unproven: a refusal.
    val judged = gate.judgePersona(upgraded, presented = graph.statements, now = now)
    check(judged is PersonaVerdict.Proven && judged.persona == graph.persona)

    // The app admits it, and caches the persona: that is the app's call, never the gate's.
    personas.merge(graph.persona, graph.statements, presenterAdmitted = true, now = now)

    // Later dials present nothing, and the cache decides, revocations it heard included.
    val later = DeviceProof.sign(key, audience = "https://boards.example", resource = "/board", nonce = nonces.issue(), persona = graph.persona)
    val again = gate.verify(later.wire, pass = null, resource = "/board", now = now)
    check(again is DeviceProofVerdict.Proven && gate.judgePersona(again, presented = emptyList(), now = now) is PersonaVerdict.Proven)
}
