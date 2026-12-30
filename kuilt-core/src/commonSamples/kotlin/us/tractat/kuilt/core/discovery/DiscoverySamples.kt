package us.tractat.kuilt.core.discovery

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Tag

/**
 * Samples for the discovery primitives used by `@sample` KDoc tags.
 *
 * Compiled as part of commonTest, so an API change that breaks a sample breaks
 * the build instead of silently producing stale documentation.
 */

/** An app's own kind, for a transport that kuilt does not have. */
private object BleKind : DiscoveryKind {
    override val id: String = "ble"
}

/** Merge two discovery feeds into one live roster; a departure drops a peer. */
@Suppress("unused")
internal fun sampleDiscoveryRoster() = runTest {
    // Two transports, each a feed of "appeared" / "left" events.
    val mdnsPeers = MutableSharedFlow<Tag>(extraBufferCapacity = 8)
    val mdnsGone = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val mdns = object : PeerDiscoverySource {
        override val kind = DiscoveryKind.Mdns
        override fun discoveries(): Flow<Tag> = mdnsPeers
        override fun departures(): Flow<String> = mdnsGone
    }
    val ble = object : PeerDiscoverySource {
        override val kind = BleKind
        override fun discoveries(): Flow<Tag> = emptyFlow() // idle in this sample
        override fun departures(): Flow<String> = emptyFlow() // idle too — nothing to leave
    }

    // One StateFlow the lobby UI renders directly — no hand-rolled merge.
    val roster = discoveryRoster(listOf(mdns, ble), backgroundScope)
    runCurrent()

    mdnsPeers.emit(InMemoryTag("alice"))
    mdnsPeers.emit(InMemoryTag("bob"))
    runCurrent()
    check(roster.value.map { it.peerKey }.toSet() == setOf("alice", "bob"))

    // A departure removes the peer, keyed on Tag.peerKey.
    mdnsGone.emit("alice")
    runCurrent()
    check(roster.value.map { it.peerKey }.toSet() == setOf("bob"))
}

/** One transport dying costs you that transport; the rest of the roster keeps running. */
@Suppress("unused")
internal fun sampleDiscoveryRosterSourceFailure() = runTest {
    val mdnsPeers = MutableSharedFlow<Tag>(extraBufferCapacity = 8)
    val blePeers = MutableSharedFlow<Tag>(extraBufferCapacity = 8)
    val mdns = object : PeerDiscoverySource {
        override val kind = DiscoveryKind.Mdns

        // A real source fails from inside its own flow — a callbackFlow whose jmdns listener
        // throws. This one fails when the sample sends it the sentinel, so the sample controls when.
        override fun discoveries(): Flow<Tag> = mdnsPeers.transform { tag ->
            if (tag.peerKey == "boom") error("jmdns IO error") else emit(tag)
        }

        override fun departures(): Flow<String> = emptyFlow()
    }
    val ble = object : PeerDiscoverySource {
        override val kind = BleKind
        override fun discoveries(): Flow<Tag> = blePeers
        override fun departures(): Flow<String> = emptyFlow()
    }

    // kuilt-core is logger-free, so this callback is the only signal a dead feed can produce.
    val dead = mutableListOf<DiscoveryKind>()
    val roster = discoveryRoster(
        listOf(mdns, ble),
        backgroundScope,
        onSourceFailure = { source, _ -> dead += source.kind },
    )
    runCurrent()

    mdnsPeers.emit(InMemoryTag("alice"))
    blePeers.emit(InMemoryTag("bob"))
    runCurrent()
    check(roster.value.map { it.peerKey }.toSet() == setOf("alice", "bob"))

    mdnsPeers.emit(InMemoryTag("boom")) // the mDNS feed dies here
    runCurrent()
    check(dead == listOf(DiscoveryKind.Mdns))

    // BLE carries on, and alice lingers — nothing ever observed her leave.
    blePeers.emit(InMemoryTag("carol"))
    runCurrent()
    check(roster.value.map { it.peerKey }.toSet() == setOf("alice", "bob", "carol"))
}
