package us.tractat.kuilt.identity

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

/**
 * Where a device keeps its own [DeviceKey], the [Grant]s that let it back into rooms, and its persona
 * keys.
 *
 * A device is recognised when it comes back only if it comes back with the *same* key, so the key
 * has to outlive the app: a closed and reopened app, a restarted phone. That is this store's whole
 * job. The first [deviceKey] call makes the key and every later call returns it. Beside it the store
 * keeps the device's grants, the newest from each host for each scope and each subject (the device or
 * one of its personas), so a returning device has a pass to show in every room it may come back to.
 *
 * A grant is not a secret — it names this device's key and is useless to anyone who cannot sign
 * with it — so a store keeps grants in plain view. The key is the secret, and how well it is kept is
 * what tells one store from another. [InMemoryDeviceKeyStore] keeps both only as long as the
 * process lives, which suits tests and an app that has chosen not to be recognised.
 *
 * Every store is also a [PersonaKeyStore]: it keeps one key per persona this device holds, each under
 * a random [PersonaKeyHandle] with its chain head beside it, in the same place it keeps the device key.
 * The persona keys never touch the device key or its grants, and [forget] erases them with the rest,
 * but those of the personas it is told to keep.
 *
 * Every implementation must be safe to call from many coroutines at once, on a multi-threaded
 * dispatcher: concurrent first calls to [deviceKey] agree on one key. Subclass
 * `DeviceKeyStoreConformanceSuite` from `:kuilt-conformance` to check one; it runs the persona keys'
 * properties too.
 *
 * @sample us.tractat.kuilt.identity.sampleDeviceKeyStore
 */
public interface DeviceKeyStore : PersonaKeyStore {
    /** This device's key: created on first call, the same on every call after. */
    public suspend fun deviceKey(): DeviceKey

    /**
     * The grants this device holds: the newest per issuer, scope and subject, but for a post-dated one
     * a fresh pass replaced ([keepFreshGrant]). The device's own passes and its personas' sit side by
     * side, so a caller presenting them picks the ones naming who it acts as. Not secret — useless
     * without the key.
     */
    public suspend fun grants(): List<Grant>

    /**
     * Keeps [grant], replacing the one held from the same issuer for the same [Grant.scope] and the
     * same [Grant.subject] when [grant] is newer by [Grant.issuedAt]. One host key can host many rooms,
     * so a pass into `Room("A")` and one into `Room("B")` from the same issuer are both kept, and so is
     * a grant from another issuer. A host can let in the device and each of its personas, so a pass to
     * one persona and a pass to another, or to the device's key, are all kept too (personas Task 3.9).
     *
     * The issuer here is the whole [Grant.issuer]: the key, for [GrantAuthority.Key], and the persona
     * with the device that signed for it, for [GrantAuthority.Persona]. So a persona host's passes sit
     * one per signing device, side by side, rather than one renewing another (personas Task 5.5, ruled
     * on #3949). A device of that persona the host has since revoked, or one that has not heard of its
     * own revocation, can hand this device a later-dated pass; it then sits beside a valid sibling's
     * pass instead of replacing it, and the room presents both, so the host still finds the good one.
     * That holds even when this device never hears of the revocation. The slots are bounded by the
     * persona's devices that ever hosted this one and whose pass has not run out, revoked ones
     * included: the store cannot read the persona's graph, so it cannot tell a revoked signer from a
     * valid one. A revoked device's pass that never expires ([Grant.NO_EXPIRY]) keeps its slot for good,
     * and the room goes on presenting it; the host sets it aside unchecked. A key's pass and a
     * persona's pass signed by that same key are two issuers.
     *
     * A grant that is not newer — older, or issued at the same instant — is ignored,
     * so a replayed or reordered copy can never displace the grant already held (Decided 21).
     *
     * A room keeps the pass its host's `Welcome` carries with [keepFreshGrant] instead, which may give
     * up a held pass dated in the future.
     *
     * The store does not check the grant: whether it is signed, names this device or is still good
     * is the room's question when the grant is presented.
     *
     * **Keeping a grant drops the held ones that have run out**, from every issuer and in every scope:
     * each whose [Grant.notAfter] is [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] or more behind the store's
     * clock. A host that makes a room per connection hands out a pass per connection, each good in that
     * room only, so without this the store would grow by one dead pass every time the device dialled
     * (#4044). The allowance is there because the host's clock, not the device's, decides whether a
     * pass is good, and a pass the device's clock calls a little expired may still be good on it. The
     * drop happens only when [grant] is kept, so a grant the rule above ignores drops nothing. It never
     * changes whether [grant] replaces the pass in its slot, though it can empty another slot. A pass
     * that never expires ([Grant.NO_EXPIRY]) is never dropped, and nor is a pass a newer build wrote
     * that this build cannot read, since its expiry cannot be read either. A platform store reads the
     * system clock; an [InMemoryDeviceKeyStore] reads the clock it was built with, the system clock
     * unless it was given another.
     */
    public suspend fun keepGrant(grant: Grant)

