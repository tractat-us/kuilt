@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.conformance

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.Inception
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomFactory
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import kotlin.random.Random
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
}

/**
 * The reference two-persona rig: [SeamRoomFactory]s over an [InMemoryLoom] per room, on the test's
 * clock. Room one is hosted by fake device 310 and room two by 311. Fake device 300 mints personas A
 * and B in one persona store and joins as each. Fake device 301 is the unrelated device: it mints a
 * persona of its own and joins both rooms as it, so it sends every constant a persona sends. Each role
 * weaves through a loom that records every frame its seams send, so a capture is exactly what that
 * role handed the fabric.
 *
 * [planted] is the value [link] makes the two personas share, as it travels (a raw salt as hex), for a
 * control to look for in the row's red; `null` for [TwoPersonaLink.None].
 */
internal class ReferenceTwoPersonaRig(
    private val rig: TwoPersonaRig,
    val planted: String?,
) : TwoPersonaRig by rig

/** Builds the [ReferenceTwoPersonaRig], linking its personas by [link]. */
internal suspend fun TestScope.referenceTwoPersonaRig(link: TwoPersonaLink = TwoPersonaLink.None): ReferenceTwoPersonaRig {
    val clock: () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
    // One loom per room: a flat InMemoryLoom cross-admits two rooms' members.
    val loomOne = InMemoryLoom()
    val loomTwo = InMemoryLoom()
    fun factory(loom: Loom, store: DeviceKeyStore, actAs: ActAs, deviceId: String) =
        SeamRoomFactory(loom, backgroundScope, clock, store, actAs = { actAs }, deviceId = { deviceId })

    val device = fakeKeyStore(300)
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
        TwoPersonaLink.None, TwoPersonaLink.SharedPeerId, TwoPersonaLink.SharedSalt -> minted
    }
    val personaA = personas.held(mintedA.id)
    val personaB = personas.held(mintedB.id)
    when (link) {
        TwoPersonaLink.SharedDeviceId -> check(personaA.localDeviceId == personaB.localDeviceId) {
            "rig: the rewritten store sends one device id for both personas: ${personaA.localDeviceId}, ${personaB.localDeviceId}"
        }
        TwoPersonaLink.None, TwoPersonaLink.SharedPeerId, TwoPersonaLink.SharedSalt -> check(personaA.localDeviceId != personaB.localDeviceId) {
            "rig: the persona store gave A and B one device id, ${personaA.localDeviceId}"
        }
    }

    val sentA = Capture()
    val sentB = Capture()
    val sentC = Capture()
    // The device as itself: an id the personas' rooms must never send, since they never call the provider.
    val deviceAsItself = "d2f1c9a07e3b4c58"
    val asA = factory(CapturingLoom(loomOne, sentA), device, ActAs.Persona(personaA, personas), deviceAsItself)
    val asB = factory(CapturingLoom(loomTwo, sentB), device, ActAs.Persona(personaB, personas), deviceAsItself)
    val sharedPeerId = PeerId("kp-one-id-for-two-personas")
    val other = fakeKeyStore(301)
    val otherPersonas = PersonaStore.open(InMemoryDurableStore(), other, other.keyScheme)
    val otherActs = ActAs.Persona(otherPersonas.mint(Random(MINT_UNRELATED)), otherPersonas)
    val rig = object : TwoPersonaRig {
        override val hostOne: RoomFactory = factory(loomOne, fakeKeyStore(310), ActAs.Device, "5b8e07c1a94f3d26")
        override val patternOne: Pattern = Pattern(ROOM_ONE)
        override val joinOne: Tag = InMemoryTag(ROOM_ONE)
        override val hostTwo: RoomFactory = factory(loomTwo, fakeKeyStore(311), ActAs.Device, "e46a1f9c02d7b835")
        override val patternTwo: Pattern = Pattern(ROOM_TWO)
        override val joinTwo: Tag = InMemoryTag(ROOM_TWO)
        override val asPersonaA: RoomFactory = if (link == TwoPersonaLink.SharedPeerId) asA.joiningAs(sharedPeerId) else asA
        override val personaA: PersonaId = personaA.id
        override val asPersonaB: RoomFactory = if (link == TwoPersonaLink.SharedPeerId) asB.joiningAs(sharedPeerId) else asB
        override val personaB: PersonaId = personaB.id
        override val unrelated: RoomFactory =
            factory(CapturingLoom(ByRoom(mapOf(ROOM_ONE to loomOne, ROOM_TWO to loomTwo)), sentC), other, otherActs, "7a90e1bd33c04f12")

        override fun sentAsA(): List<ByteArray> = sentA.frames()

        override fun sentAsB(): List<ByteArray> = sentB.frames()

        override fun sentByUnrelated(): List<ByteArray> = sentC.frames()
    }
    val planted = when (link) {
        TwoPersonaLink.None -> null
        TwoPersonaLink.SharedDeviceId -> personaA.localDeviceId
        TwoPersonaLink.SharedPeerId -> sharedPeerId.value
        TwoPersonaLink.SharedSalt -> personas.salt(personaA.id).also { salt ->
            check(salt == personas.salt(personaB.id)) { "rig: A and B were minted from one seed but carry two salts" }
        }
    }
    return ReferenceTwoPersonaRig(rig, planted)
}

private const val ROOM_ONE = "two-personas-one"
private const val ROOM_TWO = "two-personas-two"

/** The loom in [rooms] whose room a rendezvous names, for the device that joins both. */
private class ByRoom(private val rooms: Map<String, Loom>) : Loom {
    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val name = when (rendezvous) {
            is Rendezvous.New -> rendezvous.pattern.sessionName
            is Rendezvous.Existing -> rendezvous.tag.sessionName
        }
        return checkNotNull(rooms[name]) { "rig: no room named $name" }.weave(rendezvous)
    }
}

/** Mint seeds, disjoint from every `fakeKeyStore` index this rig uses (300, 301, 310, 311). */
private const val MINT_A = 1300
private const val MINT_B = 1301
private const val MINT_UNRELATED = 1302

/** [id]'s inception salt, as hex. */
private fun PersonaStore.salt(id: PersonaId): String =
    checkNotNull(graph(id)) { "rig: the store holds $id" }.statements.filterIsInstance<Inception>().single().salt.toHexString()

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
 */
private class CapturingLoom(private val inner: Loom, private val capture: Capture) : Loom by inner {
    override suspend fun weave(rendezvous: Rendezvous): Seam = CapturingSeam(inner.weave(rendezvous), capture)

    override suspend fun host(pattern: Pattern): Seam = weave(Rendezvous.New(pattern))

    override suspend fun join(tag: Tag): Seam = weave(Rendezvous.Existing(tag))
}

/** [inner], recording each frame it is asked to send before handing it on. */
private class CapturingSeam(private val inner: Seam, private val capture: Capture) : Seam by inner {
    override suspend fun broadcast(payload: ByteArray) {
        capture.add(payload)
        inner.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        capture.add(payload)
        inner.sendTo(peer, payload)
    }
}
