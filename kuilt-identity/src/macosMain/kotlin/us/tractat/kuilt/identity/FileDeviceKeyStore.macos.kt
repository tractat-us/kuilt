package us.tractat.kuilt.identity

import us.tractat.kuilt.store.NSFileManagerDurableStore
import kotlin.time.Clock

/**
 * This device's key store on macOS: the key in a file only this user can read, and the grants beside
 * it, in `~/Library/Application Support/<appId>/kuilt-identity` (inside the app's container when it is
 * sandboxed). Opening it again with the same [appId] after a restart is the same device; calling it
 * twice, or from two processes, gives stores that are one device.
 *
 * Not the Keychain (Decided 28). On macOS a Keychain item can be kept to this device only in the
 * data-protection keychain, which needs an app signed by a team with a provisioning profile; the login
 * keychain an unsigned binary reaches ignores that setting and travels with a backup anyway.
 *
 * ## The trade: a backup carries the key to the next Mac
 *
 * Application Support never roams between machines while both are in use, but **Time Machine backs it
 * up, and Migration Assistant copies it to a new Mac** — from that backup or straight from the old
 * Mac. After a migration the old Mac and the new one hold one key and are one device, until one of
 * them forgets its key ([DeviceKeyStore.forget]) and starts again as a new device. kuilt does not
 * exclude the directory from Time Machine: that would also lose the key when someone restores this
 * same Mac from its backup. An app that would rather a restore make a new device can exclude the
 * directory itself (`NSURLIsExcludedFromBackupKey`).
 *
 * ## The key file
 *
 * `device-key.jwk` is a JWK carrying `x`, `y` and `d`, created with mode `0600`, written to a temporary
 * file, flushed and renamed into place so it always holds a whole key. It is read back with a
 * sign-then-verify self-test, named from the file's own `x` and `y`. A key file that was read and is not
 * a P-256 JWK, or fails the self-test, is moved aside to `device-key.jwk.refused-<n>` and replaced with
 * a new key, with one warning in the log and no throw. A key file that is there but cannot be read — no
 * permission, a symbolic-link loop, an I/O error — throws [IllegalStateException] and nothing is
 * written: replacing it would turn a passing fault into a new identity. [DeviceKeyStore.forget] is the
 * deliberate way to start again: it erases the key, the refused keys and the grants.
 *
 * Opening a store creates its directory. Key and grant calls do file I/O, and wait for another
 * process's lock, on the caller's dispatcher.
 *
 * @param appId one path segment naming the app: letters, digits, `.`, `_` and `-`, and neither `.` nor
 *   `..`. On a case-insensitive volume, the default, two ids differing only in case name one device.
 * @throws IllegalArgumentException when [appId] is not one such segment.
 */
public fun DeviceKeyStore.Companion.platform(appId: String): DeviceKeyStore =
    macosDeviceKeyStore(appId, applicationSupportDirectory()) {}

/** [platform] under [applicationSupport]: the tests' way in, away from the real home directory. */
internal fun macosDeviceKeyStore(
    appId: String,
    applicationSupport: String,
    beforeKeyIsMade: suspend () -> Unit,
): DeviceKeyStore {
    requireAppId(appId)
    return fileDeviceKeyStore(identityDirectory(applicationSupport, appId), beforeKeyIsMade)
}

/** A store keeping its key file and grants in [directory]. [beforeKeyIsMade] is the conformance suite's gate. */
internal fun fileDeviceKeyStore(directory: String, beforeKeyIsMade: suspend () -> Unit): MacosFileKeyStore =
    fileDeviceKeyStore(directory, SelfTestVerifier.Provider, beforeKeyIsMade)

/** [fileDeviceKeyStore] reading [clock]: the conformance suite's way in. */
internal fun fileDeviceKeyStore(directory: String, clock: Clock, beforeKeyIsMade: suspend () -> Unit): MacosFileKeyStore =
    macosFileKeyStore(directory, beforeKeyIsMade = beforeKeyIsMade, clock = clock)

