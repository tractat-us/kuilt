@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.conformance

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.Inception
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomFactory
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * What the reference two-persona rig links its two personas by, on purpose: nothing, for the row
 * itself, or one thing, for a positive control that the row must catch.
 */
internal enum class TwoPersonaLink {
    /** The rig as an app would build it: the personas share the device and nothing else. */
    None,

    /**
     * Both personas send one device id: the persona store's bytes are rewritten so B's
     * `localDeviceId` is A's, the one state no persona store mints.
     */
    SharedDeviceId,

    /** Both personas join with one explicit peer id, which [SeamRoomFactory.join] sends as given. */
    SharedPeerId,

    /**
     * Both personas are minted from one seed, so both inceptions carry one 16-byte salt: what a mint
     * reusing its randomness across personas would send.
     */
    SharedSalt,

    /**
     * Once B's link has dropped, every Proof B's room sends on its way back in also carries the pass
     * naming persona A that the device's one key store holds: what a room whose pass filter let another
     * persona's pass through would send (#4206). The store holds that pass in every rig, since A and B
     * share it; only this one presents it from B, and only on the way back in.
     */
    PresentsTheOtherPersonasPass,
}

/**
 * The reference two-persona rig: [SeamRoomFactory]s on the test's clock, each room hosted over a
 * [MuxServerLoom] of its own and joined over [MuxClientLoom]s, so a joiner's link can drop and heal in
 * place, as the reference return harness's do (#4206). Fake device 310 hosts both rooms, with one key
 * store, as [TwoPersonaRig] asks. Fake device 300 mints personas A and B in one persona store and joins as each. Fake
 * device 301 is the unrelated device: it mints a persona of its own and joins both rooms as it, so it
 * sends every constant a persona sends. Each role weaves through a loom that records every frame its
 * seams send, so a capture is exactly what that role handed the fabric.
 *
 * Every joiner room rides a link of its own ([Link]): A's into room one, B's into room two, and one
 * of the unrelated device's into each. [TwoPersonaRig.drop] closes a role's links and holds them down,
 * [TwoPersonaRig.restore] lets them back, and the room's own re-weave heals them.
 *
 * [planted] is the value [link] makes the two personas share, as it travels (a raw salt as hex, the
 * key a leaked pass names as hex), for a control to look for in the row's red; `null` for [TwoPersonaLink.None],
 * and for [TwoPersonaLink.PresentsTheOtherPersonasPass] until B's room has presented A's pass.
 * [leakMisses] counts the Proofs that leak should have rewritten and could not, because the device's
 * store held no pass naming persona A then: a Proof the rig sent as an honest room would. The leak
 * runs inside the room's send, which logs and drops a throw, so a miss is counted rather than thrown.
 */
internal class ReferenceTwoPersonaRig(
    private val rig: TwoPersonaRig,
    private val plantedNow: () -> String?,
    private val missesNow: () -> Int,
) : TwoPersonaRig by rig {
    val planted: String? get() = plantedNow()

    val leakMisses: Int get() = missesNow()
}

