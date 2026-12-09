@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.conformance

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.revoke
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomFactory
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.store.InMemoryDurableStore
import kotlin.random.Random
import kotlin.time.Instant

/**
 * The reference persona rig: [SeamRoomFactory]s over one [InMemoryLoom], on the test's clock. The host
 * is fake device 100, each device room a fake device of its own from 101, and the persona rooms fake
 * device 200, which mints the persona in an in-memory [PersonaStore] before any room acts as it, and
 * endorses fake device 201, the sibling, whose own store adopts the persona as it stood then.
 */
internal suspend fun TestScope.referencePersonaHarness(
    twoPersonas: TwoPersonaCapture? = null,
    anonymousRooms: AnonymousRoomsCapture? = null,
): PersonaHarness {
    val clock: () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
    val loom = InMemoryLoom()
    fun factory(store: DeviceKeyStore, actAs: ActAs, device: Int) =
        SeamRoomFactory(loom, backgroundScope, clock, store, actAs = { actAs }, deviceId = { "device-$device" })
    val personaStore = fakeKeyStore(200)
    val personas = PersonaStore.open(InMemoryDurableStore(), personaStore, personaStore.keyScheme)
    val persona = personas.mint(Random(200))
    val siblingStore = fakeKeyStore(201)
    val siblingKey = siblingStore.newPersonaKey()
    val endorsed = personas.endorse(persona.id, persona.key, siblingKey.id, siblingKey.sealingKey, DeviceRank.Trusted)
    check(endorsed is PersonaWrite.Written<*>) { "rig: the persona device endorses the sibling: $endorsed" }
    val siblingPersonas = PersonaStore.open(InMemoryDurableStore(), siblingStore, siblingStore.keyScheme)
    val onSibling = checkNotNull(siblingPersonas.adopt(siblingKey, checkNotNull(personas.graph(persona.id)))) { "rig: the sibling adopts the persona" }
    val nextDevice = atomic(101)
    val devices = object : RoomFactory {
        private fun next(): RoomFactory = nextDevice.getAndIncrement().let { factory(fakeKeyStore(it), ActAs.Device, it) }

        override suspend fun host(pattern: Pattern, memberName: String?, roomId: RoomId?, admission: HostAdmission): Room =
            next().host(pattern, memberName, roomId, admission)

        override suspend fun join(tag: Tag, memberName: String?): Room = next().join(tag, memberName)
    }
    return PersonaHarness(
        hostFactory = factory(fakeKeyStore(100), ActAs.Device, 100),
        hostPattern = Pattern("persona-roster"),
        joinTag = InMemoryTag("persona-roster"),
        deviceFactory = devices,
        personaFactory = factory(personaStore, ActAs.Persona(persona, personas), 200),
        persona = persona.id,
        personaKey = persona.key.id,
        siblingFactory = factory(siblingStore, ActAs.Persona(onSibling, siblingPersonas), 201),
        siblingKey = siblingKey.id,
        revokeSibling = {
            val revoked = personas.graph(persona.id)?.revoke(persona.key, siblingKey.id)
            personas.merge(persona.id, listOf(checkNotNull(revoked as? PersonaWrite.Written<*>) { "rig: the persona device revokes the sibling: $revoked" }.statement))
        },
        newPersonaCache = { PersonaCache.inMemory(64, personaStore.keyScheme) },
        twoPersonas = twoPersonas ?: TwoPersonaCapture.Supported(referenceTwoPersonaRig()),
        anonymousRooms = anonymousRooms ?: AnonymousRoomsCapture.Supported(ReferenceAnonymousRoomsRig(this, AnonymousLink.None, AnonymousFabric.InMemory)),
    )
}
