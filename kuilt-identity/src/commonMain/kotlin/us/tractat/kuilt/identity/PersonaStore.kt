package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.random.CryptographyRandom
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Clock

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.PersonaStore")

/**
 * One persona this device holds: its [id], the [key] this device speaks for it with, that key's
 * [generation] on this device, and the [localDeviceId] the device sends as this persona.
 *
 * [generation] counts this device's keys for the persona, from 1: a device whose key was revoked and
 * that was endorsed again with a new key holds the new one at the next generation.
 *
 * [localDeviceId] is 32 lowercase hex characters from 16 random bytes, made when this device first
 * held the persona and kept for every generation after. It never derives from the persona's id, its
 * keys or any other persona's id, so two personas on one device send two unrelated ids (spec Decided
 * 16). A device that forgets the persona forgets it.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaStore
 */
public class StoredPersona internal constructor(
    /** The persona. */
    public val id: PersonaId,
    /** This device's key for [id], at [generation]. */
    public val key: PersonaDeviceKey,
    /** Which of this device's keys for [id] [key] is: 1 for the first. */
    public val generation: Int,
    /** The device id this device sends as [id]: random, per persona, and kept across generations. */
    public val localDeviceId: String,
) {
    override fun toString(): String = "StoredPersona(${id.value}, generation $generation, key ${key.id.value})"
}

/**
 * One persona [PersonaStore.personas] leaves out: its [id], and the [reason].
 *
 * [PersonaStore.forget] takes the [id], and [PersonaStore.keyHandles] lists its keys.
 *
 * @sample us.tractat.kuilt.identity.sampleWithheldPersonas
 */
public class WithheldPersona internal constructor(
    /** The persona. */
    public val id: PersonaId,
    /** Why [PersonaStore.personas] leaves it out. */
    public val reason: WithheldReason,
) {
    override fun toString(): String = "WithheldPersona(${id.value}, $reason)"
}

/** Why [PersonaStore.personas] leaves a persona out. */
public enum class WithheldReason {
    /**
     * This device's current key for the persona is gone from the key store, or did not read when
     * [PersonaStore.open] tried it. [PersonaStore.graph] still answers for the persona. The key may
     * read at a later [open][PersonaStore.open], when the trouble was one that passes.
     */
    CurrentKeyNotRead,

    /**
     * A forget of the persona began and has not finished: it is running now, or the key store refused
     * an erase. [PersonaStore.graph] answers `null`. [PersonaStore.forget] with its id finishes it, and
     * so does the next [open][PersonaStore.open].
     *
     * It is the reason given even when the current key did not read either.
     */
    ForgetUnfinished,
}

/**
 * A persona's recovery method: what a [RecoveryKeySource] gives an inception to commit to, and what
 * this device keeps of it ([PersonaStore.recoveryMethods]). A [P256] key, or a [Passkey] with the
 * relying party id its commitment covers.
 *
 * The persona writer reads a passkey's [Passkey.rpId] to refuse an endorsement of its key
 * ([PersonaStore.endorse]): a passkey's commitment covers its rpId, so without it a device cannot
 * tell that a key is one the persona committed as a passkey (#4105). So a passkey is never kept
 * without its rpId. The type has no such state, and a record an earlier build kept that way (a
 * credential id and no rpId) is not read back at all: record the passkey again with its rpId.
 *
 * Two are equal when their arms and every part are.
 *
 * @sample us.tractat.kuilt.identity.sampleForgetPersona
 * @sample us.tractat.kuilt.identity.sampleRecoveryMethods
 */
public sealed class RecordedRecovery {
    /** The recovery method's key. */
    public abstract val method: DidKey

    /** The key, kind and rpId the persona's inception commits to, blinded under its salt. */
    internal abstract fun committedKey(): CommittedKey

    /** A P-256 key, such as one derived from a phrase the person wrote down. It has no relying party. */
    public class P256(override val method: DidKey) : RecordedRecovery() {
        override fun committedKey(): CommittedKey = CommittedKey(method, SignatureKind.P256, rpId = "")

        override fun equals(other: Any?): Boolean = other is P256 && method == other.method

        override fun hashCode(): Int = method.hashCode()

        override fun toString(): String = "RecordedRecovery.P256(${method.value})"
    }

    /**
     * A passkey: its key, the relying party id [rpId] it is bound to, and the WebAuthn [credentialId]
     * a browser is asked for it by, or `null` for a passkey recorded by its rpId alone.
     *
     * @throws IllegalArgumentException when [rpId] is not 1 to [CommittedKey.MAX_RP_ID_SIZE] bytes of
     *   well-formed UTF-8, or [credentialId] is empty or longer than [MAX_CREDENTIAL_ID] bytes.
     */
    public class Passkey(
        override val method: DidKey,
        /** The passkey's relying party id, as its commitment covers it: `example.com`, say. */
        public val rpId: String,
        credentialId: ByteArray?,
    ) : RecordedRecovery() {
        private val credential: ByteArray? = credentialId?.copyOf()

        init {
            require(credential == null || credential.size in 1..MAX_CREDENTIAL_ID) {
                "a credential id is 1 to $MAX_CREDENTIAL_ID bytes, not ${credential?.size}"
            }
            // What a passkey commitment covers: 1 to 255 bytes of well-formed UTF-8.
            committedKey()
        }

        /** A copy of the passkey's WebAuthn credential id, or `null` when none was recorded. */
        public val credentialId: ByteArray? get() = credential?.copyOf()

        override fun committedKey(): CommittedKey = CommittedKey(method, SignatureKind.WebAuthn, rpId)

        override fun equals(other: Any?): Boolean =
            other is Passkey && method == other.method && rpId == other.rpId && credential.contentEquals(other.credential)

        override fun hashCode(): Int = (31 * method.hashCode() + rpId.hashCode()) * 31 + credential.contentHashCode()

        override fun toString(): String = "RecordedRecovery.Passkey(${method.value}, \"$rpId\", credential ${credential?.size ?: "none"})"
    }

    public companion object {
        /** The longest credential id a passkey keeps: WebAuthn's own bound. */
        public const val MAX_CREDENTIAL_ID: Int = 1023
    }
}

/**
 * [PersonaStore.recordRecovery] was asked to record [method] as a passkey under [rpId] for
 * [persona], and the persona's inception commits no passkey over [method] under that rpId. Nothing
 * was recorded.
 *
 * A passkey's commitment covers its rpId byte for byte, so `Example.com` is not `example.com`. A
 * record under the wrong rpId would leave the writer's guard blind to the passkey (#4105), so it is
 * refused rather than kept.
 */
public class PasskeyNotCommittedException internal constructor(
    /** The persona the record was for. */
    public val persona: PersonaId,
    /** The method's key. */
    public val method: DidKey,
    /** The rpId asked for. */
    public val rpId: String,
) : IllegalArgumentException(
    "persona ${persona.value} commits no passkey over ${method.value} under the rpId \"$rpId\"; record the rpId its commitment covers",
)

/**
 * A [PersonaStore.mint] found a mint of its own that failed after its key signed the inception of
 * [persona], under [handle], kept no plan, and the recovery methods asked for this time are not the
 * ones that inception commits to. Nothing was made or kept.
 *
 * A mint with recovery methods keeps them before its key signs, and its retry finishes with those
 * and asks no source, so this is thrown only for a mint that kept none: one with no recovery methods,
 * retried with some.
 *
 * Either call [PersonaStore.mint] again with the recovery sources the first call had, which finishes
 * [persona], or erase the key with [PersonaStore.reclaimPending] and mint again.
 *
 * @sample us.tractat.kuilt.identity.sampleRetryMint
 */
public class UnfinishedMintException internal constructor(
    /** The key the unfinished mint made, which holds [persona]'s inception. */
    public val handle: PersonaKeyHandle,
    /** The persona that mint incepted and this store does not hold yet. */
    public val persona: PersonaId,
) : IllegalStateException(
    "an earlier mint of persona ${persona.value} under persona key ${handle.value} failed after the key signed its inception, " +
        "and these recovery methods are not the ones it commits to; mint again with the first call's, or reclaimPending the key",
)

/**
 * A [PersonaStore.mint] found a mint of its own that threw, and the key that mint made, under
 * [handle], cannot be read just now: the key store's refusal is the [cause]. Nothing was made or
 * kept, and that mint stays unfinished, since the key may hold a persona.
 *
 * Call [PersonaStore.mint] again once the key store reads the key (a locked device unlocked), or
 * erase it with [PersonaStore.reclaimPending] and mint again.
 */
public class UnreadableMintKeyException internal constructor(
    /** The key the unfinished mint made, which cannot be read. */
    public val handle: PersonaKeyHandle,
    cause: Throwable,
) : IllegalStateException(
    "the key of an earlier mint, persona key ${handle.value}, cannot be read, and may hold a persona; " +
        "mint again once it reads, or reclaimPending it",
    cause,
)

/**
 * This device's personas: which persona each of its persona keys belongs to, each persona's graph,
 * the device id it sends as each, and which recovery methods serve which persona.
 *
 * The device's [DeviceKeyStore] keeps the persona keys under random handles and knows nothing of
 * personas. This store maps handles to personas and keeps each persona's [PersonaGraph], in a [DurableStore]. [mint] makes
 * a new persona, [adopt] takes a key another device endorsed, [merge] takes in statements, and
 * [graph] reads them back.
 *
 * **Nothing is deleted because it is missing.** A key handle no persona names is [pending], never
 * erased on absence: an iOS reinstall keeps the Keychain and loses the files, and a key store that
 * lists short omits keys it still holds. [open] binds such a handle back to a persona when the key's
 * last statement says which. Only four calls erase a key: [reclaimPending], for one no persona
 * names, and [forget], [forgetPersonas] and [forgetAll], when the app asks.
 *
 * **The recovery index is local.** [recordRecovery] notes that a recovery method serves a persona,
 * on this device only: no statement carries it, since a key shared between two personas' inceptions
 * would link them (spec Decided 26). [recoveryMethodsServingOnly] reads it back for a persona being
 * retired, so the app can offer to remove what nothing else needs (Decided 23), and [endorse] reads
 * its passkeys' rpIds to refuse an endorsement of a passkey's key (#4105).
 *
 * **Delegations.** [delegate] signs a persona's word that an agent persona acts for it, once the app's
 * approval hook says yes, renews it silently while the agent asks for no more, and keeps what it signed ([delegations]) with the persona. Each
 * persona also keeps its own delegation revocation list: [revokeAgent] records a cutoff for an agent,
 * [agentCutoffs] reads them back, and [publishRevocations] signs the list for the app to carry to
 * whoever checks the persona's delegations.
 *
 * **Forgetting.** [forget] erases one persona from this device and tells no one; a retired persona
 * leaves its [tombstone]. [forgetPersonas] erases every persona and keeps the device's own key;
 * [forgetAll] erases every persona but those it keeps, and the device key with them. Each is
 * recorded here before it starts erasing, so a forget a crash cuts short is finished by the next
 * [open].
 *
 * **A failed write changes nothing.** Every change is written to the durable store whole before it
 * is visible here, so when the write throws the store reads as it did, and calling again redoes the
 * whole change.
 *
 * **A key's last statement is the source of truth for what it signed.** When a write to a persona
 * throws from outside the key store (a caller's `withTimeout`, say) after the key kept its statement,
 * this store may not have recorded it. [open] merges every bound key's
 * [lastSigned][PersonaDeviceKey.lastSigned] into its persona's graph, and binds a key whose last
 * statement is an inception as that persona.
 *
 * **A key store that fails as a whole is never a hidden persona.** Every call here that reaches the
 * key store passes its [PersonaKeyStoreUnavailableException] on unchanged, [open] included.
 *
 * Safe under a multi-threaded dispatcher. Changes are serialised by a `Mutex` held across the
 * durable write, and published through an atomic reference, so reads take no lock. No lock is held
 * while this store calls into the key store, so none of its methods may be called from a
 * [PersonaDeviceKey.signNext] `compose`.
 *
 * Open one store per durable key per process.
 *
 * **One key store per persona store.** Give each persona store a [DeviceKeyStore] no other persona
 * store uses. A store key of its own does not keep two apart: [open] binds any key that signed an
 * inception and that this store does not name, so each would take the other's personas, and
 * [forgetPersonas] and [forgetAll] in either would erase the other's keys. A server that holds personas
 * for agents with no machine of their own therefore keeps them in a second persona store, over a second
 * key store under its own name, apart from any personas the server has itself. It can then act as each
 * agent, within the scopes a person delegated to it, and holds no key of the person's.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaStore
 * @sample us.tractat.kuilt.identity.sampleHoldAgents
 */
