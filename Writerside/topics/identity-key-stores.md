# Keeping the device key

A phone is recognised only if it comes back with the same key. So the key has
to outlive the app: closed, killed, restarted, updated. It also has to stay on
this one device, because a key copied to a second phone makes two phones one
device.

Each platform has one call that does both. Open it once, at launch, and hand
it to everything that needs the device's identity:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDeviceKeyStoreRemembers -->
```kotlin
internal suspend fun sampleDeviceKeyStoreRemembers(openAtLaunch: suspend () -> DeviceKeyStore) {
    // At launch the app opens its platform store, e.g. DeviceKeyStore.platform("my-app", dir) on the desktop.
    val today = openAtLaunch()
    val me = today.deviceKey()
    val host = DeviceKey.generate()
    val now = 1_700_000_000_000L
    val pass = Grant.issue(host, me.id, GrantScope.Room("table-7"), issuedAt = now, notAfter = now + 3_600_000)
    today.keepGrant(pass)

    // The app is closed, and opened again tomorrow: the same device, still holding its pass.
    val tomorrow = openAtLaunch()
    check(tomorrow.deviceKey().id == me.id)
    check(tomorrow.grants() == listOf(pass))
}
```

The first `deviceKey()` call makes the key, and every call after returns the
same one. Beside the key, the store keeps the passes this device holds: the
newest from each host, for each room or for any room that host runs.

## One call per platform {id="platforms"}

Pick the row for your target. `"my-app"` is your app's id: one path segment
of letters, digits, `.`, `_` and `-`.

| Platform | The call | Where the key lives | Survives | Does not travel to |
|---|---|---|---|---|
| Tests, or an app that chooses not to be recognised | `InMemoryDeviceKeyStore()` | Memory | Nothing: a new device every launch | — |
| Desktop JVM | `DeviceKeyStore.platform("my-app", directory)` | A JWK file only this user can read, under `directory/my-app`, with the passes beside it | Restarts and updates | Another machine, **only if you pick a folder that does not travel** (below) |
| iPhone and iPad | `DeviceKeyStore.platform("my-app")` | A Keychain item (service `us.tractat.kuilt.identity.my-app`) kept `AfterFirstUnlockThisDeviceOnly` and never synced; passes in Application Support | Restarts and updates | iCloud Keychain, or a backup restored to another phone: that phone is a new device |
| Mac | `DeviceKeyStore.platform("my-app")` | A JWK file only this user can read, in `~/Library/Application Support/my-app/kuilt-identity` | Restarts and updates | **It does travel:** Time Machine and Migration Assistant copy it to the next Mac (below) |
| Android 8.0 and later | `DeviceKeyStore.platform("my-app", context)` | The Android Keystore, alias `kuilt-identity-my-app`, made for signing only; passes in `context.noBackupFilesDir` | Restarts and updates | A backup or a phone-to-phone transfer: the new phone is a new device |
| Browser | `DeviceKeyStore.platform("my-app")` | A WebCrypto key the page cannot read out, in the IndexedDB database `kuilt-identity-my-app` | Reloads and restarts. Every tab of the site is one device | Another browser profile or a private window. Clearing the site's data makes a new device |

The browser store needs a secure context: `https:` or `localhost`.

In a test on virtual time, build `InMemoryDeviceKeyStore(clock)` on a clock
that reads that time. Keeping a pass drops the held passes that ran out, and
the real clock calls a pass dated in virtual time long expired.

### When the store is damaged, or cannot answer {id="damage"}

Two kinds of trouble get two different answers, on every platform.

**Damage is replaced.** A key file cut short, edited, or holding halves of two
different keys fails the store's check when it loads. The store makes a new
key, logs one warning, and carries on. The app keeps working, as a new device.
It never crashes over a damaged key.

**A store that cannot answer right now is refused.** That means a throw, and
the key is kept. If the store replaced the key instead, a passing fault would
turn the device into a stranger.