/** [fileDeviceKeyStore] with the self-test verifying through [selfTestVerifier]: a test's way to fault it. */
internal fun fileDeviceKeyStore(
    directory: String,
    selfTestVerifier: SelfTestVerifier,
    beforeKeyIsMade: suspend () -> Unit,
): MacosFileKeyStore = macosFileKeyStore(directory, selfTestVerifier, beforeKeyIsMade)

/**
 * The store over [directory], with every test hook: the device key's ([selfTestVerifier],
 * [beforeKeyIsMade]), and the persona key writes' ([beforePersonaKeyRename], a throw from which fails
 * the write before its rename, and [personaDirectoryFlushFault], an `errno` that fails the directory
 * flush after it), and the [clock] a kept grant's expiry is judged by.
 */
internal fun macosFileKeyStore(
    directory: String,
    selfTestVerifier: SelfTestVerifier = SelfTestVerifier.Provider,
    beforeKeyIsMade: suspend () -> Unit = {},
    beforePersonaKeyRename: () -> Unit = {},
    personaDirectoryFlushFault: () -> Int? = { null },
    clock: Clock = Clock.System,
): MacosFileKeyStore {
    val medium = FileKeyMedium(directory)
    val personaKeys = FilePersonaKeys(medium, beforePersonaKeyRename, personaDirectoryFlushFault)
    val device = AppleDeviceKeyStore(
        medium = medium,
        grantStore = NSFileManagerDurableStore(medium.directory),
        grantsDirectory = medium.directory,
        mediumId = "file:${medium.directory}",
        beforeKeyIsMade = beforeKeyIsMade,
        selfTestVerifier = selfTestVerifier,
        personaKeys = personaKeys,
        clock = clock,
    )
    return MacosFileKeyStore(device, personaKeys)
}

/**
 * The macOS file store: the device key and its grants ([AppleDeviceKeyStore]) and the persona keys
 * ([FilePersonaKeys]) in one directory.
 *
 * Each persona key is one owner-only file beside the device key, `persona-<handle>.jwk`, holding the
 * signing key and the sealing key, each as a JWK carrying `x`, `y` and `d`, and the key's chain head
 * (the last seq, the hash of its layout and its wire form) once it has signed.
 * [PersonaDeviceKey.signNext] writes the whole file again, head included, to a temporary file that is
 * flushed and renamed over the old one, so the key and its head are one write and a crash leaves the
 * file before or the file after. The rename is the commit: a failure before it throws and keeps the old
 * head, and a failure after it (flushing the directory) is logged and the statement is returned, since
 * its head is already kept. A file that fails its read-back is refused and left where it is, never
 * replaced, since a new key would not be the persona's.
 *
 * `signNext` holds the handle's lock: a mutex shared by every store over the directory in this
 * process, then a `flock` on `persona-<handle>.lock` across processes. Two stores, or two processes, on
 * one key therefore take turns, and each composes the seq after the other's. The lock files hold
 * nothing and stay after their key is forgotten.
 *
 * **A copied key file is a second replica of the key.** The directory travels with a Time Machine
 * restore or a Migration Assistant copy, as the device key does. A copy restored onto a second Mac, or
 * beside the original, gives two holders of one key that this lock cannot see. Each signs its own next
 * seq, the two statements share a dot, and the persona sees a fork and raises an alert; it keeps the key
 * and loses nothing.
 *
 * [DeviceKeyStore.forget] erases every persona key file, and any temporary file a crash left for one,
 * with the device key and the grants.
 */
internal class MacosFileKeyStore(
    device: AppleDeviceKeyStore,
    private val personaKeys: FilePersonaKeys,
) : DeviceKeyStore by device {
    override fun toString(): String = "MacosFileKeyStore($personaKeys)"
}