    /**
     * Keeps [grant] as [keepGrant] does, dropping the held grants that have run out as it does, with
     * one exception: a held grant from the same issuer for the
     * same scope and subject dated more than [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] after [grant] gives way to it,
     * although [grant] is older (identity Task 2.5, #3221).
     *
     * Only for a grant its issuer has just handed this device in answer to the device's own latest
     * Hello: the pass on a room's direct `Welcome`, which names that Hello, so it cannot be a replay.
     * [grant]'s date is then the issuer's clock now, and the issuer would refuse the held grant as
     * [GrantVerdict.NotYetValid]: a pass issued while that clock ran ahead. Kept, it would shut out
     * every fresh pass until its date came near, and the device would be vetted on every return
     * meanwhile. Through [keepGrant] a grant names no Hello, so nothing tells it from a replayed or
     * late copy, and the held grant stays.
     *
     * The default keeps through [keepGrant], so a store that does not override this keeps the newest
     * grant only, the safe direction: its device is vetted until the bad pass's date comes near. Every
     * store kuilt ships overrides it.
     */
    @IdentityInternalApi
    public suspend fun keepFreshGrant(grant: Grant): Unit = keepGrant(grant)

    /**
     * Erases every grant naming [persona] or one of its device [keys], from every issuer and for every
     * scope: those letting the persona back in ([GrantSubject.Persona]) or one of its keys
     * ([GrantSubject.Key]), and those issued in its name ([GrantAuthority.Persona]) or signed by one of
     * its keys as itself ([GrantAuthority.Key]). Every other grant stays. A retirement voids every pass
     * the persona issued or holds (spec Decided 23), and [PersonaStore] calls this when one of its
     * personas is retired or forgotten, with every key the persona's statements name but those this
     * device uses for another persona: anyone who knows a key can endorse it into a persona of their
     * own, so an endorsement does not make a pass that persona's. This call erases whatever [keys] says,
     * so a caller leaves those out itself.
     *
     * The keys are needed because a room acting as a persona today keeps the pass its host issues to
     * the persona's key on this device, which names no persona at all.
     *
     * **Durable** as [forget] is: it returns only once the erase is committed. **Idempotent**: erasing
     * again, or erasing a persona and keys no grant names, changes nothing and does not throw.
     *
     * A pass a newer build wrote that this build cannot read is carried as it was, since this build
     * cannot tell what it names.
     *
     * @sample us.tractat.kuilt.identity.samplePassesPerPersona
     */
    public suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>)

    /**
     * Erases this device's key, every grant it holds and every persona key with its head, but for the
     * personas in [keep], so the device is a stranger again: the next [deviceKey] makes a new key, with
     * a new [DidKey], and [grants] and [personaKeyHandles] answer only what [keep] kept. For a person who
     * deletes their account, or an app that wants its device unrecognisable from here on. `forget()`
     * keeps nothing.
     *
     * **What a kept persona keeps.** Its keys ([KeptPersona.handles]) stay, with their heads, and stay
     * usable after the next [deviceKey] makes a new device key: each signs its next statement as before.
     * Its passes stay too: exactly those [forgetGrants] would erase for [KeptPersona.persona] and
     * [KeptPersona.keys], naming the persona or one of its keys as the subject they let back in or as
     * their issuer. Three kinds of pass go even then:
     * - one that also names the device key being erased, as its subject or as the key that signed it,
     *   so nothing left names the old key;
     * - one this build cannot read, written by a newer build: what it names cannot be read either;
     * - every pass, when the record they are kept in cannot be read back, as [grants] then answers none;
     *   and so does every pass when the device key itself is kept but cannot be read back, since which
     *   passes name it cannot be told then.
     *
     * A handle in [keep] the store does not hold is ignored, and so is a persona no pass names. The store
     * cannot tell whose a handle is, so it keeps what [keep] names: [PersonaStore.forgetAll] builds [keep]
     * from the personas it holds.
     *
     * **Durable.** It returns only once the erase is committed, the same promise
     * [us.tractat.kuilt.store.DurableStore.write] makes for a write: a crash after it returns does not
     * bring the old key or an erased grant back. kuilt itself presents only a grant naming the key its
     * proof is signed by, so erasing the grants naming the old key is defence in depth there; what it
     * guarantees is that nothing left on the device names the old key. A platform store also erases what
     * it set aside, such as a refused key it kept for a person to put back by hand. A platform store
     * erases the grants before the key, so a wipe cut short leaves the old key with fewer grants, never
     * a new key beside a grant naming the old one.
     *
     * Every persona key not kept goes too, a damaged record and anything a crash left behind for one
     * included: the erase never reads a record, so one it could not read cannot survive it. A persona
     * key handed out before keeps its [DeviceKey.id], as the device key does, but its next
     * [PersonaDeviceKey.signNext] throws. A persona key made by a call racing the forget may be made
     * after the erase and kept; the forget is serialised with [deviceKey], not with [newPersonaKey].
     *
     * **Idempotent.** Forgetting a store that holds nothing, or forgetting twice with the same [keep],
     * does nothing more and does not throw, so a wipe cut short by a kill can simply run again. A
     * failure the medium reports throws, as every other member does, and the erase may then be partial:
     * call it again.
     *
     * **Serialised with [deviceKey].** It takes the same lock a first [deviceKey] takes, so a key being
     * made while this runs is either made before it, and erased, or after it, and new.
     *
     * What it cannot reach: a [DeviceKey] already handed out keeps signing as the old key, and a room
     * still ending can keep a fresh grant naming the old key after the erase, so end every room built
     * on this store first. Another store open over the same medium (a second `platform`
     * call, another process or another tab) keeps answering the key it already read until it is
     * reopened.
     *
     * @param keep the personas to keep, with their keys and passes; none by default.
     * @throws IllegalStateException when something could not be erased: a directory that takes no change, a
     *   lock that cannot be taken, a Keychain or a Keystore that refuses. It carries the platform's own
     *   exception as the cause where there is one. Some of it may be gone already; forget again to finish.
     * @throws PersonaKeyStoreUnavailableException when a persona key's lock cannot be taken, or the place the
     *   persona keys are kept cannot be reached or listed. Forget again once it can.
     * @sample us.tractat.kuilt.identity.sampleForgetDevice
     */
    public suspend fun forget(keep: Set<KeptPersona> = emptySet())

    /**
     * The scheme a room built on this store signs and checks every signature with: [KeyScheme.P256],
     * ECDSA through the platform's provider, unless the store was built for tests.
     *
     * A store answers the scheme its own keys are in, so a room cannot sign in one scheme and check
     * in another. A store answers anything but [KeyScheme.P256] only when someone opted in to build
     * it that way: through this opt-in, by overriding this member or using
     * `InMemoryDeviceKeyStore(scheme)`, or through `:kuilt-identity-test`'s tests-only opt-in for its
     * fake. No default, no decoded frame and no `did:key` ever selects another scheme.
     */
    @IdentityInternalApi
    public val keyScheme: KeyScheme get() = KeyScheme.P256

    /**
     * Where each platform's one-line default hangs: `DeviceKeyStore.platform(appId, …)`, declared in
     * that platform's own source set, since what a platform needs to find its storage differs — a
     * directory on the desktop JVM, and nothing but the app id on iOS and macOS.
     */
    public companion object
}