| Platform | Damaged key | Cannot answer right now |
|---|---|---|
| Desktop JVM | Moved aside to `device-key.jwk.refused-<n>` and replaced, with a warning | `IOException`: no permission, a link loop, an I/O error |
| iPhone and iPad | Replaced, with a warning | `IllegalStateException`: the Keychain before the first unlock after a restart |
| Mac | Replaced, with a warning | `IllegalStateException`: a key file that cannot be read |
| Android | A key that fails its check, or that the Keystore reports invalid, missing or corrupt: replaced, with a warning | `IllegalStateException` while the Keystore says the fault will pass. Any other failure, and every failure below Android 13, also throws and keeps the key, until the Keystore has failed for an hour. Then kuilt tries a throwaway key: if that works but the device key fails once more, the device key is damaged and is replaced; if the throwaway key fails, the throw goes on and the key is kept |
| Browser | A record that is not a non-extractable P-256 pair, or fails its check: replaced, with a warning | `IllegalStateException`: a database upgraded by a newer page, a closing connection, a full disk, a key the browser cannot decrypt while the key that wraps it is out of reach |

**A persona key has a third answer.** A persona key cannot be made again, so a
damaged one is never replaced: its persona is hidden, and the others open. But
when the store itself fails, no persona is to blame. A disk that turned
read-only, a lock file or key folder the app may not open, an iPhone not yet
unlocked since it restarted, a browser database that will not open, and an
Android Keystore that has stopped are all of this kind. Then `PersonaStore.open`
throws `PersonaKeyStoreUnavailableException`, and no persona is hidden. Do not
count that launch as one with a hidden persona, and do not make a new persona
because of it. Try again later, or tell the person their storage is not
working.

**A key that cannot be erased holds up only its own persona.** Say the system
will not delete a key's file. Then `forget` throws, most often an
`IllegalStateException`, and the persona stays marked as being forgotten. The
other personas still open, and each later `PersonaStore.open` tries the forget
again.

**On Android, kuilt tests the Keystore before it blames a key.** Sometimes the
Keystore says whose fault a failed read is. A key it calls missing, corrupt or
invalid hides its persona. A fault it calls temporary fails the open. Often it
does not say. Then kuilt makes a throwaway key, uses it and deletes it. If that
works, the Keystore is well and the key that failed is hidden. If any step
fails, no persona is hidden and the open fails. This happens at most once each
time `PersonaStore.open` runs, and never when every key can be read. It also means a phone too
full to make a new key cannot tell the two apart, so there one damaged key
fails the open until there is room.

**On Android 12 and 12L, a damaged sealing key is not noticed at once.** A
persona key has two halves, one to sign with and one to unseal with. When kuilt
opens a persona it tests both. On those two versions it tests only the signing
half, because on some phones each test of the other uses up a little of the
Keystore for good, until the phone restarts. So a damaged sealing half shows only when it is used.

**On Android, a lost file does not lose the key.** A persona's keys are in the
Keystore, and a small file beside the passes says which persona key they are.
If that file or its folder goes missing, the persona does not open, but kuilt
keeps the keys. Put the file back and the persona opens again, however many
times the app was launched in between. If the file never comes back, the persona
stays closed and its keys stay in the Keystore, unused.

A crash can also leave keys with no file, while a persona key is being made or
forgotten. kuilt writes an "unfinished" file before it starts and removes it
when it is done. At the next launch it deletes a key only when the unfinished
file is there and the key's own file is not. Keys that a crash left before kuilt
wrote unfinished files stay in the Keystore, unused. `forget()` on the store
deletes them, along with everything else the device holds.

The passes follow the same rule as the device key. Damaged ones are dropped, never fatal, and
ones the store cannot read right now are refused rather than rewritten. A
device that lost its pass is still the same device. It just goes back through
the host's policy.

## Why the key must not travel {id="travel"}

The design states the rule in one line: "A credential many hold never resumes;
one a single device holds does." A key copied by a synced keychain or a
restored backup is held by two devices. The host would let either one into the
other's seat.

So iPhones, iPads, Android phones and browsers keep the key where backups
cannot reach it. A restored phone starts as a new device, and that is on
purpose.

The desktop JVM store cannot pick a safe folder for you, so it takes one.
Choose a folder that stays on this machine:

- **Windows:** under the folder the `LOCALAPPDATA` variable names, never the
  roaming one that `APPDATA` names.