/** Builds the [ReferenceTwoPersonaRig], linking its personas by [link]. */
internal suspend fun TestScope.referenceTwoPersonaRig(link: TwoPersonaLink = TwoPersonaLink.None): ReferenceTwoPersonaRig {
    val clock: () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
    // The stores that keep passes judge them on the test's clock: on the system clock, a pass dated near
    // 0 reads as long run out, so keeping one drops every other (fakeKeyStore's KDoc), and A's pass
    // was gone from the device's store by the time B came back in.
    val virtualClock = object : Clock {
        override fun now(): Instant = clock()
    }
    val dispatcher =requireNotNull(coroutineContext[ContinuationInterceptor]) { "runTest supplies a dispatcher" }
    // One server per room, each its own host's: rooms on one flat loom would cross-admit their members.
    val sourceOne = InMemoryConnectionSource()
    val sourceTwo = InMemoryConnectionSource()
    val serverOne = MuxServerLoom(sourceOne, backgroundScope, PeerId("host-one"), RoomAuthorizer.AllowAll, dispatcher, Random(SERVER_ONE_SEED))
    val serverTwo = MuxServerLoom(sourceTwo, backgroundScope, PeerId("host-two"), RoomAuthorizer.AllowAll, dispatcher, Random(SERVER_TWO_SEED))
    val seeds = atomic(LINK_SEED_BASE)
    fun link(source: InMemoryConnectionSource) = Link(source, backgroundScope, dispatcher) { seeds.getAndIncrement() }
    val linkA = link(sourceOne)
    val linkB = link(sourceTwo)
    val linkCOne = link(sourceOne)
    val linkCTwo = link(sourceTwo)
    fun factory(loom: Loom, store: DeviceKeyStore, actAs: ActAs, deviceId: String) =
        SeamRoomFactory(loom, backgroundScope, clock, store, actAs = { actAs }, deviceId = { deviceId }, heartbeatConfig = REFERENCE_JOINER_HEARTBEAT)

    val device = fakeKeyStore(300, virtualClock)
    val storeKey = StoreKey("rig.two-personas")
    val durable = InMemoryDurableStore()
    val minted = PersonaStore.open(durable, device, device.keyScheme, storeKey)
    // Mint seeds are disjoint from every fakeKeyStore index: a store's persona keys are drawn from
    // Random(index), so a mint seeded with one would share its salt with that store's first key.
    val mintedA = minted.mint(Random(MINT_A))
    val mintedB = minted.mint(Random(if (link == TwoPersonaLink.SharedSalt) MINT_A else MINT_B))
    val personas = when (link) {
        TwoPersonaLink.SharedDeviceId -> {
            val bytes = checkNotNull(durable.read(storeKey)) { "rig: the persona store wrote its personas" }
            val copy = InMemoryDurableStore()
            copy.write(storeKey, bytes.replacingOnce(mintedB.localDeviceId, mintedA.localDeviceId))
            PersonaStore.open(copy, device, device.keyScheme, storeKey)
        }
        TwoPersonaLink.None, TwoPersonaLink.SharedPeerId, TwoPersonaLink.SharedSalt, TwoPersonaLink.PresentsTheOtherPersonasPass -> minted
    }
    val personaA = personas.held(mintedA.id)
    val personaB = personas.held(mintedB.id)
    when (link) {
        TwoPersonaLink.SharedDeviceId -> check(personaA.localDeviceId == personaB.localDeviceId) {
            "rig: the rewritten store sends one device id for both personas: ${personaA.localDeviceId}, ${personaB.localDeviceId}"
        }
        TwoPersonaLink.None, TwoPersonaLink.SharedPeerId, TwoPersonaLink.SharedSalt, TwoPersonaLink.PresentsTheOtherPersonasPass ->
            check(personaA.localDeviceId != personaB.localDeviceId) { "rig: the persona store gave A and B one device id, ${personaA.localDeviceId}" }
    }

    // One host device for both rooms, each room on a server of its own: the pass it hands A in room one
    // is then issued by the host B returns to, so only its subject keeps it from B (#4206).
    val hostStore = fakeKeyStore(310, virtualClock)
    val sentA = Capture()
    val sentB = Capture()
    val sentC = Capture()
    // The device as itself: an id the personas' rooms must never send, since they never call the provider.
    val deviceAsItself = "d2f1c9a07e3b4c58"
    val asA = factory(CapturingLoom(linkA.loom, sentA), device, ActAs.Persona(personaA, personas), deviceAsItself)
    // The leak sits above the capture, so what it adds is captured as B's room sent it.
    val leak = if (link == TwoPersonaLink.PresentsTheOtherPersonasPass) OtherPersonasPass(device, personaA, personas.inceptionHash(personaA.id)) else null
    val loomB: Loom = CapturingLoom(linkB.loom, sentB).let { captured -> leak?.over(captured) ?: captured }
    val asB = factory(loomB, device, ActAs.Persona(personaB, personas), deviceAsItself)
    val sharedPeerId = PeerId("kp-one-id-for-two-personas")
    val other = fakeKeyStore(301, virtualClock)
    val otherPersonas = PersonaStore.open(InMemoryDurableStore(), other, other.keyScheme)
    val otherActs = ActAs.Persona(otherPersonas.mint(Random(MINT_UNRELATED)), otherPersonas)
    val rig = object : TwoPersonaRig {
        override val hostOne: RoomFactory = factory(serverOne, hostStore, ActAs.Device, HOST_DEVICE_ID)
        override val patternOne: Pattern = Pattern(ROOM_ONE)
        override val joinOne: Tag = InMemoryTag(ROOM_ONE)
        override val hostTwo: RoomFactory = factory(serverTwo, hostStore, ActAs.Device, HOST_DEVICE_ID)
        override val patternTwo: Pattern = Pattern(ROOM_TWO)
        override val joinTwo: Tag = InMemoryTag(ROOM_TWO)
        override val asPersonaA: RoomFactory = if (link == TwoPersonaLink.SharedPeerId) asA.joiningAs(sharedPeerId) else asA
        override val personaA: PersonaId = personaA.id
        override val asPersonaB: RoomFactory = if (link == TwoPersonaLink.SharedPeerId) asB.joiningAs(sharedPeerId) else asB
        override val personaB: PersonaId = personaB.id
        override val unrelated: RoomFactory =
            factory(CapturingLoom(ByRoom(mapOf(ROOM_ONE to linkCOne.loom, ROOM_TWO to linkCTwo.loom)), sentC), other, otherActs, "7a90e1bd33c04f12")

        override fun sentAsA(): List<ByteArray> = sentA.frames()

        override fun sentAsB(): List<ByteArray> = sentB.frames()

        override fun sentByUnrelated(): List<ByteArray> = sentC.frames()

        private fun linksOf(role: TwoPersonaRole): List<Link> = when (role) {
            TwoPersonaRole.PersonaA -> listOf(linkA)
            TwoPersonaRole.PersonaB -> listOf(linkB)
            TwoPersonaRole.Unrelated -> listOf(linkCOne, linkCTwo)
        }

        override suspend fun drop(role: TwoPersonaRole) {
            if (role == TwoPersonaRole.PersonaB) leak?.arm()
            linksOf(role).forEach { it.drop() }
        }

        override suspend fun restore(role: TwoPersonaRole) = linksOf(role).forEach { it.restore() }

        override fun heals(role: TwoPersonaRole): Int = linksOf(role).sumOf { it.heals() }

        override suspend fun heldByTheDevice(): List<Grant> = device.grants()
    }
    val planted: String? = when (link) {
        TwoPersonaLink.None, TwoPersonaLink.PresentsTheOtherPersonasPass -> null
        TwoPersonaLink.SharedDeviceId -> personaA.localDeviceId
        TwoPersonaLink.SharedPeerId -> sharedPeerId.value
        TwoPersonaLink.SharedSalt -> personas.salt(personaA.id).also { salt ->
            check(salt == personas.salt(personaB.id)) { "rig: A and B were minted from one seed but carry two salts" }
        }
    }
    return ReferenceTwoPersonaRig(rig, plantedNow = { planted ?: leak?.presented() }, missesNow = { leak?.misses() ?: 0 })
}