/**
 * These grants with [grant] kept: it replaces the grant held under the same [keptUnder] slot (issuer,
 * scope and subject) when strictly newer by [Grant.issuedAt], or, when [fresh]
 * ([DeviceKeyStore.keepFreshGrant]), when that held grant is dated beyond the clock-skew allowance past
 * it ([isPostDatedPast]); it is ignored otherwise, and added when none is held under its slot. The one
 * rule every [DeviceKeyStore] applies, so stores cannot disagree about which grant survives.
 *
 * When [grant] is kept, every other grant that has run out at [now] goes with it ([hasRunOutAt]), from
 * any issuer and in any slot (#4044). Whether [grant] replaces the grant in its slot is decided
 * first, by the rule above alone, so the drop never changes that decision: it only removes grants
 * nobody can come back on, which can leave another slot empty. [grant] itself
 * is kept whatever its date, since whether it is good is the room's question. When the rule ignores
 * [grant] this is the same list, with nothing dropped, so a store writes nothing.
 *
 * @param now the store's clock, in epoch milliseconds.
 */
internal fun List<Grant>.keeping(grant: Grant, now: Long, fresh: Boolean = false): List<Grant> {
    val slot = grant.keptUnder()
    val held = firstOrNull { it.keptUnder() == slot }
    val kept = when {
        held == null -> this + grant
        grant.issuedAt > held.issuedAt || (fresh && held.isPostDatedPast(grant)) -> map { if (it === held) grant else it }
        else -> return this
    }
    return kept.filterNot { it !== grant && it.hasRunOutAt(now) }
}