- **Linux:** under `$XDG_STATE_HOME`, by default `~/.local/state`, not a
  config folder people sync.
- **macOS:** under `~/Library/Application Support/<app>`, and read the Mac
  trade below.

**The Mac trade.** Time Machine backs up Application Support, and Migration
Assistant copies it to a new Mac. The two Macs are then one device, until one
of them calls `forget()` on its store. Excluding the folder from Time Machine stops
a migration from that backup carrying the key. It also loses the key when this
same Mac is restored, and it does not stop a direct Mac-to-Mac migration.
kuilt's Mac store does not exclude the folder. An app that would rather a
restore made a new device can.

## Writing your own store {id="custom"}

A Secure Enclave key or your app's own vault can be a store too. Implement
`DeviceKeyStore`, then subclass `DeviceKeyStoreConformanceSuite` from
`:kuilt-conformance` rather than writing its tests by hand. The in-memory
store's test is the whole pattern:

<!-- verbatim from kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/InMemoryDeviceKeyStoreConformanceTest.kt#InMemoryDeviceKeyStoreConformanceTest -->
```kotlin
class InMemoryDeviceKeyStoreConformanceTest : DeviceKeyStoreConformanceSuite() {
    override suspend fun newFixture(): DeviceKeyStoreFixture =
        DeviceKeyStoreFixture.KeepsNothing { clock, beforeKeyIsMade -> InMemoryDeviceKeyStore.gatedBy(clock, beforeKeyIsMade) }

    override suspend fun newPersonaFixture(): PersonaKeyStoreFixture = object : PersonaKeyStoreFixture {
        private val medium = InMemoryDeviceKeyStore.Medium()

        override suspend fun newStore(): DeviceKeyStore = InMemoryDeviceKeyStore.over(medium)

        override suspend fun reopen(): DeviceKeyStore = InMemoryDeviceKeyStore.over(medium)

        override suspend fun snapshot(): PersonaKeyStoreBackup {
            val records = medium.snapshot()
            return PersonaKeyStoreBackup { medium.restore(records) }
        }

        override fun failNextWrite() = medium.failNextWrite()

        override suspend fun damageKey(handle: PersonaKeyHandle) = medium.damage(handle)

        override suspend fun makeUnreadable(handle: PersonaKeyHandle) = medium.damage(handle)

        // A map and a mutex in this process: none of these can fail.
        override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair? = null

        override suspend fun breakListing(): PersonaKeyStoreRepair? = null

        override suspend fun refuseEveryKey(): PersonaKeyStoreRepair? = null

        override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair? = null

        override suspend fun refuseChanges(): PersonaKeyStoreRepair? = null
    }
}
```

Your fixture says once whether the store keeps nothing across a restart, or is
durable. A durable store supplies one hook per kind of damage it must survive:
a corrupt key, a key that fails its check, a cleared key, a crash mid-write and
unreadable passes. It also supplies a hook that puts the key out of reach
without damaging it. The suite then checks damage is replaced and an
unreadable key is refused. Each built-in store passes the same suite.

The fixture also hands your store a clock, and the store must read the time
from it. When it keeps a new pass, it drops the passes that ran out, and the
suite moves that clock to check it.

A store also keeps the device's persona keys, so it has a second fixture.
That one always reopens over the same storage, even for a store that keeps
nothing across a restart, because a persona key's last statement must survive
one. Its hooks back the storage up, fail one write, damage one key, and make one
key impossible to erase. Three more break the store itself: its lock, the
listing of its keys, and the reading of every key at once. Answer `null` from
one only when your store has nothing there that can fail.

A key held outside kuilt still implements `DeviceKey.sign`. Mark that override
`@IdentityInternalApi`, as the built-in keys do. An `@OptIn` there would
compile, and would let a caller holding your concrete type sign raw bytes
unmarked.

## Going deeper {id="deeper"}

- [What identity protects](identity-security.md#state-loss): what each kind
  of lost or copied key does, and the tests that run each store against a
  real Keychain, Keystore and browser.
- The [`:kuilt-identity` API reference](https://tractat-us.github.io/kuilt/api/kuilt-identity/index.html)
  has each store's full contract.