public class PersonaStore private constructor(
    private val store: DurableStore,
    private val storeKey: StoreKey,
    deviceKeys: DeviceKeyStore,
    private val scheme: KeyScheme,
    initial: State,
) {
    private val state = atomic(initial)

    /** The key store, without its two erases: no call here can erase a key through it. */
    private val keys = KeyReads(deviceKeys)

    /** The key store's two erases, and the forget count and epoch a [mint] or an [adopt] checks. */
    private val erases = Erases(deviceKeys)

    /** Set while [open] finishes a forget a crash cut short, before any caller has this store. */
    @Volatile
    private var openPass: ReadPass? = null

    /** Held across each change's computation, its durable write and its publication. */
    private val writes = Mutex()

    /** Guards [busy]; never held across a suspension. */
    private val busyLock = reentrantLock()

    /** Handles a [mint], [adopt] or [reclaimPending] is working on: never pending, never reclaimed. */
    private val busy = HashSet<PersonaKeyHandle>()

    /**
     * Handles of this process's mints that threw, oldest first: the next [mint] finishes one. In
     * memory only, guarded by [busyLock]; a handle is here or in [busy], never both, except while an
     * [adopt] or [reclaimPending] holds it.
     */
    private val unfinished = LinkedHashSet<PersonaKeyHandle>()

    /**
     * A new persona, with a new key on this device as its first key, committing to the recovery
     * method each of [recovery] gives: [incept] on a key from [keys].
     *
     * The key is made first, then the inception is signed through it (so the inception is the key's
     * head), and then the persona is written here with a new random [StoredPersona.localDeviceId]. If
     * any step throws, the persona is not here and its key is [pending].
     *
     * **A mint with recovery methods keeps its plan before its key signs.** The salt and the methods
     * [recovery] gave, a passkey's rpId and credential id included, are written here first, as a
     * pending mint on the new key, and the write that holds the persona drops it. So a throw, a crash
     * or a page reload anywhere after that first write loses no method, and no source is asked twice
     * for one persona: a passkey source asked again would make a second passkey. A mint with no
     * recovery methods keeps nothing first, since it has nothing to lose.
     *
     * **A mint that threw is finished by the next one, not repeated.** This store remembers the key
     * of each mint that threw, for as long as it is open, and the key of each pending mint across a
     * reopen; the next [mint] takes one of those before it makes a key. A key that is gone is dropped,
     * with its plan, and a new one made. A key with a kept plan is finished with that plan, signed or
     * not: this call's [recovery] is not asked, and [random] draws nothing. A key without one that
     * never signed is incepted on now, with this call's [random] and [recovery]; one that holds its
     * inception is finished as that persona when [recovery] commits to what that inception commits to
     * (no recovery method against an inception with none counts). Either way the call returns the
     * persona the first call would have, and the device holds one persona, not two. A process that
     * dies after the key signed leaves the key to [open], which binds it from its inception with the
     * methods its plan kept. A key the app has since adopted as that persona's is finished too: the
     * call returns the persona under its current key.
     *
     * Before the plan is written, nothing is kept: a source asked by a mint whose first write failed
     * may have made a passkey that commits to nothing. A passkey source that keeps what it made, as
     * [RecoveryKeySource] asks, gives the same passkey to the retry, if the app passes the same source
     * object; across a reload that passkey is a stray the browser still lists.
     *
     * **A forget that runs while a mint is under way wins.** Any forget that overlaps the mint
     * refuses it, a forget of a persona the mint has nothing to do with included, and the caller pays
     * a retry. What the retry finds depends on the forget. [forgetPersonas] and [forgetAll] erase the
     * key the mint was working on, with its plan, so the next mint makes a new key and asks its
     * sources again. A [forget] of another persona erases neither, so the next mint finishes the same
     * key as any mint that threw: with its plan when the refusal came after the plan's write, and
     * otherwise asking its sources again. A [forget] of a persona this device does not hold does
     * nothing, and refuses nothing.
     *
     * [random] draws the inception's salt; pass a cryptographically secure source outside a test.
     *
     * @throws UnfinishedMintException when an earlier mint that kept no plan left a key holding an
     *   inception that does not commit to [recovery]. Nothing is made, and that mint stays
     *   unfinished: mint again with its recovery, or [reclaimPending] its key.
     * @throws UnreadableMintKeyException when an earlier mint's key cannot be read. That mint stays
     *   unfinished, and every mint throws this until the key reads, across a reopen too when that
     *   mint kept a plan: [reclaimPending] its key, or mint again once the key store reads it.
     * @throws IllegalArgumentException as [incept] does.
     * @throws IllegalStateException as [incept] does, when this store cannot be written, or when a
     *   forget ran meanwhile.
     * @sample us.tractat.kuilt.identity.sampleRetryMint
     */
    public suspend fun mint(random: Random, recovery: List<RecoveryKeySource> = emptyList()): StoredPersona {
        val earlier = busyLock.withLock { unfinished.firstOrNull { it !in busy }?.also { unfinished.remove(it); busy.add(it) } }
        if (earlier != null) {
            val epoch = erases.epoch
            holding(earlier, alreadyHeld = true, unfinishedOnThrow = true) { finishMint(earlier, epoch, random, recovery) }?.let { return it }
        }
        val epoch = erases.epoch
        val key = keys.newPersonaKey()
        return holding(key.handle, unfinishedOnThrow = true) { inceptOn(key, epoch, planMint(key.id, recovery, random)) }
    }

    /**
     * Finishes the mint that threw with [handle]: `null` when its key is gone, signed something other
     * than an inception, or holds a persona this store is forgetting, so the caller makes a new one.
     * [epoch] is [Erases.epoch] before the key was read. No lock is held across a key store call.
     */
    private suspend fun finishMint(handle: PersonaKeyHandle, epoch: Long, random: Random, recovery: List<RecoveryKeySource>): StoredPersona? {
        val key = readUnfinished(handle) { keys.personaKey(handle) }
        if (key == null) {
            // The key is gone, so its plan finishes nothing.
            if (handle in state.value.pending) change { current -> current.withoutPending(listOf(handle)) to Unit }
            return null
        }
        if (state.value.ownerOf(handle) != null) {
            // The app adopted the key since, so the persona is held: done, whatever the key signed after.
            return change<StoredPersona?> { current ->
                erases.checkNoForgetSince(epoch, MINT)
                current to current.entries.values.firstOrNull { handle in it.handles }?.let { finished(it, current) }
            }
        }
        // The plan the first call kept, so no source is asked again: a passkey source would make a second passkey.
        val recorded = state.value.pending[handle]
        val head = readUnfinished(handle) { key.lastSigned() }
            ?: return inceptOn(key, epoch, recorded ?: planMint(key.id, recovery, random))
        val inception = PersonaStatement.decode(head) as? Inception
        if (inception == null || inception.firstKey != key.id) {
            logger.warn { "persona key ${handle.value} of a mint that threw signed something other than an inception; it stays pending" }
            // No mint finishes this key now, so its plan goes, and the key is listed as pending.
            if (recorded != null) change { current -> current.withoutPending(listOf(handle)) to Unit }
            return null
        }
        // A kept plan is never second-guessed by asking the sources: as open binds one, so does this.
        val methods = if (recorded != null) {
            methodsPlannedFor(handle, recorded, inception)
        } else {
            methodsCommittedBy(inception, recovery) ?: throw UnfinishedMintException(handle, inception.persona)
        }
        val graph = PersonaGraph.of(inception, scheme)
            ?: throw IllegalStateException("kuilt-identity: the inception persona key ${handle.value} signed does not verify in $scheme")
        return change<StoredPersona?> { current ->
            erases.checkNoForgetSince(epoch, MINT)
            val done = current.withoutPending(listOf(handle))
            val entry = done.entries[graph.persona]
                ?: return@change Entry(graph, newLocalDeviceId(), Generation(handle, 1), former = emptyList(), recovery = methods)
                    .let { done.with(it, key) to it.stored(key) }
            done to finished(entry, done)
        }
    }

    /**
     * What a mint that threw finishes as when its persona, [entry], is held already: the persona under
     * its current key, or `null` (mint anew) when it is being forgotten or its current key did not
     * read back. Never a throw, so a held persona cannot hold every later mint up.
     */
    private fun finished(entry: Entry, current: State): StoredPersona? {
        val currentKey = current.keys[entry.current.handle]
        if (entry.forgetting || currentKey == null) {
            logger.info { "persona ${entry.persona.value} of a mint that threw is being forgotten or its key cannot be read; minting anew" }
            return null
        }
        return entry.stored(currentKey)
    }

    /**
     * [plan] incepted on [key], and the persona written here: a mint's last three steps.
     *
     * A plan with recovery methods is kept here first, as a pending mint on [key]'s handle, before
     * the key signs: from then on a crash, a reload or a throw loses none of its methods. [open] binds
     * the key with them when the key holds the inception, and the next [mint] finishes it with them
     * when it does not; neither asks a source again. The write that holds the persona drops the
     * pending mint. A plan with none keeps nothing first: it has nothing to lose.
     */
    private suspend fun inceptOn(key: PersonaDeviceKey, epoch: Long, plan: MintPlan): StoredPersona {
        if (plan.methods.isNotEmpty()) {
            change { current ->
                erases.checkNoForgetSince(epoch, MINT)
                current.withPending(key.handle, plan) to Unit
            }
        }
        val incepted = inceptFrom(key, plan, scheme)
        return change { current ->
            erases.checkNoForgetSince(epoch, MINT)
            // The methods go in with the inception, so no passkey this persona commits is ever held unrecorded.
            val entry = Entry(incepted.graph, newLocalDeviceId(), Generation(key.handle, 1), former = emptyList(), recovery = incepted.methods)
            current.withoutPending(listOf(key.handle)).with(entry, key) to entry.stored(key)
        }
    }

    /** Runs [forgetting], a forget from its mark to its lift, as [Erases.counted] says. */
    private inline fun <T> counted(forgetting: Forgetting.() -> T): T = erases.counted(forgetting)

    /** [read], with a failure to read the key of a mint that threw named by its [handle]. */
    private suspend fun <T> readUnfinished(handle: PersonaKeyHandle, read: suspend () -> T): T = try {
        read()
    } catch (failure: IllegalStateException) {
        currentCoroutineContext().ensureActive()
        throw UnreadableMintKeyException(handle, failure)
    }

    /**
     * The methods [recovery] gives under [inception]'s salt, as [incept] records them, when the
     * inception commits to exactly those: the retry of the call that signed it. `null` otherwise.
     */
    private suspend fun methodsCommittedBy(inception: Inception, recovery: List<RecoveryKeySource>): List<RecordedRecovery>? {
        val salt = inception.salt
        val methods = recovery.map { source -> source.methodFor(salt.copyOf()) }
        val asked = methods.map { Commitment.of(it.committedKey(), salt) }.distinct().sorted()
        return if (asked == inception.recoveryCommitments) methods.asIndex() else null
    }

    /**
     * Every persona this device holds whose current key reads back, in id order. The personas it
     * leaves out are [withheldPersonas].
     */
    public fun personas(): List<StoredPersona> = state.value.let { s ->
        s.entries.values.filter { s.withheld(it) == null }.map { it.stored(s.keys.getValue(it.current.handle)) }
    }

    /**
     * Every persona [personas] leaves out and why, in id order, so an app can tell "this device holds
     * no other persona" from "it holds one it can't show". Both lists empty means none is left.
     *
     * **A [forgetAll] under way is the exception.** The personas it is erasing are in neither list,
     * since its mark names only the ones it keeps. That lasts until the wipe finishes, and until then
     * [pending] lists those of their keys that are still in the key store.
     *
     * The two lists are two reads. A forget that starts between them can put a persona in both, and
     * an [adopt] between them, of a persona whose current key did not read, can leave it out of both.
     *
     * @sample us.tractat.kuilt.identity.sampleWithheldPersonas
     */
    public fun withheldPersonas(): List<WithheldPersona> = state.value.let { s ->
        s.entries.values.mapNotNull { entry -> s.withheld(entry)?.let { WithheldPersona(entry.persona, it) } }
    }

    /**
     * The handles of this device's keys for [persona]: its former keys, then its current one, last.
     * Empty for a persona not here. It answers for the personas in [personas] and in
     * [withheldPersonas] alike.
     *
     * It is what this store recorded, not what the key store holds now. A key that does not read is
     * listed, and so is one that is gone, so a handle here that [DeviceKeyStore.personaKeyHandles]
     * does not list is a key this device has lost. A former key is one an [adopt] replaced, or one
     * [open] found and bound without making it current. The order among former keys says nothing about
     * their age.
     *
     * @sample us.tractat.kuilt.identity.sampleWithheldPersonas
     */
    public fun keyHandles(persona: PersonaId): List<PersonaKeyHandle> = state.value.entries[persona]?.handles.orEmpty()

    /** [persona]'s graph as this device holds it, or `null` for a persona it does not hold. */
    public fun graph(persona: PersonaId): PersonaGraph? = state.value.held(persona)?.graph

    /**
     * The tombstone this device keeps of [persona], a retired persona it [forget]s: the retirement
     * and the statements it stands on, enough to show a host that has not heard. `null` for any other
     * persona, a retired one this device still holds included ([graph] has that).
     */
    public fun tombstone(persona: PersonaId): PersonaGraph? = state.value.tombstones[persona]

    /**
     * Notes that [recorded], a recovery method, serves [persona]. Recording a method again replaces
     * what was kept for its key.
     *
     * [mint] records every method its sources give, in the same write as the inception, so a minted
     * persona needs no call here. Call it for a persona this device holds some other way ([adopt],
     * [open] from another build) or for a method made after the mint.
     *
     * A [RecordedRecovery.Passkey] is how the writer on this device knows a key is the passkey's, and
     * refuses to endorse it ([endorse], #4105). A passkey recorded on another device only is guarded
     * here only once a statement it signed shows its rpId.
     *
     * Each record is checked against the persona's inception, which this device holds with its salt.
     * A passkey's is refused unless the persona commits a passkey over its key under exactly that
     * rpId; a [RecordedRecovery.P256] method's unless the persona commits its key as a P-256 key. A
     * P-256 record never replaces a passkey's record of the same key either, since that would drop the
     * rpId the guard reads. The record stays on this device: no statement names it, since a key
     * shared between two personas' inceptions would link them (spec Decided 26). It goes with the
     * persona when it is forgotten.
     *
     * @throws IllegalArgumentException when this device does not hold [persona], when the persona
     *   commits no P-256 recovery method over a [RecordedRecovery.P256]'s key, or when that key is
     *   recorded as a passkey already.
     * @throws PasskeyNotCommittedException when the persona commits no passkey over the key under its rpId.
     * @throws IllegalStateException when this store cannot be written.
     * @sample us.tractat.kuilt.identity.sampleForgetPersona
     */
    public suspend fun recordRecovery(persona: PersonaId, recorded: RecordedRecovery) {
        val method = recorded.method
        change { current ->
            val entry = requireNotNull(current.held(persona)) { "this device does not hold persona ${persona.value}" }
            when (recorded) {
                is RecordedRecovery.Passkey -> if (!entry.graph.committedAsPasskey(method, setOf(recorded.rpId))) {
                    throw PasskeyNotCommittedException(persona, method, recorded.rpId)
                }
                is RecordedRecovery.P256 -> {
                    require(entry.graph.namesARecoveryMethod(method)) {
                        "persona ${persona.value} commits no P-256 recovery method over ${method.value}"
                    }
                    require(entry.recovery.none { it.method == method && it is RecordedRecovery.Passkey }) {
                        "${method.value} is recorded as a passkey for persona ${persona.value}; a P-256 record would drop its rpId"
                    }
                }
            }
            if (recorded in entry.recovery) return@change current to Unit
            val recovery = (entry.recovery.filter { it.method != method } + recorded).sortedBy { it.method.value }
            current.with(entry.copy(recovery = recovery)) to Unit
        }
    }

    /** The recovery methods recorded for [persona], in `did:key` order; none for a persona not held. */
    public fun recoveryMethods(persona: PersonaId): List<RecordedRecovery> = state.value.held(persona)?.recovery.orEmpty()

    /**
     * The recovery methods recorded for [persona] and for no other persona this device holds, in
     * `did:key` order: what the app may offer to remove once [persona] is retired (spec Decided 23).
     * None for a persona not held, so ask before [forget].
     *
     * The answer is this device's alone. A method recorded for another persona only on another device
     * looks unshared here.
     */
    public fun recoveryMethodsServingOnly(persona: PersonaId): List<DidKey> {
        val s = state.value
        val entry = s.held(persona) ?: return emptyList()
        val elsewhere = s.entries.values.filter { it.persona != persona && !it.forgetting }.flatMap { it.recovery }.map { it.method }.toSet()
        return entry.recovery.map { it.method }.filter { it !in elsewhere }
    }

    /**
     * [by] endorses [key], whose sealing key is [sealingKey], at [rank], in [persona] as this device
     * holds it: [key] speaks for the persona from then on, here and on every device the statement
     * reaches.
     *
     * The write reads this store's graph and recovery index for [persona], so the passkey guard
     * (#4105) sees every rpId this device recorded with no help from the caller: an endorsement of a
     * key the persona commits as a passkey is [Refused][PersonaWrite.Refused]. It also refuses, with
     * nothing signed, every write the persona's rules would not count, and a write from a [by] whose
     * last statement this store does not hold yet; the full list is on the graph-level form.
     *
     * A [Written][PersonaWrite.Written] statement is the key's head first and is kept here before it
     * returns, as [merge] keeps one; send it to the persona's other devices. When keeping it throws,
     * the key still holds it, and the next [open] merges it.
     *
     * The guard reads the index as it stands when this is called. A passkey recorded after the
     * endorsement of its key signed, here or on another device, does not undo it, and nothing checks
     * a signed endorsement again.
     *
     * @throws IllegalArgumentException when this device does not hold [persona].
     * @throws IllegalStateException as [PersonaDeviceKey.signNext] does, or when this store cannot be written.
     * @sample us.tractat.kuilt.identity.samplePersonaWrites
     */
    public suspend fun endorse(persona: PersonaId, by: PersonaDeviceKey, key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank): PersonaWrite<Endorsement> =
        keptWrite(persona) { graph, index -> graph.endorse(by, key, sealingKey, rank, index) }

    /**
     * The recovery method [by] endorses [key] at [rank] in [persona] as this device holds it: how a
     * person who lost every device adds a new one. Guarded and kept as [endorse] is, and refused as
     * well when [by] is not a recovery method the persona commits, and when the statement [by] signed
     * does not count once merged: a passkey's signature from a page other than `https://<rpId>`
     * opens its commitment and still counts for nothing. Such a statement is not kept.
     *
     * Nothing keeps a recovery-signed statement but this store, so when keeping it throws, call this
     * again.
     *
     * @throws IllegalArgumentException when this device does not hold [persona].
     * @throws IllegalStateException when [by] cannot sign here, or this store cannot be written.
     */
    public suspend fun endorseAsRecovery(persona: PersonaId, by: StatementSigner, key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank): PersonaWrite<Endorsement> =
        keptRecoveryWrite(persona, by) { graph, index -> graph.endorseAsRecovery(by, key, sealingKey, rank, index) }

    /**
     * [by] revokes [key] in [persona] as this device holds it: [key] no longer speaks for the persona,
     * here or on any device the statement reaches. How a trusted device revokes a lost one.
     *
     * Signed as [PersonaGraph.revoke] signs, from this store's graph of the persona: [keep] spares the
     * endorsements [key] made when it is the first key, and a revocation that would cut [by] off is
     * refused. [Refused][RevocationOutcome.Refused], with nothing signed or kept, when [by] has no
     * authority here (an ordinary device, a stranger), the persona is retired, [key] is a recovery
     * method, or this store does not hold [by]'s last statement yet; the full list is on the
     * graph-level form.
     *
     * A [Revoked][RevocationOutcome.Revoked] revocation is the key's head first and is kept here
     * before it returns, as [endorse] keeps an endorsement; send it to the persona's other devices.
     * When keeping it throws, the key still holds it, and the next [open] merges it.
     *
     * The answer names the hosts to tell ([hostsToTell][RevocationOutcome.Revoked.hostsToTell]): the
     * issuers of the passes this device holds for the persona, read before anything is signed. A host
     * only the revoked device visited is not among them, since its pass lives on that device; it
     * admits the revoked key until that pass runs out.
     *
     * @throws IllegalArgumentException when this device does not hold [persona].
     * @throws IllegalStateException as [PersonaDeviceKey.signNext] does, or when this store cannot be written.
     * @throws Exception whatever [DeviceKeyStore.grants] throws, unchanged, with nothing signed.
     * @sample us.tractat.kuilt.identity.samplePersonaWrites
     */
    public suspend fun revoke(persona: PersonaId, by: PersonaDeviceKey, key: DidKey, keep: Set<DidKey> = emptySet()): RevocationOutcome =
        revoking(persona) { keptWrite(persona) { graph, _ -> graph.revoke(by, key, keep) } }

    /**
     * The recovery method [by] revokes [key] in [persona] as this device holds it: how a person whose
     * persona has no trusted device left removes a lost one. Kept as [endorseAsRecovery] keeps an
     * endorsement, and signed as [PersonaGraph.revokeAsRecovery] signs: [keep] spares the
     * endorsements [key] made when it is the first key, and is signed as given.
     *
     * [Refused][RevocationOutcome.Refused], with nothing kept, when [by] is not a recovery method the
     * persona commits, the persona is retired, [key] is a recovery method, [keep] names a key [by]'s
     * context never mentions, or the revocation [by] signed does not count once merged, as
     * [endorseAsRecovery] says.
     *
     * Nothing keeps a recovery-signed statement but this store, so when keeping it throws, call this
     * again.
     *
     * The answer names the hosts to tell as [revoke]'s does, with the same gap: a host only the
     * revoked device visited is not named, and admits the revoked key until its pass runs out.
     *
     * @throws IllegalArgumentException when this device does not hold [persona].
     * @throws IllegalStateException when [by] cannot sign here, or this store cannot be written.
     * @throws Exception whatever [DeviceKeyStore.grants] throws, unchanged, with nothing signed.
     */
    public suspend fun revokeAsRecovery(persona: PersonaId, by: StatementSigner, key: DidKey, keep: Set<DidKey> = emptySet()): RevocationOutcome =
        revoking(persona) { keptRecoveryWrite(persona, by) { graph, _ -> graph.revokeAsRecovery(by, key, keep) } }

    /**
     * Signs and keeps a revocation in [persona] with [write], answering the hosts to tell. They are
     * read before [write] runs, as [retiring] reads them, so a key store that cannot list its passes
     * throws with nothing signed rather than after the revocation is kept.
     */
    private suspend fun revoking(persona: PersonaId, write: suspend () -> PersonaWrite<Revocation>): RevocationOutcome {
        val before = state.value
        requireNotNull(before.held(persona)) { "this device does not hold persona ${persona.value}" }
        val hostsToTell = keys.grants().issuersOfPassesHeldBy(persona, before.keysToTellOf(persona))
        return when (val written = write()) {
            is PersonaWrite.Refused -> RevocationOutcome.Refused(written.reason)
            is PersonaWrite.Written -> RevocationOutcome.Revoked(written.statement, hostsToTell)
        }
    }

    /**
     * [by], one of this device's keys for [persona], retires it: no key speaks for the persona again,
     * here or on any host that hears it, and every pass it holds or issued is void. For a persona whose
     * inception commits no recovery method; one that commits one is retired by a recovery method only
     * ([retireAsRecovery]), so a stolen device cannot, and this is [Refused][RetirementOutcome.Refused].
     *
     * Done on this device alone, with no host reachable: the retirement is signed, kept here as
     * [merge] keeps one, and the passes naming the persona or one of its keys are erased from the key
     * store, but not those naming a key this device uses for another persona that is neither retired nor
     * being forgotten. The persona stays held,
     * retired, so a room acting as it still shows hosts the retirement;
     * [forget] it afterwards to keep only its [tombstone]. The [Retired][RetirementOutcome.Retired]
     * answer names the hosts to tell, read from the passes before they are erased, and the recovery
     * methods nothing else on this device needs.
     *
     * An ephemeral persona is never retired: it is held in no store, and ends with its process.
     *
     * **End the rooms acting as the persona first**, as [forget] says. A room that keeps a pass after
     * the hosts are read and before the erase has that pass erased, and its host is missing from
     * [hostsToTell][RetirementOutcome.Retired.hostsToTell]. #4177 tracks reading the hosts and erasing
     * the passes as one step.
     *
     * [Refused][RetirementOutcome.Refused], with nothing signed or erased, when the persona is retired
     * already, or [by] has no authority to retire it. Refused too, with nothing erased, if the
     * retirement it signed does not retire the persona once merged.
     *
     * @throws IllegalArgumentException when this device does not hold [persona].
     * @throws IllegalStateException as [PersonaDeviceKey.signNext] does, or when this store cannot be written.
     * @throws Exception whatever [DeviceKeyStore.grants] or [DeviceKeyStore.forgetGrants] throws, unchanged.
     *   A throw from the erase comes after the retirement is kept, and the next [open] finishes the erase,
     *   but **the hosts to tell are lost**: a second call is [Refused][RetirementOutcome.Refused], since the
     *   persona is retired, and the erase leaves no pass to read them from. A crash after [by] signs and
     *   before the retirement is kept ends the same way, since the next [open] merges [by]'s last
     *   statement and then erases. #4177 tracks keeping them.
     * @sample us.tractat.kuilt.identity.sampleRetirePersona
     */
    public suspend fun retire(persona: PersonaId, by: PersonaDeviceKey): RetirementOutcome =
        retiring(persona) { graph -> graph.retire(by) }

    /**
     * The recovery method [by] retires [persona], as [retire] does for a device: the only way to retire
     * a persona whose inception commits a recovery method. A bee board's owner retires its persona
     * this way when it deletes the board, with the passkey it made at the start.
     *
     * [Refused][RetirementOutcome.Refused] when the persona is retired already, [by] is not one of
     * its recovery methods, or the retirement [by] signed does not retire it once merged, as
     * [endorseAsRecovery] says; nothing is kept or erased then. End the rooms acting as the persona
     * first, as [retire] says.
     *
     * @throws IllegalArgumentException when this device does not hold [persona].
     * @throws IllegalStateException when [by] cannot sign here, or this store cannot be written.
     * @throws Exception whatever [DeviceKeyStore.grants] or [DeviceKeyStore.forgetGrants] throws, unchanged.
     *   A throw from the erase comes after the retirement is kept, and loses the hosts to tell, as [retire] says.
     */
    public suspend fun retireAsRecovery(persona: PersonaId, by: StatementSigner): RetirementOutcome =
        retiring(persona) { graph -> graph.retireAsRecovery(by) }

    /**
     * Signs [persona]'s retirement with [write] and keeps it, answering what the app does next. The
     * hosts to tell and the recovery methods to offer are read first: keeping the retirement erases
     * the passes the hosts are read from.
     */
    private suspend fun retiring(persona: PersonaId, write: suspend (PersonaGraph) -> PersonaWrite<Retirement>): RetirementOutcome {
        val before = state.value
        val entry = requireNotNull(before.held(persona)) { "this device does not hold persona ${persona.value}" }
        val toOffer = recoveryMethodsServingOnly(persona)
        val hostsToTell = keys.grants().issuersOfPassesHeldBy(persona, before.keysToTellOf(persona))
        return when (val written = write(entry.graph)) {
            is PersonaWrite.Refused -> RetirementOutcome.Refused(written.reason)
            is PersonaWrite.Written -> {
                val merged = merge(persona, listOf(written.statement))
                if (merged.graph.isRetired) {
                    RetirementOutcome.Retired(written.statement, merged.graph.tombstone(scheme), hostsToTell, toOffer)
                } else {
                    RetirementOutcome.Refused(notCounted(written.statement.proposer))
                }
            }
        }
    }

    /**
     * [keptWrite] for a recovery method [by]: [Refused][PersonaWrite.Refused] when the statement it
     * signed does not count once merged, which a signature that opens the persona's commitment can
     * still fail to (a passkey's assertion from an origin other than `https://<rpId>`). The merge
     * keeps no statement whose signature fails to verify, which is that passkey's case, and a recovery
     * method keeps no counter, so nothing is spent. A statement that verifies and still does not count
     * would be kept all the same, in the graph and on disk, while this answers
     * [Refused][PersonaWrite.Refused]. Only the graph's own refusal to sign for a method the persona
     * never committed stops that case arising; dropping such a statement here is #4313.
     */
    private suspend fun <S : PersonaScopedStatement> keptRecoveryWrite(
        persona: PersonaId,
        by: StatementSigner,
        write: suspend (PersonaGraph, List<RecordedRecovery>) -> PersonaWrite<S>,
    ): PersonaWrite<S> {
        val entry = requireNotNull(state.value.held(persona)) { "this device does not hold persona ${persona.value}" }
        val result = write(entry.graph, entry.recovery)
        if (result !is PersonaWrite.Written) return result
        val merged = merge(persona, listOf(result.statement))
        return if (result.statement.hash in merged.graph.counted) result else PersonaWrite.Refused(notCounted(by.key))
    }

    private fun notCounted(by: DidKey): String =
        "the statement ${by.value} signed does not count in this persona, so nothing was kept: a passkey's signature counts " +
            "only from the page https://<rpId>, and any signature must verify"

    /**
     * Runs [write] on [persona]'s graph and recovery index, read together from one snapshot, and
     * keeps what it signs through [merge]. No lock is held while [write] signs, since signing calls
     * the key store.
     */
    private suspend fun <S : PersonaStatement> keptWrite(
        persona: PersonaId,
        write: suspend (PersonaGraph, List<RecordedRecovery>) -> PersonaWrite<S>,
    ): PersonaWrite<S> {
        val entry = requireNotNull(state.value.held(persona)) { "this device does not hold persona ${persona.value}" }
        val result = write(entry.graph, entry.recovery)
        if (result is PersonaWrite.Written) merge(persona, listOf(result.statement))
        return result
    }

    /**
     * Asks [approver] whether [request]'s person lets its agent act for it, and when the answer is
     * yes, [by] signs that [Delegation] and this store keeps it: how a person's device makes an agent
     * its own. [Delegated][DelegationOutcome.Delegated] carries the delegation; hand its
     * [wire][Delegation.wire] to the agent.
     *
     * **The person's first yes comes from the hook.** The approver decides what is granted: the scopes
     * and expiry its [DelegationAnswer] names, at most those asked for. It answers `null` to refuse, and
     * that is [Declined][DelegationOutcome.Declined], with nothing signed or kept. The approver runs
     * with no lock held, so it may take as long as a person does to answer.
     *
     * **A renewal is silent.** An agent asking for no more than the person last gave it is answered
     * without the approver, and [renewed][DelegationOutcome.Delegated.renewed] says so. No more means no
     * scope the last delegation lacks, and no longer a period, from now to the expiry asked for, than
     * the last one had from its signing to its expiry. So an agent renews by asking for the period it
     * holds, `notAfter - issuedAt`, or less. A renewal for less narrows what the next is measured by.
     * The exact terms it last had are handed back as they were signed, with nothing new signed or kept.
     *
     * The last delegation stands for the person's yes only while it is good itself: signed by a key that
     * still speaks for the person, its signature checked again; not cut off by [revokeAgent]; not dated
     * ahead of [clock], nor run out, by more than [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS]. Otherwise,
     * and for anything more, the approver is asked again. It is asked, too, when this store holds the
     * agent's persona as well, and when the agent already has 256 delegations not yet run out. A
     * revocation that lands while a renewal is being signed stops it. To stop an agent renewing, revoke
     * it: silence is not a no.
     *
     * **Only a short delegation is signed.** A request whose [notAfter][DelegationRequest.notAfter] is
     * more than [Delegation.MAX_UNHEARD_LIFETIME_MILLIS] after now, [Grant.NO_EXPIRY] and anything just
     * short of it included, is [Refused][DelegationOutcome.Refused] before the approver is asked, and
     * so is one whose expiry is not after now. A delegation that short is honoured for no longer than
     * its own expiry, wherever it goes, whether or not its person's revocations reach there. A longer
     * one is [delegateUntilRevoked]'s.
     *
     * Refused before the approver is asked, too, when [by] does not speak for the person in its graph
     * as this device holds it, or the person is retired. Any key that speaks for the person may sign,
     * a trusted one or not: a delegation adds no power the signing key lacks, and dies with that key's
     * revocation.
     *
     * The delegation is dated when the approver has answered, by [clock]: its
     * [issuedAt][Delegation.issuedAt] is then. When the grant has run out by then, or [clock] went
     * back far enough that it would now live past the ceiling, it is refused, with nothing signed.
     *
     * The store keeps every delegation it signs, with its person, in the order signed ([delegations]),
     * and forgets them with the person. Keeping one drops those that ran out more than
     * [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] ago, which no verifier honours any more, and with an
     * agent's last such delegation the cutoff that voided it. The write that keeps one is the last step: when it throws, the
     * delegation was signed but never returned, and nothing holds it. A caller cancelled during that
     * write is the exception: the write runs on, shielded, so the store may keep a delegation this call
     * never returns. [delegations] lists it.
     *
     * The person's graph is read again under the store's lock before the delegation is kept. When the
     * person was retired, or [by] stopped speaking for it, while [by] signed, the signed delegation is
     * dropped and the call is [Refused][DelegationOutcome.Refused].
     *
     * Delegate to one agent persona from one person persona only. An agent delegated by two of a
     * person's personas links them for anyone shown both delegations.
     *
     * @throws IllegalArgumentException when this device does not hold [request]'s person.
     * @throws IllegalStateException when [approver] grants a scope [request] did not ask for, or an
     *   expiry later than it asked for, when [by] cannot sign here, or when this store cannot be
     *   written. Nothing is kept.
     * @sample us.tractat.kuilt.identity.sampleDelegate
     */
    public suspend fun delegate(
        by: PersonaDeviceKey,
        request: DelegationRequest,
        clock: Clock = Clock.System,
        approver: DelegationApprover,
    ): DelegationOutcome = sign(by, request, clock, approver, longLived = false)

    /**
     * [delegate], for a delegation that lives until the person revokes it: the only call that signs one
     * longer than [Delegation.MAX_UNHEARD_LIFETIME_MILLIS], [Grant.NO_EXPIRY] included. Ask for one
     * with a [DelegationRequest] whose [notAfter][DelegationRequest.notAfter] is [Grant.NO_EXPIRY]; the
     * approver may grant a shorter time, and kuilt signs what it grants.
     *
     * It is [delegate] in every other way: the approver is asked, and an agent asking for no more than it
     * was last given is not put to it again; [by] must speak for the person, which must not be retired; the delegation is
     * dated when the approver has answered, and kept with the person.
     *
     * **Where it is honoured.** A long-lived delegation counts only at a verifier that has heard the
     * person ([PersonaCache.hear]): one of the person's devices showed it the person's revocation list.
     * Elsewhere it is [Unrevocable][DelegationVerdict.Unrevocable], since a revocation could never reach
     * there. So publish the list ([publishRevocations]) to every verifier the agent will use, before
     * the agent needs it there. To end it, [revokeAgent], then publish again.
     *
     * @throws IllegalArgumentException when this device does not hold [request]'s person.
     * @throws IllegalStateException as [delegate] does.
     * @sample us.tractat.kuilt.identity.sampleDelegateUntilRevoked
     */
    public suspend fun delegateUntilRevoked(
        by: PersonaDeviceKey,
        request: DelegationRequest,
        clock: Clock = Clock.System,
        approver: DelegationApprover,
    ): DelegationOutcome = sign(by, request, clock, approver, longLived = true)

    /** [delegate] and [delegateUntilRevoked]: a lifetime past the ceiling only when [longLived]. */
    private suspend fun sign(
        by: PersonaDeviceKey,
        request: DelegationRequest,
        clock: Clock,
        approver: DelegationApprover,
        longLived: Boolean,
    ): DelegationOutcome {
        val person = request.person
        requireNotNull(state.value.held(person)) { "this device does not hold persona ${person.value}" }
        renew(by, request, clock, longLived)?.let { return it }
        val asked = state.value.held(person) ?: return forgottenMeanwhile(person)
        refusalToSign(asked, request.agent, by, request.notAfter, clock.millis(), longLived)?.let { return DelegationOutcome.Refused(it) }
        val answer = approver.answer(request) ?: return DelegationOutcome.Declined
        check(request.scopes.containsAll(answer.scopes)) {
            "the approver granted scopes the request did not ask for: ${(answer.scopes - request.scopes).map { it.value }}"
        }
        check(answer.notAfter <= request.notAfter) { "the approver granted until ${answer.notAfter}, later than the ${request.notAfter} asked for" }
        val signedAt = clock.millis()
        val answered = state.value.held(person) ?: return forgottenMeanwhile(person)
        refusalToSign(answered, request.agent, by, answer.notAfter, signedAt, longLived)?.let { return DelegationOutcome.Refused(it) }
        val delegation = Delegation.issue(by, GrantAuthority.Persona(person, by.id), GrantSubject.Persona(request.agent), answer.scopes, signedAt, answer.notAfter)
        return change { current ->
            val entry = current.held(person) ?: return@change current to forgottenMeanwhile(person)
            // Signed outside the lock: a retirement, a revoked key or a revoked agent kept meanwhile voids what was signed.
            refusalToSign(entry, request.agent, by, answer.notAfter, signedAt, longLived)?.let { return@change current to DelegationOutcome.Refused(it) }
            current.with(entry.keeping(delegation, signedAt)) to DelegationOutcome.Delegated(delegation, renewed = false)
        }
    }

    /**
     * Answers [request] without the approver, on the strength of the last delegation the person gave its
     * agent ([approvalFor]), or `null` when that does not cover it and the approver must be asked.
     *
     * That delegation is read back from the store, so its signature is checked here, each time, and its
     * signer is judged by the person's graph as it is now. All of it but the signature is judged again
     * under the store's lock, once the renewal is signed: a revocation kept meanwhile, whatever clock
     * dated it, drops the renewal. So does another delegation to the agent, since this one was not
     * measured against it. Either way the request is judged afresh, against what the store holds then.
     */
    private suspend fun renew(by: PersonaDeviceKey, request: DelegationRequest, clock: Clock, longLived: Boolean): DelegationOutcome.Delegated? {
        val person = request.person
        while (true) {
            val now = clock.millis()
            val approval = state.value.approvalFor(by, request, now, longLived) ?: return null
            if (!approval.isSignedByIssuer(scheme)) return null
            // Signing the same terms again would only add an entry, for ever when they have no expiry.
            val asGiven = approval.isFor(request)
            val renewal = if (asGiven) {
                approval
            } else {
                Delegation.issue(by, GrantAuthority.Persona(person, by.id), GrantSubject.Persona(request.agent), request.scopes, now, request.notAfter)
            }
            val kept = change { current ->
                when {
                    current.approvalFor(by, request, now, longLived) != approval -> current to false
                    asGiven -> current to true
                    else -> current.with(current.entries.getValue(person).keeping(renewal, now)) to true
                }
            }
            if (kept) return DelegationOutcome.Delegated(renewal, renewed = true)
        }
    }

    /**
     * The delegation that stands for the person's yes to [request] at [now], its signature not yet
     * checked: the last one this store gave the agent, when it still counts and covers all of [request].
     * `null` when there is none, and the approver is asked.
     *
     * Never one while this store holds the agent's persona too. A renewal is the person's word, and must
     * not come from a store that holds the key it would empower.
     */
    private fun State.approvalFor(by: PersonaDeviceKey, request: DelegationRequest, now: Long, longLived: Boolean): Delegation? {
        val entry = held(request.person) ?: return null
        if (request.agent in entries || refusalToSign(entry, request.agent, by, request.notAfter, now, longLived) != null) return null
        val given = entry.delegations.filter { it.subject.persona == request.agent }
        val last = given.lastOrNull() ?: return null
        val cutoff = entry.agentCutoffs[request.agent]
        val stands = last.issuer.persona == request.person &&
            entry.graph.isValid(last.issuer.signer) &&
            (cutoff == null || last.issuedAt >= cutoff) &&
            !isPostDated(last.issuedAt, now) &&
            !passHasRunOut(last.notAfter, now)
        val covers = last.scopes.containsAll(request.scopes) && last.lastsAsLongAs(now, request.notAfter)
        val addsTooMany = !last.isFor(request) && given.count { !passHasRunOut(it.notAfter, now) } >= MAX_LIVE_RENEWALS
        return last.takeIf { stands && covers && !addsTooMany }
    }

    /** Whether this delegation holds exactly the terms [request] asks for. */
    private fun Delegation.isFor(request: DelegationRequest): Boolean = scopes == request.scopes && notAfter == request.notAfter

    /** Whether this delegation's whole period, signing to expiry, is at least the one from [now] to [notAfter], which is after it. */
    private fun Delegation.lastsAsLongAs(now: Long, notAfter: Long): Boolean =
        // Each expiry is after its start, so each true difference is in (0, 2^64), and its bits read as unsigned are it.
        this.notAfter == Grant.NO_EXPIRY || (notAfter != Grant.NO_EXPIRY && (notAfter - now).toULong() <= (this.notAfter - issuedAt).toULong())

    /**
     * The delegations this device signed for [persona] through [delegate], oldest first; none for a
     * persona not held. An expired one is included until the first [delegate] that keeps another more
     * than [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] after it ran out.
     */
    public fun delegations(persona: PersonaId): List<Delegation> = state.value.held(persona)?.delegations.orEmpty()

    /**
     * Revokes every delegation [person] gave [agent] before now, by [clock], and returns the cutoff: a
     * delegation to [agent] issued before it is void wherever [person]'s list is heard
     * ([publishRevocations], [PersonaCache.hear]), and one issued at or after it is not, so [person]
     * can delegate to [agent] again.
     *
     * The cutoff is a millisecond past now, and past the latest [Delegation.issuedAt] this store gave
     * [agent], so it voids every delegation this store signed to it, one signed in this same
     * millisecond or under a clock since set back included. A cutoff only moves later: revoking again
     * keeps the later of the two, as [RevocationList.revoke] does.
     *
     * This records the cutoff on this device and tells no one: publish the list, and carry it to each
     * verifier, for the revocation to reach them. Until it does, a verifier keeps honouring a short
     * delegation until its [Delegation.notAfter]. The list is this device's, kept with [person] and
     * forgotten with it; another device of [person] keeps its own.
     *
     * Returns once the cutoff is written. A write that throws records nothing, and a retry records it.
     *
     * @throws IllegalArgumentException when this device does not hold [person], or [agent] is
     *   [person].
     * @throws IllegalStateException when this store cannot be written.
     * @sample us.tractat.kuilt.identity.samplePublishRevocations
     */
    public suspend fun revokeAgent(person: PersonaId, agent: PersonaId, clock: Clock = Clock.System): Long {
        require(agent != person) { "a persona does not delegate to itself, so it cannot revoke itself as an agent: ${person.value}" }
        val now = clock.millis()
        return change { current ->
            val entry = requireNotNull(current.held(person)) { "this device does not hold persona ${person.value}" }
            val latest = entry.delegations.filter { it.subject.persona == agent }.maxOfOrNull { it.issuedAt }
            val wanted = maxOf(now.plusOneSaturated(), latest?.plusOneSaturated() ?: Long.MIN_VALUE)
            val held = entry.agentCutoffs[agent]
            if (held != null && held >= wanted) {
                current to held
            } else {
                current.with(entry.copy(agentCutoffs = entry.agentCutoffs + (agent to wanted))) to wanted
            }
        }
    }

    /**
     * Each agent [persona] revoked through [revokeAgent], with its cutoff: this device's delegation
     * revocation list for [persona], every cutoff it holds. Empty for a persona not held. A cutoff goes
     * once every delegation it voided here has run out and [delegate] has dropped the last of them.
     */
    public fun agentCutoffs(persona: PersonaId): Map<PersonaId, Long> = state.value.held(persona)?.agentCutoffs.orEmpty()

    /**
     * [person]'s delegation revocation list, signed by [by]: what the app carries to every verifier that
     * checks [person]'s delegations, which takes it with [PersonaCache.hear]. Send it after each
     * [revokeAgent], and whenever the app likes: an empty list says "my revocations reach you", which a
     * verifier needs before it honours a delegation from [delegateUntilRevoked].
     *
     * It holds every cutoff in [agentCutoffs] but those that can no longer matter: an agent's cutoff is
     * left out once this store gave the agent at least one delegation before it, and every such
     * delegation has run out at now, by [clock], by [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS]. A
     * delegation with no expiry never runs out, so its agent's cutoff is always in. A cutoff for an
     * agent this store never delegated to is always in too, since another of the person's devices may
     * have. That keeps the list under [PublishedRevocations.MAX_BYTES], 377 agents, past which a
     * verifier merges none of it; a list that would hold more is never signed.
     *
     * Any key valid for [person] may sign, as for [delegate]; the list counts at a verifier only while
     * [by] is valid there. Nothing is written.
     *
     * @throws IllegalArgumentException when this device does not hold [person].
     * @throws IllegalStateException when [person] is retired, [by] does not speak for it, the list would
     *   hold more than the 377 agents [PublishedRevocations.MAX_BYTES] holds (checked on the count,
     *   before anything is encoded), or [by] cannot sign here.
     * @sample us.tractat.kuilt.identity.samplePublishRevocations
     */
    public suspend fun publishRevocations(person: PersonaId, by: PersonaDeviceKey, clock: Clock = Clock.System): PublishedRevocations {
        val entry = requireNotNull(state.value.held(person)) { "this device does not hold persona ${person.value}" }
        check(!entry.graph.isRetired) { "persona ${person.value} is retired: every delegation it signed is cut, with no list" }
        check(entry.graph.isValid(by.id)) { "${by.id.value} does not speak for persona ${person.value}" }
        val now = clock.millis()
        val kept = entry.agentCutoffs.filter { (agent, cutoff) -> entry.needsCutoff(agent, cutoff, now) }
        // Checked before encoding: a list long enough would overflow a field's u16 length instead.
        check(kept.size <= PublishedRevocations.MAX_AGENTS) {
            "persona ${person.value}'s revocation list would hold ${kept.size} agents, past the " +
                "${PublishedRevocations.MAX_BYTES} bytes a verifier merges, which hold ${PublishedRevocations.MAX_AGENTS}"
        }
        return PublishedRevocations.issue(by, GrantAuthority.Persona(person, by.id), kept)
    }

    /**
     * Why [by] may not sign a delegation in [entry]'s persona to [agent] until [notAfter], at [now], one
     * past the ceiling only when [longLived]; `null` when it may. One dated before [agent]'s cutoff
     * ([revokeAgent]) is refused: every verifier that heard the list would answer
     * [DelegationVerdict.Revoked] from the moment it was signed.
     */
    private fun refusalToSign(entry: Entry, agent: PersonaId, by: PersonaDeviceKey, notAfter: Long, now: Long, longLived: Boolean): String? {
        val graph = entry.graph
        val cutoff = entry.agentCutoffs[agent]
        return when {
            graph.isRetired -> "persona ${graph.persona.value} is retired"
            !graph.isValid(by.id) -> "${by.id.value} does not speak for persona ${graph.persona.value}"
            cutoff != null && now < cutoff -> "agent ${agent.value} is revoked until $cutoff, and it is $now: ask again from then"
            notAfter <= now -> "a delegation until $notAfter would have run out already: it is $now"
            // notAfter > now, so the true difference is in (0, 2^64), and its bits read as unsigned are it.
            !longLived && (notAfter - now).toULong() > Delegation.MAX_UNHEARD_LIFETIME_MILLIS.toULong() ->
                "a delegation until $notAfter would live past ${Delegation.MAX_UNHEARD_LIFETIME_MILLIS} ms from $now; sign a long one with delegateUntilRevoked"
            else -> null
        }
    }

    private fun forgottenMeanwhile(person: PersonaId): DelegationOutcome.Refused =
        DelegationOutcome.Refused("persona ${person.value} was forgotten before its delegation was kept; nothing was")

    /**
     * Erases [persona] from this device, and publishes nothing: every generation of this device's key
     * for it with its head, any key no persona names whose last statement is about it, every pass naming
     * it or one of its keys ([DeviceKeyStore.forgetGrants]), its graph, its
     * [StoredPersona.localDeviceId] and its recovery index. A key this device uses for another persona
     * is not one of its keys, even when its graph endorses it: that persona's passes stay, unless it is
     * itself retired or being forgotten.
     * Other devices and hosts are not told; a persona this device should stop speaking for is revoked or retired first.
     *
     * A retired persona leaves its [tombstone], so this device can still show the retirement.
     *
     * The persona is marked as being forgotten here first, and is gone from [personas] and [graph] from
     * then on; then the passes and keys are erased, and then the mark is replaced by nothing, or by the
     * tombstone. A crash or a throw midway leaves the mark, and the next [open], or calling this again,
     * finishes the erase. Forgetting a persona this device does not hold does nothing.
     *
     * A platform key store also erases the leftovers a crash left for each key (a `persona-*.tmp`).
     *
     * @throws IllegalStateException when this store cannot be written, or a [forgetAll] or
     *   [forgetPersonas] is under way.
     * @throws Exception whatever [DeviceKeyStore.forgetGrants], [DeviceKeyStore.forgetPersonaKey] or
     *   [DeviceKeyStore.personaKeyHandles] throws, unchanged, with the mark kept.
     * @sample us.tractat.kuilt.identity.sampleForgetPersona
     */
    public suspend fun forget(persona: PersonaId) {
        // Nothing to mark or erase, so nothing to refuse a mint or an adopt over: a refused mint with
        // recovery methods asks for each passkey again. A persona that arrives meanwhile is one that
        // arrived after this forget.
        if (state.value.entries[persona] == null) return
        forgetHeld(persona)
    }

    private suspend fun forgetHeld(persona: PersonaId): Unit = counted {
        val marked = change { current ->
            val entry = current.entries[persona] ?: return@change current to false
            if (entry.forgetting) current to true else current.with(entry.copy(forgetting = true)) to true
        }
        if (marked) finishForgetting(persona)
    }

    /**
     * Erases every persona from this device but those in [keep], and the device itself:
     * [DeviceKeyStore.forget] (the device key, every pass, and every persona key and head, pending and
     * damaged ones included, but what a kept persona keeps), then every graph, recovery index and
     * tombstone here but a kept persona's, and, when nothing is kept, this store's entry in its
     * [DurableStore]. For a person deleting their account. To forget every persona but keep the
     * device's own key and its standing with the hosts that let it in, use [forgetPersonas].
     *
     * **A kept persona stays as it was**: its graph, local device id, recovery index and delegations
     * here, each of its keys on this device, and its passes, as [DeviceKeyStore.forget] says: those
     * naming it or one of its keys, but a pass that also names the device key being erased, one this
     * build cannot read, and, when the key store's record of passes cannot be read back, every pass. It
     * signs as before after the next [DeviceKeyStore.deviceKey] makes a new device key: nothing it holds
     * names the device key. A persona in [keep] this store does not hold, or is forgetting, is ignored.
     *
     * What it reaches is this store and its key store. A device that hosts rooms also keeps a
     * [PersonaCache] (under [PersonaCache.DEFAULT_STORE_KEY]) and a [RevocationList] (under
     * [RevocationList.DEFAULT_STORE_KEY]), each in its own [DurableStore] entry, and both name other
     * people's personas; delete those entries too.
     *
     * A mark holding only the kept personas is written here first, and every other change refuses while
     * it stands. A crash or a throw midway leaves the mark, and the next [open] finishes the erase,
     * keeping exactly what the mark holds. **A wipe under way is never narrowed or widened**: calling
     * this again finishes it only when [keep] names every persona the mark keeps (one it names that
     * the mark does not hold is ignored), and any other call refuses, naming the kept personas, so a
     * retry that drops a kept persona cannot erase it. A store written by a build from before [keep]
     * refuses to open over a mark that keeps a persona. End every room built on this store's
     * [DeviceKeyStore] first, as [DeviceKeyStore.forget] says: a room still running keeps signing with
     * the keys it read.
     *
     * @param keep the personas to keep; none by default.
     * @throws IllegalStateException when this store cannot be written, or a wipe keeping a persona
     *   [keep] does not name is under way: call this with the personas the message names, or [open]
     *   the store again.
     * @throws Exception whatever [DeviceKeyStore.forget], [DurableStore.write] or [DurableStore.delete]
     *   throws, unchanged, with the mark kept.
     * @sample us.tractat.kuilt.identity.sampleForgetPersona
     */
    public suspend fun forgetAll(keep: Set<PersonaId> = emptySet()): Unit = counted {
        val marked = change(whileMarked = true) { current ->
            val next = current.wipingKeeping(keep)
            next to next
        }
        eraseAll(marked.kept())
        writes.withLock {
            withContext(NonCancellable) {
                // Lift only a mark keeping exactly what this erase spared. Another forgetAll may have
                // lifted it, and a later one marked again keeping fewer: lifting that before its own
                // erase would leave what it drops unerased with no mark for the next open to finish,
                // so it is that call's to lift. Compared by kept ids, not by identity: a forgetPersonas
                // under way rewrites the mark it finds as it finishes, keeping the same (none). Since
                // this marked, only forgets can have written (this one is counted, so mints and adopts
                // refuse), so an unmarked state is the kept personas, or a forgetPersonas mark this must
                // not drop.
                val now = state.value
                when {
                    !now.wiping || now.entries.keys != marked.entries.keys -> Unit
                    now.entries.isEmpty() -> {
                        // The empty store is what a delete the medium does not commit brings back: it names nothing.
                        store.write(storeKey, State.EMPTY.encode())
                        state.value = State.EMPTY
                        store.delete(storeKey)
                    }
                    else -> {
                        val lifted = now.wiped()
                        store.write(storeKey, lifted.encode())
                        state.value = lifted
                    }
                }
            }
        }
    }

    /**
     * Erases every persona from this device and keeps the device: what [forget] does for each persona
     * held, and then every persona key no persona names (pending mints and keys made for an [adopt]),
     * with the passes naming the persona each such key last signed for. The device key stays, and so do
     * the passes naming it from hosts that let the device in as itself. A retired persona leaves its
     * [tombstone], as [forget] says.
     *
     * What it reaches is this store and its key store, as [forgetAll] says: a host's [PersonaCache] and
     * [RevocationList] are kept elsewhere.
     *
     * A mark is written here first: every persona is marked as being forgotten, and every other change
     * refuses while the mark stands. A crash or a throw midway leaves the mark, and the next [open], or
     * calling this again, finishes the erase. End every room acting as one of these personas first: a
     * room still running keeps signing with the key it read.
     *
     * @throws IllegalStateException when this store cannot be written, or a [forgetAll] is under way.
     * @throws Exception whatever the key store throws, unchanged, with the mark kept.
     * @sample us.tractat.kuilt.identity.sampleForgetPersonas
     */
    public suspend fun forgetPersonas(): Unit = counted {
        change(whileMarked = true) { current ->
            check(!current.wiping) { current.standingForget() }
            current.clearingAll() to Unit
        }
        finishClearing()
    }

    /**
     * Takes [statements] into [persona]'s graph, as [PersonaGraph.merge] does, and keeps the result
     * before returning it. Merge what a write to the persona returns here, and what other devices send.
     *
     * When the persona is retired after the merge, every pass naming it or one of its keys is erased
     * from the key store ([DeviceKeyStore.forgetGrants]), since a retirement voids them all. A key this
     * device uses for another persona is not one of its keys, even when its graph endorses it: anyone who
     * knows a key can endorse it, so that persona's passes stay, unless it is itself retired or being
     * forgotten. The erase follows the write here, so a
     * crash between the two leaves the passes until the next [open], which erases them.
     * The erase does not say which hosts the passes came from: to retire a persona from this device,
     * call [retire] or [retireAsRecovery], which read them first.
     *
     * @throws IllegalArgumentException when this device does not hold [persona].
     * @throws IllegalStateException when [scheme][KeyScheme] cannot run, or this store cannot be written.
     * @throws Exception whatever [DeviceKeyStore.forgetGrants] throws, unchanged, after the merge is kept.
     */
    public suspend fun merge(persona: PersonaId, statements: Collection<PersonaStatement>): PersonaMerge {
        val merged = change { current ->
            val entry = requireNotNull(current.held(persona)) { "this device does not hold persona ${persona.value}" }
            val merged = entry.graph.merge(statements, scheme)
            current.with(entry.withGraph(merged.graph)) to merged
        }
        if (merged.graph.isRetired) keys.forgetGrants(persona, state.value.keysOnlyOf(persona))
        return merged
    }

    /**
     * Holds [key] as this device's key for [graph]'s persona, once another device has endorsed it:
     * the persona's first generation here when this device did not hold it, the next when it did, and
     * the same [StoredPersona.localDeviceId] either way. [graph] is merged into the one held here first.
     *
     * Answers `null`, and keeps nothing, when [key] does not speak for the persona in the merged graph
     * ([PersonaGraph.isValid]): its endorsement has not arrived yet, or it was revoked. A persona this
     * device keeps a [tombstone] of is merged with it, so it answers `null` there too.
     *
     * **A forget that runs while an adopt is under way wins**, as it does over a [mint]. [forget],
     * [forgetPersonas] and [forgetAll] may erase [key] meanwhile; the adopt then throws and keeps
     * nothing. Adopt again with a key this store still holds. Any forget that overlaps the adopt
     * refuses it, a forget of another persona included, and the caller pays a retry.
     *
     * @throws IllegalArgumentException when [key] is not one of this store's keys, is bound to another
     *   persona, or last signed a statement about another persona.
     * @throws IllegalStateException when [key] is being minted, adopted or reclaimed at the same time,
     *   cannot be read, the persona is being forgotten, a forget ran meanwhile, or this store cannot be
     *   written.
     *
     * @sample us.tractat.kuilt.identity.sampleAddADevice
     */
    public suspend fun adopt(key: PersonaDeviceKey, graph: PersonaGraph): StoredPersona? = holding(key.handle) {
        // Read before the key, so a forget that erases it before this write commits refuses the write.
        val epoch = erases.epoch
        val held = requireNotNull(keys.personaKey(key.handle)) { "persona key ${key.handle.value} is not one of this store's keys" }
        val head = held.lastSigned()?.let { PersonaStatement.decode(it) as? PersonaScopedStatement }
        require(head == null || head.persona == graph.persona) {
            "persona key ${key.handle.value} last signed for ${head?.persona?.value}, not ${graph.persona.value}"
        }
        change { current ->
            val owner = current.ownerOf(key.handle)
            require(owner == null || owner == graph.persona) { "persona key ${key.handle.value} is bound to ${owner?.value}" }
            val entry = current.entries[graph.persona]
            check(entry?.forgetting != true) { "persona ${graph.persona.value} is being forgotten" }
            erases.checkNoForgetSince(epoch, ADOPT)
            val base = entry?.graph ?: current.tombstones[graph.persona]
            val merged = base?.merge(graph.statements + graph.held, scheme)?.graph ?: graph
            if (!merged.isValid(held.id)) return@change current to null
            val next = when {
                // A pending mint on this key made this inception: its methods are this persona's.
                entry == null -> {
                    val planned = current.pending[key.handle]?.let { methodsPlannedFor(key.handle, it, merged.inceptionStatement) }.orEmpty()
                    Entry(merged, newLocalDeviceId(), Generation(key.handle, 1), former = emptyList(), recovery = planned)
                }
                entry.current.handle == key.handle -> entry.withGraph(merged)
                else -> entry.copy(
                    graph = merged,
                    current = Generation(key.handle, entry.current.generation + 1),
                    former = (entry.former + entry.current.handle - key.handle).distinct(),
                )
            }
            current.withoutPending(listOf(key.handle)).with(next, held) to next.stored(held)
        }
    }

    /**
     * The handles [keys] lists that no persona here names and no call here is working on: keys from a
     * [mint] whose last write failed, keys made for an [adopt] not yet called, and keys a reinstall
     * left behind whose last statement says nothing this store can bind them by.
     *
     * A key whose [mint] kept its plan is left out: the next mint finishes it with that plan and asks
     * no source, where reclaiming it would drop the plan and have the next mint ask again, a passkey
     * source making a second passkey.
     *
     * Each stays until the app, after its own check, calls [reclaimPending].
     */
    public suspend fun pending(): List<PersonaKeyHandle> {
        val listed = keys.personaKeyHandles()
        val current = state.value
        val bound = current.boundHandles()
        val working = busyLock.withLock { busy.toSet() }
        return listed.filter { it !in bound && it !in working && it !in current.pending }
    }

    /**
     * Erases the key under [handle], with its head, from [keys]: the only way this store deletes a
     * key. Call it on a [pending] handle once the app has checked it holds nothing to keep. The key of
     * a [mint] that threw and kept no plan is one, and the next mint then makes a new key instead of
     * finishing it.
     *
     * It also takes the handle an [UnreadableMintKeyException] names, which [pending] leaves out when
     * that mint kept its plan: the way out when the key never reads back, since until then every
     * [mint] tries to finish it first and throws. The plan goes with the key, so the next mint asks
     * its sources again, and a passkey source may make a second passkey: the first is a stray the
     * browser still lists.
     *
     * @throws IllegalArgumentException when a persona here names [handle].
     * @throws IllegalStateException when a [mint], [adopt] or another reclaim is working on [handle].
     */
    public suspend fun reclaimPending(handle: PersonaKeyHandle): Unit = holding(handle) {
        val owner = state.value.ownerOf(handle)
        require(owner == null) { "persona key ${handle.value} is bound to ${owner?.value}; it is not pending" }
        erases.reclaim(handle)
        // After the erase, so a crash between the two leaves a plan whose key is gone, which the next mint drops.
        if (handle in state.value.pending) change { current -> current.withoutPending(listOf(handle)) to Unit }
    }

    override fun toString(): String = "PersonaStore(${state.value.entries.size} personas)"

    /**
     * Erases what [forget] marked for [persona]: its passes, every key bound to it and every unbound
     * key whose last statement is about it, and then the mark, leaving the tombstone of a retired
     * persona. Nothing when [persona] is not marked. No lock is held across a key store call.
     */
    private suspend fun Forgetting.finishForgetting(persona: PersonaId) {
        val marked = state.value
        val entry = marked.entries[persona]?.takeIf { it.forgetting } ?: return
        // The unbound keys first, so a pass issued to one the graph does not hold goes with the rest.
        val unbound = unboundKeysNaming(persona)
        keys.forgetGrants(persona, marked.keysOnlyOf(persona) + unbound.map { it.id })
        val erased = (entry.handles + unbound.map { it.handle }).distinct()
        erased.forEach { erase(it) }
        change(whileMarked = true) { current ->
            val now = current.entries[persona]?.takeIf { it.forgetting } ?: return@change current to Unit
            // A pending mint on an erased key, one whose inception was this persona's, goes with it.
            current.without(now, tombstone = if (now.graph.isRetired) now.graph.tombstone(scheme) else null).withoutPending(erased) to Unit
        }
    }

    /**
     * The keys [keys] lists that no persona here names and whose last statement is about [persona]. A
     * key that cannot be read is left out: what it names is unknown. One a call here is working on is
     * in: a [mint]'s or an [adopt]'s write refuses while this forget is under way and after it ends
     * ([Erases.counted]), so neither binds a key this erases, and a [reclaimPending] erases it anyway.
     */
    private suspend fun unboundKeysNaming(persona: PersonaId): List<PersonaDeviceKey> {
        val bound = state.value.boundHandles()
        return keys.personaKeyHandles().filter { it !in bound }
            .mapNotNull { readKey(it) }
            .filter { headOf(it)?.persona == persona }
    }

    /**
     * Finishes what [forgetPersonas] marked: marks any persona bound since (a catch-up at [open]),
     * finishes each forget, erases every persona key no persona names with the passes naming the
     * persona it last signed for, and then lifts the mark. Nothing when there is no mark.
     */
    private suspend fun Forgetting.finishClearing() {
        if (!state.value.clearing) return
        change(whileMarked = true) { current ->
            current.clearingAll() to Unit
        }
        state.value.entries.keys.toList().forEach { finishForgetting(it) }
        val bound = state.value.boundHandles()
        val erased = keys.personaKeyHandles().filter { it !in bound }
        for (handle in erased) {
            val key = readKey(handle)
            val head = key?.let { headOf(it) }
            if (key != null && head != null) keys.forgetGrants(head.persona, setOf(key.id))
            erase(handle)
        }
        change(whileMarked = true) { current ->
            // Every persona is gone, so is every pending mint: an erased key's, and one a listing missed.
            if (current.clearing && current.entries.isEmpty()) current.cleared().withoutPending(current.pending.keys + erased) to Unit else current to Unit
        }
    }

    /** The key under [handle], or `null` when there is none or it cannot be read. */
    private suspend fun readKey(handle: PersonaKeyHandle): PersonaDeviceKey? = try {
        keys.personaKey(handle, openPass)
    } catch (_: IllegalStateException) {
        currentCoroutineContext().ensureActive()
        null
    }

    /** The statement [key] last signed, or `null` when there is none or it cannot be read. */
    private suspend fun headOf(key: PersonaDeviceKey): PersonaScopedStatement? = try {
        key.lastSigned()?.let { PersonaStatement.decode(it) as? PersonaScopedStatement }
    } catch (_: IllegalStateException) {
        currentCoroutineContext().ensureActive()
        null
    }

    /**
     * Runs [block] with [handle] marked busy, so no other mint, adopt or reclaim touches it meanwhile.
     * [alreadyHeld] when the caller marked it. When [unfinishedOnThrow] and [block] throws, [handle] is
     * recorded as [unfinished] in the same section that clears it from [busy], so no other call sees
     * it as neither.
     *
     * @throws IllegalStateException when another call already holds it.
     */
    private suspend fun <T> holding(
        handle: PersonaKeyHandle,
        alreadyHeld: Boolean = false,
        unfinishedOnThrow: Boolean = false,
        block: suspend () -> T,
    ): T {
        if (!alreadyHeld) {
            busyLock.withLock { check(busy.add(handle)) { "persona key ${handle.value} is being minted, adopted or reclaimed already" } }
        }
        var returned = false
        try {
            return block().also { returned = true }
        } finally {
            busyLock.withLock {
                busy.remove(handle)
                if (unfinishedOnThrow && !returned) unfinished.add(handle)
            }
        }
    }

    /**
     * Computes the next state from the current one with [compute], writes it to the durable store, and
     * only then publishes it, all under [writes]. A write that throws publishes nothing.
     *
     * The write and the publication are shielded together: a cancelled caller cannot release [writes]
     * while its write may still commit, and a write that commits is never left unpublished.
     *
     * Refuses while a [forgetAll] or [forgetPersonas] is under way, unless [whileMarked] (the forget
     * itself).
     */
    private suspend fun <T> change(whileMarked: Boolean = false, compute: suspend (State) -> Pair<State, T>): T = writes.withLock {
        val current = state.value
        check(whileMarked || (!current.wiping && !current.clearing)) { current.standingForget() }
        val (next, result) = compute(current)
        if (next !== current) {
            withContext(NonCancellable) {
                store.write(storeKey, next.encode())
                state.value = next
            }
        }
        result
    }

    /**
     * A forget under way, and the only way one erases a key. Only [Erases.counted] makes one, so an
     * erase written outside a counted forget does not compile: [keys] has no erase, and only [Erases]
     * holds the key store that does.
     */
    private interface Forgetting {
        /** Erases the persona key under [handle], with its head: [DeviceKeyStore.forgetPersonaKey]. */
        suspend fun erase(handle: PersonaKeyHandle)

        /** Erases the whole key store but what [keep] keeps: [DeviceKeyStore.forget]. */
        suspend fun eraseAll(keep: Set<KeptPersona>)
    }

    /**
     * The key store's two erases, [DeviceKeyStore.forgetPersonaKey] and [DeviceKeyStore.forget], and
     * what a [mint] or an [adopt] checks so that it never binds a key a forget erased.
     *
     * A forget erases through [counted]. [reclaim] is the one erase outside it: [reclaimPending] erases
     * a handle that no persona names while it holds that handle busy, so no mint or adopt is working on
     * it, and there is no write of theirs to refuse.
     */
    private class Erases(private val keys: DeviceKeyStore) {
        /** How many forgets are under way. A count, not the store's mark: overlapping forgets share the mark. */
        private val underWay = atomic(0)

        /** Bumped as each forget that erased something ends, before it leaves [underWay]. */
        private val ended = atomic(0L)

        /** What a [mint] or an [adopt] reads before it makes or reads its key. */
        val epoch: Long get() = ended.value

        /**
         * Refuses a [call]'s write, a mint's or an adopt's, while a forget is under way or when one
         * that erased ended since [epoch]: it may have erased that call's key, and binding an erased
         * key would bring back a persona the app forgot. Under the store's write lock. Reads the count
         * first: a forget bumps [ended] before it leaves the count, so a check that finds the count down
         * also finds the bump.
         */
        fun checkNoForgetSince(epoch: Long, call: String) {
            check(underWay.value == 0 && ended.value == epoch) {
                "a forget ran while this $call was under way and may have erased its key; $call again"
            }
        }

        /**
         * Runs [forgetting], counted in [underWay] from before its mark to after its lift, and bumps
         * [ended] as it ends, when it erased anything, whether it returns or throws. So no mint or adopt
         * write commits between this forget's erase and its own lift, whatever another forget's lift
         * does to the shared mark meanwhile. A forget that erased nothing leaves [ended] alone: no
         * write can have lost its key to it.
         *
         * Inline, like `Mutex.withLock`, so the `try`/`finally` sits in the forget's own frame: as a
         * suspend function of its own, resumed after a suspension inside [forgetting], it broke
         * Lincheck's trace ("Shadow stack cannot be empty") at the deep budget.
         */
        inline fun <T> counted(forgetting: Forgetting.() -> T): T {
            underWay.incrementAndGet()
            var erased = false
            val scope = object : Forgetting {
                override suspend fun erase(handle: PersonaKeyHandle) {
                    erased = true
                    keys.forgetPersonaKey(handle)
                }

                override suspend fun eraseAll(keep: Set<KeptPersona>) {
                    erased = true
                    keys.forget(keep)
                }
            }
            try {
                return scope.forgetting()
            } finally {
                if (erased) ended.incrementAndGet()
                underWay.decrementAndGet()
            }
        }

        /** [reclaimPending]'s erase of [handle], which it holds busy. */
        suspend fun reclaim(handle: PersonaKeyHandle) {
            keys.forgetPersonaKey(handle)
        }
    }

    /** The key store, minus the two erases only [Erases] holds. */
    private class KeyReads(private val keys: DeviceKeyStore) {
        suspend fun newPersonaKey(): PersonaDeviceKey = keys.newPersonaKey()

        suspend fun personaKey(handle: PersonaKeyHandle, pass: ReadPass? = null): PersonaDeviceKey? = keys.readIn(pass, handle)

        suspend fun personaKeyHandles(): List<PersonaKeyHandle> = keys.personaKeyHandles()

        suspend fun grants(): List<Grant> = keys.grants()

        suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>) {
            this.keys.forgetGrants(persona, keys)
        }
    }

    /** One generation of this device's key for a persona. */
    internal class Generation(val handle: PersonaKeyHandle, val generation: Int)

    /**
     * One persona as held: its graph, its local device id, its current key and the handles before it,
     * its recovery index, and whether [forget] has marked it.
     */
    internal data class Entry(
        val graph: PersonaGraph,
        val localDeviceId: String,
        val current: Generation,
        val former: List<PersonaKeyHandle>,
        val recovery: List<RecordedRecovery> = emptyList(),
        val forgetting: Boolean = false,
        /** What [delegate] signed for this persona, oldest first. */
        val delegations: List<Delegation> = emptyList(),
        /** The cutoff of each agent this persona revoked ([revokeAgent]): its own delegation revocation list. */
        val agentCutoffs: Map<PersonaId, Long> = emptyMap(),
    ) {
        val persona: PersonaId get() = graph.persona

        val handles: List<PersonaKeyHandle> get() = former + current.handle

        fun withGraph(graph: PersonaGraph): Entry = copy(graph = graph)

        /**
         * This persona with [delegation] kept, and without what no verifier can still honour at [now]:
         * each delegation run out by [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS], and each cutoff that
         * voids only such ones, which would otherwise read as one for an agent never delegated to here
         * and be published for ever. A cutoff still ahead of [now] stays: [delegate] refuses on it.
         */
        fun keeping(delegation: Delegation, now: Long): Entry = copy(
            delegations = delegations.filterNot { passHasRunOut(it.notAfter, now) } + delegation,
            agentCutoffs = agentCutoffs.filter { (agent, cutoff) -> now < cutoff || needsCutoff(agent, cutoff, now) },
        )

        /** Whether [agent]'s [cutoff] may still void something at [now]: a delegation here not run out, or, when none here is before it, another device's. */
        fun needsCutoff(agent: PersonaId, cutoff: Long, now: Long): Boolean {
            val voided = delegations.filter { it.subject.persona == agent && it.issuedAt < cutoff }
            return voided.isEmpty() || voided.any { !passHasRunOut(it.notAfter, now) }
        }

        fun stored(key: PersonaDeviceKey): StoredPersona = StoredPersona(persona, key, current.generation, localDeviceId)

        fun record(): PersonaStoreLayout.Record = PersonaStoreLayout.Record(
            localDeviceId,
            current.handle,
            current.generation,
            former,
            graph.statements.map { it as PersonaScopedStatement },
            graph.held.map { it as PersonaScopedStatement },
            forgetting,
            recovery,
            delegations,
            agentCutoffs,
        )
    }

    /**
     * Everything this store holds, immutable: the personas by id, in id order, their keys of every
     * generation that read back, by handle, the tombstones of retired personas forgotten, and whether a
     * [forgetAll] is under way. A key that did not read back at [open] is absent from [keys], and when
     * it is a current key its persona is absent from [personas]. A persona [forget] has marked stays in
     * [entries] until its erase is done, and is not [held].
     */
    internal class State(
        val entries: Map<PersonaId, Entry>,
        val keys: Map<PersonaKeyHandle, PersonaDeviceKey>,
        val tombstones: Map<PersonaId, PersonaGraph>,
        val wiping: Boolean = false,
        val clearing: Boolean = false,
        /** The plan of each mint with recovery methods whose key is not bound yet, by the key's handle. */
        val pending: Map<PersonaKeyHandle, MintPlan> = emptyMap(),
    ) {
        val isEmpty: Boolean get() = entries.isEmpty() && tombstones.isEmpty() && pending.isEmpty() && !wiping && !clearing

        /** [persona]'s entry, unless it is not here or is being forgotten. */
        fun held(persona: PersonaId): Entry? = entries[persona]?.takeUnless { it.forgetting }

        /** Why [personas] leaves [entry] out, or `null` when it lists it: the one rule both lists read. */
        fun withheld(entry: Entry): WithheldReason? = when {
            entry.forgetting -> WithheldReason.ForgetUnfinished
            entry.current.handle !in keys -> WithheldReason.CurrentKeyNotRead
            else -> null
        }

        fun with(entry: Entry, key: PersonaDeviceKey? = null): State {
            val all = (entries + (entry.persona to entry)).toList().sortedBy { it.first.value }.toMap()
            val heldKeys = if (key == null) keys else keys + (key.handle to key)
            return State(all, heldKeys, tombstones, wiping, clearing, pending)
        }

        /** This state without [entry] or its keys, and with [tombstone] kept when there is one. */
        fun without(entry: Entry, tombstone: PersonaGraph?): State {
            val kept = if (tombstone == null) tombstones else (tombstones + (entry.persona to tombstone)).toList().sortedBy { it.first.value }.toMap()
            return State(entries - entry.persona, keys - entry.handles.toSet(), kept, wiping, clearing, pending)
        }

        /** This state with [plan] kept as the pending mint on [handle]; itself when it is kept already. */
        fun withPending(handle: PersonaKeyHandle, plan: MintPlan): State =
            if (pending[handle] == plan) this else State(entries, keys, tombstones, wiping, clearing, pending + (handle to plan))

        /** This state without a pending mint on any of [handles]; itself when there is none. */
        fun withoutPending(handles: Collection<PersonaKeyHandle>): State =
            if (handles.none { it in pending }) this else State(entries, keys, tombstones, wiping, clearing, pending - handles.toSet())

        /** This state with every persona marked as being forgotten, under a [forgetPersonas] mark. */
        fun clearingAll(): State =
            if (clearing && entries.values.all { it.forgetting }) {
                this
            } else {
                State(entries.mapValues { it.value.copy(forgetting = true) }, keys, tombstones, wiping, clearing = true, pending)
            }

        /** This state with the [forgetPersonas] mark lifted. */
        fun cleared(): State = State(entries, keys, tombstones, wiping, clearing = false, pending)

        /**
         * The [forgetAll] mark keeping [keep]: the personas this state holds that [keep] names, with
         * their keys, and nothing else.
         *
         * Under a mark already, itself: a wipe under way is finished keeping what it began keeping,
         * never fewer (an erase cut short has not erased them yet) and never more (it may have erased
         * those). So [keep] must name every persona the mark keeps. A persona it names that the mark
         * does not hold is ignored, as one this store does not hold is outside a wipe: the mark does not
         * record what it erases, so a persona it erases cannot be told from one never held here.
         *
         * @throws IllegalStateException under a mark keeping a persona [keep] does not name.
         */
        fun wipingKeeping(keep: Set<PersonaId>): State {
            if (wiping) {
                check(keep.containsAll(entries.keys)) { "a forgetAll keeping other personas is under way: ${standingForget()}" }
                return this
            }
            val kept = entries.filter { (persona, entry) -> persona in keep && !entry.forgetting }
            val handles = kept.values.flatMap { it.handles }.toSet()
            return State(kept, keys.filterKeys { it in handles }, emptyMap(), wiping = true)
        }

        /**
         * Under a [forgetAll] or [forgetPersonas] mark, what is being forgotten and the two ways to
         * finish it, for the message of a call the mark refuses.
         */
        fun standingForget(): String = when {
            wiping && entries.isEmpty() ->
                "every persona on this device and the device key are being forgotten; " +
                    "finish that with forgetAll(), or by opening this store again"
            wiping -> {
                val kept = entries.keys.joinToString(", ", "{", "}") { it.value }
                "every persona on this device but $kept, and the device key, are being forgotten; " +
                    "finish that with forgetAll(keep = $kept), or by opening this store again, which keeps exactly those"
            }
            else ->
                "every persona on this device is being forgotten; finish that with forgetPersonas(), or by opening this store again"
        }

        /** This state with the [forgetAll] mark lifted: the kept personas, held. */
        fun wiped(): State = State(entries, keys, tombstones, wiping = false, clearing, pending)

        /** What the key store keeps for each persona here, as a [forgetAll] mark holds them. */
        fun kept(): Set<KeptPersona> =
            entries.values.map { KeptPersona(it.persona, it.handles.toSet(), keysOf(it.persona)) }.toSet()

        fun ownerOf(handle: PersonaKeyHandle): PersonaId? = entries.values.firstOrNull { handle in it.handles }?.persona

        fun boundHandles(): Set<PersonaKeyHandle> = entries.values.flatMap { it.handles }.toSet()

        /**
         * Every device key [persona] has had: the first key and each key endorsed, as its graph holds
         * them (held statements included), with this device's keys for it that read back. Empty for a
         * persona not here.
         *
         * **Not all of them are [persona]'s alone.** Whoever holds the persona can endorse any key they
         * know, one this device uses for another persona included. So these are the keys whose passes a
         * [forgetAll] *keeps* ([kept]); the keys whose passes ending the persona erases are [keysOnlyOf], and
         * those whose hosts it tells are [keysToTellOf].
         */
        private fun keysOf(persona: PersonaId): Set<DidKey> = entries[persona]?.let { it.keysNamed() + it.keysRead() }.orEmpty()

        /**
         * The keys whose passes are [persona]'s to erase: [keysOf], but none this device *may* use for
         * another persona here that still has passes to keep (#4556). When unsure it leaves the key out,
         * since an erased pass never comes back.
         *
         * Another persona's key that did not read back cannot be told from the other keys its graph
         * names, so all of those are left out then, but for this device's own keys for [persona].
         *
         * A persona that is retired or being forgotten has no pass to keep, so it holds none back. Two
         * personas that end may each name the key of one pass, and each would otherwise leave it to the
         * other (#4581). Read this after the write that ends [persona]: of two ending at once, the one
         * whose write is second then sees the first's, and erases the pass.
         */
        fun keysOnlyOf(persona: PersonaId): Set<DidKey> {
            val entry = entries[persona] ?: return emptySet()
            val keeping = othersThan(persona).filterNot { it.graph.isRetired || it.forgetting }
            return keysOf(persona) - (keeping.flatMap { it.keysPossiblyBound() } - entry.keysRead().toSet()).toSet()
        }

        /**
         * The keys whose passes name [persona]'s hosts, the ones to tell of a revocation or a retirement:
         * [keysOf], but none that reads back as another persona's key. When unsure it leaves the key in,
         * the other way to [keysOnlyOf]: a host never told goes on admitting a revoked key until its
         * pass runs out, and one told needlessly only hears of a persona it never let in (#4581).
         */
        fun keysToTellOf(persona: PersonaId): Set<DidKey> = keysOf(persona) - othersThan(persona).flatMap { it.keysRead() }.toSet()

        private fun othersThan(persona: PersonaId): List<Entry> = entries.values.filter { it.persona != persona }

        /** The keys this entry's graph names: the first key and each key endorsed, held statements included. */
        private fun Entry.keysNamed(): Set<DidKey> = (graph.statements + graph.held).mapNotNull {
            when (it) {
                is Inception -> it.firstKey
                is Endorsement -> it.key
                else -> null
            }
        }.toSet()

        /** This device's keys for this entry that read back, of every generation. */
        private fun Entry.keysRead(): List<DidKey> = handles.mapNotNull { keys[it]?.id }

        /** The keys this device may use for this entry: [keysRead], and every key its graph names when one did not read back. */
        private fun Entry.keysPossiblyBound(): Set<DidKey> {
            val read = keysRead()
            return if (read.size == handles.size) read.toSet() else read.toSet() + keysNamed()
        }

        fun encode(): ByteArray = if (wiping) {
            PersonaStoreLayout.wiping(entries.values.map { it.record() })
        } else {
            PersonaStoreLayout.encode(
                entries.values.map { it.record() },
                tombstones.values.map { graph -> PersonaStoreLayout.Tombstone(graph.statements.map { it as PersonaScopedStatement }) },
                clearing,
                pending.map { (handle, plan) -> PersonaStoreLayout.PendingMint(handle, plan) },
            )
        }

        companion object {
            val EMPTY: State = State(emptyMap(), emptyMap(), emptyMap())
        }
    }

    public companion object {
        /** The key [open] keeps the store under unless told otherwise. */
        public val DEFAULT_STORE_KEY: StoreKey = StoreKey("kuilt.identity.personas")

        /**
         * The most delegations to one agent a person holds at once, those not yet run out, before a
         * renewal is put to the approver again. Only what has run out is ever dropped, so this is what
         * keeps an agent that asks without end from growing the store without the person.
         */
        internal const val MAX_LIVE_RENEWALS: Int = 256

        /**
         * The personas kept in [store] under [key], with their keys in [keys], their statements
         * checked in the scheme [keys] answers: [KeyScheme.P256], for every store an app builds.
         *
         * This is the open an app calls. It names no `@IdentityInternalApi` type, and a store whose
         * keys are in one scheme can never be opened checking another.
         *
         * Opening also catches up with what the keys signed: each bound key's last statement is merged
         * into its persona's graph, and a key no persona names is bound when its last statement is an
         * inception it signed (a new persona) or a statement it signed about a persona held here
         * (another of that persona's keys). Every other such key is [pending], and so is one whose last
         * statement is about a persona this device keeps a [tombstone] of.
         *
         * A [mint] a crash cut short is caught up with by its kept plan. A key that signed its
         * inception is bound with the recovery methods the plan kept, never with none, and the plan is
         * dropped; a plan that did not make that inception, which no build writes, binds it with none
         * and logs a warning. A key that never signed keeps its plan and is left to the next [mint],
         * which finishes it with that plan and asks no source; [pending] leaves it out. A key that does not read
         * back is left as it is: one damaged record hides only its own persona. Every pass naming a
         * retired persona or one of its keys is erased from [keys] ([DeviceKeyStore.forgetGrants]), finishing a [merge] a
         * crash cut short, but not one naming a key this device uses for another persona, as [merge] says.
         *
         * Opening also finishes what a crash cut short of [forget], [forgetPersonas] and [forgetAll].
         * One the key store refuses keeps its mark, and its personas stay hidden, while the store opens
         * with every other persona; the next open, or calling the forget again, retries it. A key store
         * that has failed as a whole fails the open instead, with the mark kept. Bytes the
         * first build of this store wrote are read, and written back in the current layout.
         *
         * @throws IllegalStateException naming [key] when the bytes there are not a persona store, or
         *   their statements do not check out in [keys]' scheme. They are left as they are: opening a
         *   damaged store as empty would lose every persona on the device.
         * @throws PersonaKeyStoreUnavailableException when [keys] has failed as a whole: a lock file or a
         *   key directory it cannot open, say, or an Android Keystore that cannot use any key. Unlike one unreadable record it hides no persona, and an app
         *   must not count it as a hidden one or mint anew because of it. Nothing kept here is lost, and
         *   the next open tries again.
         * @throws Exception whatever [DurableStore.read], [DeviceKeyStore.personaKeyHandles] or
         *   [DeviceKeyStore.forgetGrants] throws, unchanged.
         * @sample us.tractat.kuilt.identity.samplePersonaStore
         */
        public suspend fun open(
            store: DurableStore,
            keys: DeviceKeyStore,
            key: StoreKey = DEFAULT_STORE_KEY,
        ): PersonaStore = open(store, keys, keys.keyScheme, key)

        /**
         * [open], with the statements checked in [scheme] rather than in the scheme [keys] answers.
         * It is kept for callers that already pass a scheme, and for a test rig that checks in a
         * scheme its key store does not answer. Anything else calls the open that takes no scheme.
         *
         * @throws IllegalStateException as that [open] does, with [scheme] in place of [keys]' scheme.
         * @throws Exception as that [open] does.
         */
        @IdentityInternalApi
        public suspend fun open(
            store: DurableStore,
            keys: DeviceKeyStore,
            scheme: KeyScheme,
            key: StoreKey = DEFAULT_STORE_KEY,
        ): PersonaStore = open(store, keys, scheme, key, ReadPass())

        /** [open], reading every key as part of [pass]. */
        private suspend fun open(store: DurableStore, keys: DeviceKeyStore, scheme: KeyScheme, key: StoreKey, pass: ReadPass): PersonaStore {
            val bytes = store.read(key)
            val decoded = bytes?.let {
                checkNotNull(PersonaStoreLayout.decode(it)) {
                    "the ${it.size} bytes under store key \"${key.name}\" are not a persona store; " +
                        "refusing to open it as empty, which would lose every persona on this device"
                }
            }
            if (decoded?.wiping == true) {
                // A forgetAll a crash cut short: finish it, keeping what its mark keeps, as forgetAll
                // does; then open what it kept as any store opens, catching up with its keys.
                val wiped = PersonaStore(store, key, keys, scheme, marked(decoded, key, keys, scheme, pass))
                val finished = wiped.during(pass) { finishOrKeepMark("every persona and the device key") { wiped.forgetAll(wiped.state.value.entries.keys) } }
                return if (finished) open(store, keys, scheme, key, pass) else wiped
            }
            val entries = LinkedHashMap<PersonaId, Entry>()
            for (record in decoded?.records.orEmpty()) {
                val graph = rebuild(record.judged, record.held, scheme) ?: throw unchecked(key, record.persona, scheme)
                entries[graph.persona] = Entry(
                    graph,
                    record.localDeviceId,
                    Generation(record.current, record.generation),
                    record.former,
                    record.recovery,
                    record.forgetting,
                    record.delegations,
                    record.agentCutoffs,
                )
            }
            val tombstones = LinkedHashMap<PersonaId, PersonaGraph>()
            for (tombstone in decoded?.tombstones.orEmpty()) {
                val graph = rebuild(tombstone.statements, emptyList(), scheme)?.takeIf { it.isRetired }
                    ?: throw unchecked(key, tombstone.persona, scheme)
                tombstones[graph.persona] = graph
            }
            val pending = decoded?.pending.orEmpty().associate { it.handle to it.plan }
            val opened = Opening(entries, tombstones, pending, keys, scheme, pass)
            opened.catchUp()
            val state = opened.state(clearing = decoded?.clearing == true)
            if (bytes == null && state.isEmpty) return PersonaStore(store, key, keys, scheme, state)
            val encoded = state.encode()
            if (bytes == null || !encoded.contentEquals(bytes)) store.write(key, encoded)
            // A merge that retired a persona erases its passes after its write; finish one a crash cut short.
            state.entries.values.filter { it.graph.isRetired }.forEach { keys.forgetGrants(it.persona, state.keysOnlyOf(it.persona)) }
            val opening = PersonaStore(store, key, keys, scheme, state)
            // A mint with recovery methods a crash cut short before its key signed: the next mint
            // finishes it with the methods it kept, so no source is asked again.
            opening.busyLock.withLock { opening.unfinished += state.pending.keys }
            // A forget or forgetPersonas a crash cut short: finish it, each on its own.
            opening.during(pass) {
                with(opening) {
                    if (state.clearing) {
                        finishOrKeepMark("every persona") { counted { finishClearing() } }
                    } else {
                        state.entries.values.filter { it.forgetting }.forEach { entry ->
                            finishOrKeepMark(entry.persona.value) { counted { finishForgetting(entry.persona) } }
                        }
                    }
                }
            }
            return opening
        }

        /** Runs [block], [open]'s last work on this store, with its reads part of [pass]. */
        private inline fun <T> PersonaStore.during(pass: ReadPass, block: () -> T): T {
            openPass = pass
            try {
                return block()
            } finally {
                openPass = null
            }
        }

        /**
         * Runs [finish], a forget [open] finishes, and says whether it did. When the key store refuses
         * it (a locked iPhone's Keychain, a Keystore that keeps failing), the mark stays and its persona
         * stays hidden; the next [open], or calling the forget again, retries it. The store still opens,
         * so one forget that cannot finish does not make every other persona unreachable.
         *
         * @throws PersonaKeyStoreUnavailableException when the key store has failed as a whole, with the
         *   mark kept: that is [open]'s failure, not this forget's.
         */
        private suspend fun finishOrKeepMark(what: String, finish: suspend () -> Unit): Boolean = try {
            finish()
            true
        } catch (failure: PersonaKeyStoreUnavailableException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "could not finish forgetting $what; the mark is kept, and the next open or forget retries it" }
            false
        }

        /**
         * The [forgetAll] mark [decoded] holds: the personas it keeps, each graph rebuilt and checked as
         * [open] checks one, with its keys that read back. No catch-up with the key store: what
         * the wipe erases is not bound here, and the store opened after it catches up.
         */
        private suspend fun marked(decoded: PersonaStoreLayout.Decoded, key: StoreKey, keys: DeviceKeyStore, scheme: KeyScheme, pass: ReadPass): State {
            val entries = decoded.records.associate { record ->
                val graph = rebuild(record.judged, record.held, scheme) ?: throw unchecked(key, record.persona, scheme)
                graph.persona to Entry(
                    graph,
                    record.localDeviceId,
                    Generation(record.current, record.generation),
                    record.former,
                    record.recovery,
                    delegations = record.delegations,
                    agentCutoffs = record.agentCutoffs,
                )
            }
            val read = entries.values.flatMap { it.handles }.mapNotNull { handle -> readable(keys, handle, pass)?.let { handle to it } }.toMap()
            return State(entries, read, emptyMap(), wiping = true)
        }

        /** The key under [handle], or `null` when there is none or it does not read back. */
        private suspend fun readable(keys: DeviceKeyStore, handle: PersonaKeyHandle, pass: ReadPass): PersonaDeviceKey? = try {
            keys.readIn(pass, handle)
        } catch (_: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            null
        }

        private fun unchecked(key: StoreKey, persona: PersonaId, scheme: KeyScheme) = IllegalStateException(
            "the persona store under store key \"${key.name}\" holds statements of ${persona.value} " +
                "that do not check out in $scheme; refusing to open it",
        )

        /** The graph of [judged] and [held], or `null` when its statements do not all check out in [scheme]. */
        private suspend fun rebuild(judged: List<PersonaScopedStatement>, held: List<PersonaScopedStatement>, scheme: KeyScheme): PersonaGraph? {
            val inception = judged.filterIsInstance<Inception>().single()
            val graph = PersonaGraph.of(inception, scheme) ?: return null
            val merge = graph.merge(judged.filter { it !== inception } + held, scheme)
            return merge.graph.takeIf { merge.refused.isEmpty() && it.statements.size == judged.size && it.held.size == held.size }
        }

        private fun Clock.millis(): Long = now().toEpochMilliseconds()

        /** One millisecond later, or [Long.MAX_VALUE] at it. */
        private fun Long.plusOneSaturated(): Long = if (this == Long.MAX_VALUE) this else this + 1

        private fun newLocalDeviceId(): String = CryptographyRandom.Default.nextBytes(LOCAL_DEVICE_ID_BYTES).toHexString()

        /**
         * The recovery methods [plan], the pending mint on [handle], kept for [inception], the inception
         * its key signed: what [mint] would have written with it. None, logged, when the plan did not
         * make this inception, which no build writes: the sources are not asked instead, since a passkey
         * source asked again would make a second passkey.
         */
        private fun methodsPlannedFor(handle: PersonaKeyHandle, plan: MintPlan, inception: Inception): List<RecordedRecovery> {
            if (plan.matches(inception)) return plan.methods.asIndex()
            logger.warn { "the pending mint on persona key ${handle.value} is not the inception it signed; persona ${inception.persona.value} is held with no recovery methods" }
            return emptyList()
        }

        private const val LOCAL_DEVICE_ID_BYTES = 16

        /** The calls [Erases.checkNoForgetSince] refuses, as its message names them. */
        private const val MINT = "mint"
        private const val ADOPT = "adopt"
    }


    /** [open]'s catch-up with the key store, over the entries it read. */
    private class Opening(
        private val entries: LinkedHashMap<PersonaId, Entry>,
        private val tombstones: Map<PersonaId, PersonaGraph>,
        private val pending: Map<PersonaKeyHandle, MintPlan>,
        private val keys: DeviceKeyStore,
        private val scheme: KeyScheme,
        private val pass: ReadPass,
    ) {
        /** Every bound key that read back, former generations included. */
        private val readable = HashMap<PersonaKeyHandle, PersonaDeviceKey>()

        /** Handles whose record threw on read: damaged, or a store that could not read it just now. */
        private val unreadable = HashSet<PersonaKeyHandle>()

        suspend fun catchUp() {
            for (entry in entries.values.toList()) {
                for (handle in entry.handles) {
                    val key = readKey(handle) ?: continue
                    readable[handle] = key
                    val head = readHead(key) ?: continue
                    if (head.persona == entry.persona && head.proposer == key.id) mergeInto(entry.persona, head)
                }
            }
            val bound = entries.values.flatMap { it.handles }.toSet()
            val unbound = keys.personaKeyHandles().filter { it !in bound }
                .mapNotNull { handle -> readKey(handle)?.let { key -> readHead(key)?.let { key to it } } }
                .filter { (key, head) -> head.proposer == key.id && head.persona !in tombstones }
            // Inceptions first, so a key that signed for a persona another unbound key incepted binds too.
            for ((key, head) in unbound.sortedBy { (_, head) -> if (head is Inception) 0 else 1 }) {
                val entry = entries[head.persona]
                when {
                    entry != null -> claim(entry, key, head)
                    head is Inception -> PersonaGraph.of(head, scheme)?.let { graph ->
                        entries[graph.persona] = Entry(graph, newLocalDeviceId(), Generation(key.handle, 1), former = emptyList(), recovery = plannedFor(key.handle, head))
                        readable[key.handle] = key
                    }
                }
            }
        }

        /**
         * The recovery methods the pending mint on [handle] kept for [inception], the inception its key
         * signed: what [mint] would have written with it. None when there is no pending mint, or one
         * that did not make this inception, which no build writes and which is logged.
         */
        private fun plannedFor(handle: PersonaKeyHandle, inception: Inception): List<RecordedRecovery> =
            pending[handle]?.let { methodsPlannedFor(handle, it, inception) }.orEmpty()

        /** The state opened: a pending mint whose key is bound now is done, and is dropped. */
        fun state(clearing: Boolean): State {
            val bound = entries.values.flatMap { it.handles }.toSet()
            return State(
                entries.toList().sortedBy { it.first.value }.toMap(),
                readable.toMap(),
                tombstones.toList().sortedBy { it.first.value }.toMap(),
                clearing = clearing,
                pending = pending.filterKeys { it !in bound },
            )
        }

        /**
         * Binds [key], whose last statement [head] is about [entry]'s persona, to it: as the current
         * key at the next generation when it speaks for the persona and the current key does not, and
         * as a former key otherwise. Either way it is no longer pending, and its head is merged.
         *
         * A current key whose record threw on read is never replaced here: a store that could not
         * read it just now (an Android Keystore fault that will pass) would otherwise demote a good key
         * for good. Such a found key is kept as a former one, and [PersonaStore.adopt] makes it current
         * if the app asks.
         */
        private suspend fun claim(entry: Entry, key: PersonaDeviceKey, head: PersonaScopedStatement) {
            mergeInto(entry.persona, head)
            val merged = entries.getValue(entry.persona)
            val currentKey = readable[merged.current.handle]
            val currentSpeaks = currentKey != null && merged.graph.isValid(currentKey.id)
            val promote = merged.graph.isValid(key.id) && merged.current.handle !in unreadable && !currentSpeaks
            readable[key.handle] = key
            entries[entry.persona] = if (promote) {
                merged.copy(current = Generation(key.handle, merged.current.generation + 1), former = merged.former + merged.current.handle)
            } else {
                merged.copy(former = merged.former + key.handle)
            }
        }

        private suspend fun mergeInto(persona: PersonaId, statement: PersonaStatement) {
            val entry = entries.getValue(persona)
            entries[persona] = entry.withGraph(entry.graph.merge(listOf(statement), scheme).graph)
        }

        /** The key under [handle], or `null` when it is missing or does not read back: isolated per handle. */
        private suspend fun readKey(handle: PersonaKeyHandle): PersonaDeviceKey? = try {
            keys.readIn(pass, handle)
        } catch (_: IllegalStateException) {
            // A damaged record hides its own persona and nothing else; it stays as it is.
            currentCoroutineContext().ensureActive()
            unreadable += handle
            null
        }

        /** [key]'s last statement, or `null` when it has none, it does not decode, or it cannot be read. */
        private suspend fun readHead(key: PersonaDeviceKey): PersonaScopedStatement? = try {
            key.lastSigned()?.let { PersonaStatement.decode(it) as? PersonaScopedStatement }
        } catch (_: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }
}