/**
 * Whether this grant ran out more than [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] before [now]: at or past
 * its [Grant.notAfter] by the allowance, so it is expired however far the clock of the host checking it
 * lags the store's own by up to the allowance. [GrantTrust] calls a grant expired at its
 * [Grant.notAfter] exactly, on the host's clock; the store's clock is another one, and a pass a host
 * would still take must not be dropped because the device's clock runs ahead. The allowance is the one
 * a host gives a grant's [Grant.issuedAt] for the same reason, read here at the other end of the pass.
 */
private fun Grant.hasRunOutAt(now: Long): Boolean = passHasRunOut(notAfter, now)

/**
 * Whether a pass good until [notAfter] ran out at least [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] before
 * [now], so no clock within the allowance of the one [now] was read from takes it any more: what a
 * device's store drops a kept pass by, and what a [PersonaCache] releases a pass's pin by.
 * [Grant.NO_EXPIRY] never runs out. Saturates.
 */
internal fun passHasRunOut(notAfter: Long, now: Long): Boolean {
    val allowance = GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
    return notAfter != Grant.NO_EXPIRY && notAfter <= Long.MAX_VALUE - allowance && now >= notAfter + allowance
}

/**
 * The slot a store keeps one grant in: who issued it, where it is good, and whom it lets back in. Two
 * personas' passes from one host, or a persona's and the device's, are different slots, so neither
 * displaces the other (personas Task 3.9).
 *
 * The issuer is the whole [GrantAuthority]: a key, or a persona together with the device that signed
 * for it. One slot per signing device, not one per persona (personas Task 5.5, ruled on #3949): a
 * revoked or stale sibling's later-dated pass would otherwise replace a valid sibling's in a single
 * slot, the host would refuse it, and the device would come back a stranger. Kept per signer, the two
 * sit side by side and the room presents both, which works even when this device has not heard of the
 * revocation. The cost is one slot per persona device that ever hosted this one and whose pass has not
 * run out. Revoked signers count: the store cannot see the persona's graph, so a revoked device's slot
 * goes only when its pass runs out, and one that never expires ([Grant.NO_EXPIRY]) stays for good. A
 * key's pass and a persona's pass signed by that same key are different issuers.
 */
private fun Grant.keptUnder(): Slot = Slot(issuer, scope, subject)

private data class Slot(val issuer: GrantAuthority, val scope: GrantScope, val subject: GrantSubject)

/**
 * These grants without any naming [persona] or one of its [keys], as subject or as issuer
 * ([DeviceKeyStore.forgetGrants]); this same list when none does, so a store can tell nothing changed.
 */
internal fun List<Grant>.forgetting(persona: PersonaId, keys: Set<DidKey>): List<Grant> {
    val next = filterNot { it.names(persona, keys) }
    return if (next.size == size) this else next
}