private const val ROOM_ONE = "two-personas-one"
private const val ROOM_TWO = "two-personas-two"

/** The loom in [rooms] whose room a rendezvous names, for the device that joins both. */
private class ByRoom(private val rooms: Map<String, Loom>) : Loom {
    override fun capability(): TransportCapability = testCapability()

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val name = sessionNameOf(rendezvous)
        return checkNotNull(rooms[name]) { "rig: no room named $name" }.weave(rendezvous)
    }
}

/** The host device's id, which its rooms, acting as the device, send. */
private const val HOST_DEVICE_ID = "5b8e07c1a94f3d26"

/** Mint seeds, disjoint from every `fakeKeyStore` index this rig uses (300, 301, 310). */
private const val MINT_A = 1300
private const val MINT_B = 1301
private const val MINT_UNRELATED = 1302

/** Nonce seeds for the two servers and the links' meshes, below every room's framing. */
private const val SERVER_ONE_SEED = 1310
private const val SERVER_TWO_SEED = 1311
private const val LINK_SEED_BASE = 1320

/** A compressed key point's size: its sign byte, then 32 bytes of x. */
private const val KEY_POINT_BYTES = 33

/**
 * One device's link into one room: a [MuxClientLoom] over a base that dials the room's server afresh
 * on each weave, under the id the room chose. [drop] closes the base and holds it down, so every
 * re-weave fails until [restore]; the room's next re-weave after that heals its seam in place.
 */
