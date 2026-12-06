package us.tractat.kuilt.nw

import com.sun.jna.Pointer

/**
 * The [NwRuntimeOpener] the bridge's loopback tests hand [openBridge]: a runtime over the shared
 * `127.0.0.1` [rendezvous] instead of Bonjour, as the HOST (binds and publishes its port) or, with
 * [dial], the JOINER (awaits the port and dials it). Everything else — the ABI check, the TLS-PSK
 * derivation from the room key — is the path `appleNwLoom` ships.
 */
internal fun loopbackRuntime(rendezvous: Pointer, dial: Boolean): NwRuntimeOpener = NwRuntimeOpener { lib, psk ->
    lib.nw_runtime_create_loopback(psk.psk, psk.psk.size, psk.identity, psk.identity.size, rendezvous, if (dial) 1 else 0)
}