/**
 * What a [DeviceKeyStore.forget] keeping personas knows of the device key it is about to erase: which
 * passes name it. Every store reads its key the same way, so every store keeps the same passes.
 */
internal sealed interface ErasedDeviceKey {
    /** No key is kept: none was made, or a forget erased it. No pass can name a key not kept. */
    data object None : ErasedDeviceKey

    /** The kept key reads back as [id]. */
    class Known(val id: DidKey) : ErasedDeviceKey

    /** A key is kept that does not read back, so which passes name it cannot be told: none is kept. */
    data object Unreadable : ErasedDeviceKey
}

/**
 * The grants of these a [DeviceKeyStore.forget] keeping [keep] leaves: each naming a kept persona or
 * one of its keys ([forgetting]'s rule), and not [deviceKey] as its subject or its signer. None when
 * [keep] is empty, or [deviceKey] is [ErasedDeviceKey.Unreadable].
 */
internal fun List<Grant>.keptThrough(keep: Set<KeptPersona>, deviceKey: ErasedDeviceKey): List<Grant> = when (deviceKey) {
    ErasedDeviceKey.Unreadable -> emptyList()
    ErasedDeviceKey.None -> filter { grant -> keep.any { grant.names(it.persona, it.keys) } }
    is ErasedDeviceKey.Known -> filter { grant -> keep.any { grant.names(it.persona, it.keys) } && !grant.namesKey(deviceKey.id) }
}

/** Whether this grant lets [key] back in, or [key] signed it. */
private fun Grant.namesKey(key: DidKey): Boolean = (subject as? GrantSubject.Key)?.key == key || issuer.signer == key

/**
 * The issuer of every one of these grants that [persona] holds, each once, in list order: those
 * letting in the persona ([GrantSubject.Persona]) or one of its [keys] ([GrantSubject.Key]). The hosts
 * a retirement should reach ([PersonaStore.retire]). A grant [persona] issued is not one it holds.
 */
internal fun List<Grant>.issuersOfPassesHeldBy(persona: PersonaId, keys: Set<DidKey>): List<GrantAuthority> =
    filter { it.isHeldBy(persona, keys) }.map { it.issuer }.distinct()

private fun Grant.isHeldBy(persona: PersonaId, keys: Set<DidKey>): Boolean = when (val subject = subject) {
    is GrantSubject.Persona -> subject.persona == persona
    is GrantSubject.Key -> subject.key in keys
}

private fun Grant.names(persona: PersonaId, keys: Set<DidKey>): Boolean {
    val bySubject = isHeldBy(persona, keys)
    val byIssuer = when (val issuer = issuer) {
        is GrantAuthority.Persona -> issuer.persona == persona
        is GrantAuthority.Key -> issuer.signer in keys
    }
    return bySubject || byIssuer
}

/**
 * Whether this grant is dated more than [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] after [fresh]: one
 * [fresh]'s issuer, reading the clock it dated [fresh] by, refuses as [GrantVerdict.NotYetValid]
 * (identity Task 2.5, #3221). Compared with [fresh]'s date rather than a clock of the store's own, so
 * the store needs no clock and agrees with the only clock the verdict is read by. Saturates.
 */
private fun Grant.isPostDatedPast(fresh: Grant): Boolean {
    val allowance = GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
    val latestAccepted = if (fresh.issuedAt > Long.MAX_VALUE - allowance) Long.MAX_VALUE else fresh.issuedAt + allowance
    return issuedAt > latestAccepted
}

/**
 * Runs [erase], a platform store's whole [DeviceKeyStore.forget] with the lock it takes, and reports any
 * failure of the platform's own type, such as an `IOException`, as the [IllegalStateException] that call
 * promises. The failures it already promises, and the caller's own cancellation, pass through.
 */
internal suspend fun forgettingDevice(erase: suspend () -> Unit) {
    try {
        erase()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalStateException) {
        throw e
    } catch (e: PersonaKeyStoreUnavailableException) {
        throw e
    } catch (e: Exception) {
        // A cancellation can interrupt the thread inside a file call, which then throws an IOException.
        currentCoroutineContext().ensureActive()
        throw IllegalStateException(
            "kuilt-identity: this device could not be forgotten whole (${e::class.simpleName}); forget it again to finish",
            e,
        )
    }
}