private class Link(
    private val source: InMemoryConnectionSource,
    scope: CoroutineScope,
    private val dispatcher: CoroutineContext,
    private val seed: () -> Int,
) {
    // Atomics: the rig is driven from the test body and read from the rooms' own coroutines.
    private val down = atomic(false)
    private val weaves = atomic(0)

    private val base = object : Loom {
        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            check(!down.value) { "the reference two-persona rig holds this link down" }
            val id = checkNotNull(rendezvous.selfId) { "rig: every joiner room here presents an id of its own" }
            val (serverEnd, clientEnd) = connectionPair()
            source.offer(serverEnd)
            weaves.incrementAndGet()
            return hubMesh(LinkMemory(id), listOf(clientEnd), dispatcher, Random(seed()))
        }
    }

    val loom = MuxClientLoom(base, Rendezvous.New(Pattern("base")), scope, ::sessionNameOf)

    /** The base weaves after the first: each one a heal its room asked for. */
    fun heals(): Int = (weaves.value - 1).coerceAtLeast(0)

    suspend fun drop() {
        down.value = true
        loom.closeBase()
    }

    fun restore() {
        down.value = false
    }
}

private fun sessionNameOf(rendezvous: Rendezvous): String = when (rendezvous) {
    is Rendezvous.New -> rendezvous.pattern.sessionName
    is Rendezvous.Existing -> rendezvous.tag.sessionName
}

/**
 * The leak [TwoPersonaLink.PresentsTheOtherPersonasPass] plants: once [arm]ed, every Proof a seam of
 * [over] sends also carries each pass [store] holds naming [personaA] or its key on this device. It
 * rewrites nothing before then, so B's first admission is what an honest room sends. A Proof it should
 * rewrite while the store holds no such pass goes out as it is and is counted ([misses]): the rewrite
 * runs inside the room's send, which would log and drop a throw.
 */
private class OtherPersonasPass(private val store: DeviceKeyStore, private val personaA: StoredPersona, private val personaHash: ByteArray) {
    private val armed = atomic(false)
    private val leaked = atomic<String?>(null)
    private val missed = atomic(0)

    fun arm() {
        armed.value = true
    }

    /**
     * What the first of A's passes a Proof carried names, as hex: persona A's inception hash, or A's key
     * less its first byte. `null` before a Proof carried one.
     */
    fun presented(): String? = leaked.value

    /** How many Proofs went out unrewritten after [arm], for want of a pass naming persona A. */
    fun misses(): Int = missed.value

    fun over(loom: Loom): Loom = object : Loom by loom {
        // Delegation forwards `host` and `join` to [loom]'s own, which would weave past this override.
        override suspend fun host(pattern: Pattern): Seam = weave(Rendezvous.New(pattern))

        override suspend fun join(tag: Tag): Seam = weave(Rendezvous.Existing(tag))

        // A re-weave is answered with the wrapper the room already holds, as [CapturingLoom] does.
        override suspend fun weave(rendezvous: Rendezvous): Seam {
            val seam = loom.weave(rendezvous)
            return lock.withLock { wrapped.firstOrNull { it.inner === seam } ?: Rewriting(seam).also { wrapped += it } }
        }
    }

    private val lock = reentrantLock()
    private val wrapped = mutableListOf<Rewriting>()

    private inner class Rewriting(val inner: Seam) : Seam by inner {
        override suspend fun sendTo(peer: PeerId, payload: ByteArray) = inner.sendTo(peer, rewrite(payload))

        override suspend fun broadcast(payload: ByteArray) = inner.broadcast(rewrite(payload))
    }

