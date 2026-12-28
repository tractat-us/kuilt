@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, us.tractat.kuilt.session.SessionInternalApi::class)

package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.InMemoryLoom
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
import us.tractat.kuilt.identity.EphemeralPersona
import us.tractat.kuilt.identity.PersonaSealingKey
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomEntropy
import us.tractat.kuilt.session.RoomFactory
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * What the reference anonymous-rooms rig links its player's two rooms by, on purpose: nothing, for
 * the row itself, or one thing, for a positive control that the row must catch (#4285).
 */
internal enum class AnonymousLink {
    /** The player acts as a fresh `ActAs.Ephemeral` in each room, as anonymous play does. */
    None,

    /** The player acts as one stored persona in both rooms: its persona id, key and device id are the same in each. */
    Persona,

    /** The player acts as its device in both rooms: its device key and device id are the same in each. */
    Device,

    /** A fresh `ActAs.Ephemeral` in each room, but the app joins both with one explicit peer id, sent as given. */
    SharedPeerId,

    /**
     * A fresh `ActAs.Ephemeral` in each room, but over a hub whose links handshake as the device's one
     * hub id rather than the id each room chose, so the hub names the player in each room by its
     * link's id. What a hub carrying two rooms on one link must never do (#4287).
     */
    HubLinkId,
}

/** Which fabric the reference anonymous-rooms rig weaves its rooms over. */
internal enum class AnonymousFabric {
    /** One [InMemoryLoom] per room, fresh in each world: one loom is one flat mesh. */
    InMemory,

    /** A hub: each room hosted over a [MuxServerLoom] of the host's, every joiner over a [MuxClientLoom] link to it. */
    Hub,
}

/**
 * The reference [AnonymousRoomsRig]: [SeamRoomFactory]s on a clock of each world's own that starts at
 * zero, so the two worlds read the same times at the same steps. Fake device 400 hosts both rooms as
 * itself, fake device 401 observes as itself, fake device 402 is the player, and in
 * [AnonymousWorld.TwoDevices] fake device 403 plays room two. Every key, id and seed is fixed, so the
 * two worlds differ only in room two's player.
 *
 * Each device draws its nonces, host run and pass ids from a [RoomEntropy] seeded from
 * [entropySeed] and its index, fresh in each world, so the host and the observer draw the same bytes
 * at the same steps in both (#4324). That is what subtracts a chance match in world A.
 * [worldBEntropySeed] breaks it on purpose, for the control that shows the draws come from the seed.
 *
 * [transcriptsOf] is what a world's co-players received, once the row has played it.
 *
 * [planted] names the values [link] makes the player's rooms share, each with its encodings, for a
 * control to look for among the row's linking values. Empty for [AnonymousLink.None].
 */
internal class ReferenceAnonymousRoomsRig(
    private val scope: TestScope,
    private val link: AnonymousLink,
    private val fabric: AnonymousFabric,
    private val entropySeed: Int = 0,
    private val worldBEntropySeed: Int = entropySeed,
) : AnonymousRoomsRig {
    private val planting = mutableMapOf<String, ByteArray>()
    private val built = mutableMapOf<AnonymousWorld, AnonymousRooms>()

    fun transcriptsOf(world: AnonymousWorld): RoomTranscripts =
        checkNotNull(built[world]) { "rig: the row never built $world" }.let { RoomTranscripts(it.receivedInOne(), it.receivedInTwo()) }

    val planted: Map<String, ByteArray> get() = planting.toMap()

    init {
        require(link != AnonymousLink.HubLinkId || fabric == AnonymousFabric.Hub) { "rig: a hub link id needs the hub" }
    }

    override suspend fun world(world: AnonymousWorld): AnonymousRooms {
        val start = scope.testScheduler.currentTime
        val now: () -> Instant = { Instant.fromEpochMilliseconds(scope.testScheduler.currentTime - start) }
        val clock = object : Clock {
            override fun now(): Instant = now()
        }
        val weaving = Weaving(scope, fabric)
        val seed = if (world == AnonymousWorld.TwoDevices) worldBEntropySeed else entropySeed
        fun factory(device: Int, loom: Loom, store: DeviceKeyStore, actAs: suspend () -> ActAs, deviceId: String) =
            SeamRoomFactory(
                loom, scope.backgroundScope, now, store, actAs = actAs, deviceId = { deviceId },
                entropy = RoomEntropy(Random(ENTROPY_SEED_BASE + seed.toLong() * ENTROPY_SEED_STRIDE + device)),
            )

        val hostOne = RecordingLoom(weaving.hostLoom(ROOM_ONE))
        val hostTwo = RecordingLoom(weaving.hostLoom(ROOM_TWO))
        val observerId: (Rendezvous) -> PeerId = { it.selfId ?: PeerId("observer-device") }
        val observerOne = RecordingLoom(weaving.joinerLoom(ROOM_ONE, OBSERVER_LINK_SEED, observerId))
        val observerTwo = RecordingLoom(weaving.joinerLoom(ROOM_TWO, OBSERVER_LINK_SEED + 1, observerId))
        val host = factory(HOST, RoomRouter(mapOf(ROOM_ONE to hostOne, ROOM_TWO to hostTwo)), fakeKeyStore(HOST, clock), { ActAs.Device }, "host-device-5b8e07c1")
        val observer = factory(OBSERVER, RoomRouter(mapOf(ROOM_ONE to observerOne, ROOM_TWO to observerTwo)), fakeKeyStore(OBSERVER, clock), { ActAs.Device }, "observer-device-7a90e1bd")

        suspend fun player(device: Int, rooms: Map<String, Int>): RoomFactory {
            val linkId = if (link == AnonymousLink.HubLinkId) PeerId("link-${randomHex(device)}") else null
            // The leak: every link handshakes as the device's one hub id, whatever id the room chose.
            val idOf: (Rendezvous) -> PeerId = { rendezvous -> linkId ?: rendezvous.selfId ?: PeerId("player-device-$device") }
            val loom = RoomRouter(rooms.mapValues { (name, seed) -> weaving.joinerLoom(name, seed, idOf) })
            val store = fakeKeyStore(device, clock)
            val deviceId = "player-device-id-$device"
            val mints = Random(device)
            val built = when (link) {
                AnonymousLink.None, AnonymousLink.SharedPeerId, AnonymousLink.HubLinkId ->
                    factory(device, loom, store, { ActAs.Ephemeral(ephemeralOn(store, mints.nextInt())) }, deviceId)
                AnonymousLink.Persona -> {
                    val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
                    val persona = personas.mint(Random(MINT_BASE + device))
                    plant("persona id of device $device", persona.id.value.encodeToByteArray())
                    plant("persona key of device $device", persona.key.id.value.encodeToByteArray())
                    plant("persona key point of device $device", persona.key.id.compressedPoint())
                    plant("persona device id of device $device", persona.localDeviceId.encodeToByteArray())
                    factory(device, loom, store, { ActAs.Persona(persona, personas) }, deviceId)
                }
                AnonymousLink.Device -> {
                    val key = store.deviceKey().id
                    plant("device key of device $device", key.value.encodeToByteArray())
                    plant("device key point of device $device", key.compressedPoint())
                    plant("device id of device $device", deviceId.encodeToByteArray())
                    factory(device, loom, store, { ActAs.Device }, deviceId)
                }
            }
            linkId?.let { plant("hub link id of device $device", it.value.encodeToByteArray()) }
            return if (link == AnonymousLink.SharedPeerId) {
                val chosen = PeerId("app-${randomHex(device)}")
                plant("explicit peer id of device $device", chosen.value.encodeToByteArray())
                built.joiningAs(chosen)
            } else {
                built
            }
        }

        val playerInOne: RoomFactory
        val playerInTwo: RoomFactory
        when (world) {
            AnonymousWorld.OneDevice -> {
                playerInOne = player(PLAYER, mapOf(ROOM_ONE to PLAYER_LINK_SEED, ROOM_TWO to PLAYER_LINK_SEED + 1))
                playerInTwo = playerInOne
            }
            AnonymousWorld.TwoDevices -> {
                playerInOne = player(PLAYER, mapOf(ROOM_ONE to PLAYER_LINK_SEED))
                playerInTwo = player(OTHER_PLAYER, mapOf(ROOM_TWO to PLAYER_LINK_SEED + 1))
            }
        }
        return object : AnonymousRooms {
            override val host: RoomFactory = host
            override val patternOne: Pattern = Pattern(ROOM_ONE)
            override val joinOne: Tag = InMemoryTag(ROOM_ONE)
            override val patternTwo: Pattern = Pattern(ROOM_TWO)
            override val joinTwo: Tag = InMemoryTag(ROOM_TWO)
            override val observer: RoomFactory = observer
            override val playerInOne: RoomFactory = playerInOne
            override val playerInTwo: RoomFactory = playerInTwo

            override fun receivedInOne(): List<ByteArray> = hostOne.received() + observerOne.received()

            override fun receivedInTwo(): List<ByteArray> = hostTwo.received() + observerTwo.received()
        }.also { built[world] = it }
    }

    private fun plant(name: String, bytes: ByteArray) {
        planting[name] = bytes
    }
}

/** The fabric of one world: a fresh [InMemoryLoom] or a fresh hub server, per room. */
private class Weaving(private val scope: TestScope, private val fabric: AnonymousFabric) {
    private val looms = mapOf(ROOM_ONE to InMemoryLoom(), ROOM_TWO to InMemoryLoom())
    private val dispatcher: CoroutineContext = requireNotNull(scope.coroutineContext[ContinuationInterceptor]) { "runTest supplies a dispatcher" }
    private val sources = mapOf(ROOM_ONE to InMemoryConnectionSource(), ROOM_TWO to InMemoryConnectionSource())

    fun hostLoom(room: String): Loom = when (fabric) {
        AnonymousFabric.InMemory -> looms.getValue(room)
        AnonymousFabric.Hub -> MuxServerLoom(
            sources.getValue(room), scope.backgroundScope, PeerId("host-of-$room"), RoomAuthorizer.AllowAll, dispatcher,
            Random(if (room == ROOM_ONE) SERVER_SEED else SERVER_SEED + 1),
        )
    }

    /**
     * A joiner's loom into [room]. On the hub, a link whose base handshakes as [idOf] the rendezvous it
     * is asked to weave: the id the room chose, honestly, and the device's one hub id for
     * [AnonymousLink.HubLinkId]. The in-memory loom presents the id the room chose.
     */
    fun joinerLoom(room: String, seed: Int, idOf: (Rendezvous) -> PeerId): Loom = when (fabric) {
        AnonymousFabric.InMemory -> looms.getValue(room)
        AnonymousFabric.Hub -> {
            val source = sources.getValue(room)
            val base = object : Loom {
                override fun capability(): TransportCapability = testCapability()

                override suspend fun weave(rendezvous: Rendezvous): Seam {
                    val id = idOf(rendezvous)
                    val (serverEnd, clientEnd) = connectionPair()
                    source.offer(serverEnd)
                    return hubMesh(LinkMemory(id), listOf(clientEnd), dispatcher, Random(seed))
                }
            }
            MuxClientLoom(base, Rendezvous.New(Pattern("base")), scope.backgroundScope, ::sessionNameOf)
        }
    }
}

private const val ROOM_ONE = "anonymous-one"
private const val ROOM_TWO = "anonymous-two"

/** Fake device indices: the host, the observer, the player, and room two's player in world B. */
private const val HOST = 400
private const val OBSERVER = 401
private const val PLAYER = 402
private const val OTHER_PLAYER = 403

/** Seeds, disjoint from the device indices above. */
private const val MINT_BASE = 1400
private const val SERVER_SEED = 1410
private const val OBSERVER_LINK_SEED = 1420
private const val PLAYER_LINK_SEED = 1430

/**
 * 16 hex characters fixed for [device], for an id an app or a hub would give it. Random rather than
 * spelled from the index: two ids that differ only in their last digits share all the rest with world
 * B's, which subtracts it, and leaves the comparison too little of the value to name.
 */
private fun randomHex(device: Int): String = Random(ID_SEED_BASE + device).nextBytes(8).toHexString()

private const val ID_SEED_BASE = 1440

/** [RoomEntropy] seeds: a device's is the base, plus the stride times the rig's seed, plus its index. */
private const val ENTROPY_SEED_BASE = 1450L
private const val ENTROPY_SEED_STRIDE = 1000L

/** An ephemeral persona in [store]'s fake scheme, which a room built on [store] checks signatures in. */
private suspend fun ephemeralOn(store: DeviceKeyStore, seed: Int): EphemeralPersona {
    val scheme = store.keyScheme
    return EphemeralPersona.mint(Random(seed), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
}

/** The loom in [rooms] whose room a rendezvous names, for a device in both rooms. */
private class RoomRouter(private val rooms: Map<String, Loom>) : Loom {
    override fun capability(): TransportCapability = testCapability()

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val name = sessionNameOf(rendezvous)
        return checkNotNull(rooms[name]) { "rig: no room named $name" }.weave(rendezvous)
    }
}

private fun sessionNameOf(rendezvous: Rendezvous): String = when (rendezvous) {
    is Rendezvous.New -> rendezvous.pattern.sessionName
    is Rendezvous.Existing -> rendezvous.tag.sessionName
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