    private suspend fun rewrite(payload: ByteArray): ByteArray {
        if (!armed.value) return payload
        val proof = AdmitMessage.decode(payload) as? AdmitMessage.Proof ?: return payload
        val named = setOf(GrantSubject.Persona(personaA.id), GrantSubject.Key(personaA.key.id))
        val passes = store.grants().filter { it.subject in named }
        if (passes.isEmpty()) {
            missed.incrementAndGet()
            return payload
        }
        // What A's pass carries that only A sends otherwise is its subject: persona A's inception hash,
        // or A's key on this device. Its id and signature are no use as a marker, since a host renews
        // the pass at A's own return, so the one B presents is not the one A did. A key's first byte is
        // its point's sign, which the unrelated device's key may share, so its marker is the 32 after.
        val marker = when (val subject = passes.first().subject) {
            is GrantSubject.Persona -> personaHash.toHexString()
            is GrantSubject.Key -> subject.key.compressedPoint().copyOfRange(1, KEY_POINT_BYTES).toHexString()
        }
        leaked.compareAndSet(null, marker)
        return AdmitMessage.encode(AdmitMessage.Proof(proof.statement, proof.grants + passes.map(Grant::wire), proof.personaStatements))
    }
}

/** [id]'s inception salt, as hex. */
private fun PersonaStore.salt(id: PersonaId): String =
    checkNotNull(graph(id)) { "rig: the store holds $id" }.statements.filterIsInstance<Inception>().single().salt.toHexString()

/** The hash of [id]'s inception, which [id] spells and a pass naming the persona carries. */
private fun PersonaStore.inceptionHash(id: PersonaId): ByteArray =
    checkNotNull(graph(id)) { "rig: the store holds $id" }.statements.filterIsInstance<Inception>().single().hash.bytes

private fun PersonaStore.held(id: PersonaId): StoredPersona = personas().single { it.id == id }

/** These bytes with the one ASCII occurrence of [from] replaced by [to], which is as long. */
private fun ByteArray.replacingOnce(from: String, to: String): ByteArray {
    val needle = from.encodeToByteArray()
    val with = to.encodeToByteArray()
    check(needle.size == with.size) { "rig: $from and $to differ in length" }
    val at = (0..size - needle.size).filter { i -> needle.indices.all { this[i + it] == needle[it] } }
    check(at.size == 1) { "rig: expected $from once in the persona store's bytes, found it ${at.size} times" }
    return copyOf().also { with.copyInto(it, destinationOffset = at.single()) }
}

/** [SeamRoomFactory.join] with an explicit [peerId], for the shared-peer-id control. */
private fun SeamRoomFactory.joiningAs(peerId: PeerId): RoomFactory {
    val factory = this
    return object : RoomFactory {
        override suspend fun host(pattern: Pattern, memberName: String?, roomId: RoomId?, admission: HostAdmission): Room =
            factory.host(pattern, memberName, roomId, admission)

        override suspend fun join(tag: Tag, memberName: String?): Room = factory.join(tag, memberName, peerId)
    }
}

/** Every frame a role's seams sent, in order; guarded, since a seam may send from any thread. */
private class Capture {
    private val lock = reentrantLock()
    private val sent = mutableListOf<ByteArray>()

    fun add(bytes: ByteArray): Unit = lock.withLock { sent += bytes.copyOf() }

    fun frames(): List<ByteArray> = lock.withLock { sent.map { it.copyOf() } }
}

/**
 * [inner], with every seam it weaves recording what it sends into [capture]. `host` and `join` are
 * overridden too, since delegation would otherwise forward them past [weave].
 *
 * A room's re-weave is handed the seam it already holds, healed in place, so a seam [inner] has woven
 * before is answered with the wrapper it got then: the room's reconnect checks it is handed back its
 * own seam.
 */
private class CapturingLoom(private val inner: Loom, private val capture: Capture) : Loom by inner {
    private val lock = reentrantLock()
    private val wrapped = mutableListOf<CapturingSeam>()

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val seam = inner.weave(rendezvous)
        return lock.withLock { wrapped.firstOrNull { it.inner === seam } ?: CapturingSeam(seam, capture).also { wrapped += it } }
    }

    override suspend fun host(pattern: Pattern): Seam = weave(Rendezvous.New(pattern))

    override suspend fun join(tag: Tag): Seam = weave(Rendezvous.Existing(tag))
}

/** [inner], recording each frame it is asked to send before handing it on. */
private class CapturingSeam(val inner: Seam, private val capture: Capture) : Seam by inner {
    override suspend fun broadcast(payload: ByteArray) {
        capture.add(payload)
        inner.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        capture.add(payload)
        inner.sendTo(peer, payload)
    }
}
