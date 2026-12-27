@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.deal

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.core.BoundedCbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.ScopedCloseable
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.describeForLog
import us.tractat.kuilt.core.pumpIn
import us.tractat.kuilt.crdt.GSet

private val logger = KotlinLogging.logger("us.tractat.kuilt.deal.DealSession")

/**
 * Drives a cryptographically fair card deal over a [Seam], as an op-based CRDT.
 *
 * Each card is a [CardState]; players sequentially encrypt the deck (SRA layers
 * compose because the cipher is commutative), then non-quorum players strip their
 * layer so only the visibility quorum can read each card. A partial multi-member
 * quorum (`1 < |quorum| < N`) additionally runs per-member reveal tracks
 * ([QuorumTrack]) so each member — and no one else — ends up able to decrypt
 * (see [strip]). State converges via the
 * [CardOp] stream broadcast over the seam: each op carries the base sets it was
 * computed against and is folded in via [CardState.merge], so convergence holds
 * under per-sender FIFO delivery even when ops from different senders interleave
 * differently at different peers (cross-sender transport reorder).
 *
 * **Single-local-writer assumption.** The [shuffle] and [strip] helpers read the
 * base ciphertext from [state] outside the `_state.update` block, run crypto, then
 * commit. If the incoming-op collector races to apply a remote op to the *same
 * card* in that window, the local op was computed against a stale base and its
 * merged ciphertext can lose the remote layer while the metadata claims it. This
 * is safe under the current model where writes to a card are serialized by the
 * protocol (one shuffler/stripper at a time); concurrent local shuffle/strip while
 * remote ops mutate the same card is a production hazard that needs an "await my
 * turn" gate (deferred).
 */
public class DealSession(
    private val seam: Seam,
    private val scheme: CommutativeScheme,
    private val myKey: SchemeKeyPair,
    private val allPlayers: Set<PlayerId>,
    private val myId: PlayerId,
    scope: CoroutineScope,
) : ScopedCloseable(scope) {
    private val _state = MutableStateFlow(DeckState(emptyList()))
    public val state: StateFlow<DeckState> = _state.asStateFlow()

    /**
     * The players whose dropped frame has already had its one WARN. Only [incomingJob]'s sequential
     * collector touches it, and it holds players only, so [allPlayers] bounds it.
     */
    private val warnedAbout = mutableSetOf<PeerId>()

    private val incomingJob: Job = seam.incoming.pumpIn(
        scope = this.scope,
        onFailure = { half, failure ->
            logger.warn(failure) { "[deal:${myId.value}] the pump taking in deal frames failed ($half)" }
            PumpVerdict.CONTINUE
        },
        name = "deal-incoming[${myId.value}]",
    ) { swatch -> receive(swatch) }

    private fun receive(swatch: Swatch) {
        val frame = try {
            swatch.decode(BoundedCbor(Cbor), IndexedCardOp.serializer())
        } catch (e: CancellationException) {
            throw e
        } catch (refusal: Exception) {
            // Described, not attached: the type and message are the whole diagnosis, and the
            // trace under them is the same CBOR framework frames every time (as in FairRandom).
            logDropped(swatch.sender) { "it does not decode: ${refusal.describeForLog()}" }
            return
        }
        // `update` may run its lambda more than once, so the lambda only records whether this
        // attempt refused the index; every attempt overwrites the last, and the log comes after.
        var deckSizeAtRefusal: Int? = null
        _state.update { deck ->
            val inRange = frame.cardIndex in 0..deck.cards.size
            deckSizeAtRefusal = if (inRange) null else deck.cards.size
            if (inRange) deck.applyRemote(frame.cardIndex, frame.op) else deck
        }
        deckSizeAtRefusal?.let { size ->
            logDropped(swatch.sender) { "it is for card index ${frame.cardIndex}, and this deck has $size card(s)" }
        }
    }

    /**
     * Say who sent a dropped frame: WARN for a player's first, DEBUG for the rest, so a flood cannot
     * fill the log. A sender outside [allPlayers] gets DEBUG only, or peers that come and go under new
     * ids could buy a WARN each.
     */
    private fun logDropped(sender: PeerId?, why: () -> String) {
        val line = { "[deal:${myId.value}] dropped a frame from peer '${sender?.value}': ${why()}" }
        if (sender != null && sender in allPlayers && warnedAbout.add(sender)) logger.warn(line) else logger.debug(line)
    }

    /** Exposed internally so tests can verify [close] cancels the background job. */
    internal val incomingJobForTest: Job get() = incomingJob

    /**
     * Apply a remote op to an existing card or the next deck slot. Shuffle sends
     * cards in index order, and per-sender FIFO delivery lets a peer initialise
     * the deck one card at a time before its local shuffle. [receive] drops negative
     * indices and gaps first: a peer's index must not size a placeholder list.
     */
    private fun DeckState.applyRemote(cardIndex: Int, op: CardOp): DeckState {
        val cards = cards.toMutableList()
        if (cardIndex == cards.size) {
            cards.add(emptyCard())
        }
        val next = cards[cardIndex].applyOp(op) ?: return this
        cards[cardIndex] = next
        return copy(cards = cards)
    }

    private fun emptyCard(): CardState = CardState(
        ciphertext = ByteArray(0),
        encryptedBy = GSet.empty(),
        strippedBy = GSet.empty(),
        visibilityQuorum = emptySet(),
        allPlayers = allPlayers,
    )

    /**
     * Encrypt every card with my key. Seeds the deck from [deck] on first call
     * (encoding each plaintext once via [encodePlaintext]). If remote ops have
     * already grown the deck with placeholder cards (the synchronous test harness
     * delivers the first shuffler's ops before the second shuffler calls this),
     * the deck is used as-is so the second shuffler's key composes on top.
     */
    public suspend fun shuffle(deck: List<ByteArray>) {
        if (_state.value.cards.isEmpty()) {
            _state.value = DeckState(
                deck.map { plaintext ->
                    CardState(
                        ciphertext = encodePlaintext(plaintext),
                        encryptedBy = GSet.empty(),
                        strippedBy = GSet.empty(),
                        visibilityQuorum = emptySet(),
                        allPlayers = allPlayers,
                    )
                },
            )
        }

        for (index in _state.value.cards.indices) {
            encryptCard(index)
        }
    }

    private suspend fun encryptCard(index: Int) {
        val card = _state.value.cards[index]
        if (myId in card.encryptedBy.elements) return
        val (newCiphertext, proof) = scheme.encrypt(card.ciphertext, myKey.encryptKey)
        val op = CardOp.Encrypt(
            player = myId,
            newCiphertext = newCiphertext,
            proof = proof,
            baseEncryptedBy = card.encryptedBy.elements,
            baseStrippedBy = card.strippedBy.elements,
        )
        _state.update { deck -> deck.applyLocalOp(index, op) }
        seam.broadcast(Cbor.encodeToByteArray(IndexedCardOp(index, op)))
    }

    /**
     * Set visibility quorums for each card (local state — no broadcast).
     *
     * Supported quorums: a single reader (`|quorum| == 1`), a public/community
     * card (`quorum == allPlayers`, or an empty quorum), and a partial
     * multi-member quorum (`1 < |quorum| < |allPlayers|`) — the last is revealed
     * to exactly its members via per-member reveal tracks (see [QuorumTrack] and
     * [strip]).
     *
     * Call on every peer **before** any peer strips: quorum membership gates
     * which strip ops are accepted ([canApply]), and a [CardOp.QuorumStrip]
     * arriving before the local quorum assignment is dropped, not retried.
     *
     * @throws IllegalArgumentException if a quorum contains an unknown player.
     */
    public fun assignQuorums(assignments: Map<Int, Set<PlayerId>>) {
        assignments.forEach { (index, quorum) ->
            require(allPlayers.containsAll(quorum)) {
                "Quorum for card $index contains players not in this deal: ${quorum - allPlayers}"
            }
        }
        _state.update { deck ->
            val cards = deck.cards.toMutableList()
            assignments.forEach { (index, quorum) ->
                if (index < cards.size) cards[index] = cards[index].copy(visibilityQuorum = quorum)
            }
            deck.copy(cards = cards)
        }
    }

    /**
     * Strip my encryption layer from all cards that don't need it for secrecy:
     * cards where I am not in the visibility quorum, plus community cards
     * (quorum == allPlayers), which every player must strip.
     *
     * On a partial multi-member quorum card whose non-members have all stripped,
     * additionally advances the per-member reveal tracks I owe a strip to (see
     * [QuorumTrack]): the other members of each track strip in canonical order
     * (ascending [PlayerId.value]), so with `|quorum| > 2` a single pass cannot
     * finish every track — call [strip] again as remote ops arrive (each member
     * needs at most `|quorum| - 1` passes) until the card is
     * [CardPhase.REVEALED]. Idempotent: already-performed strips are skipped.
     */
    public suspend fun strip() {
        for (index in _state.value.cards.indices) {
            stripCard(index)
            quorumStripCard(index)
        }
    }

    private suspend fun stripCard(index: Int) {
        val card = _state.value.cards[index]
        val keepsQuorumSecrecy = myId in card.visibilityQuorum && card.visibilityQuorum != allPlayers
        if (keepsQuorumSecrecy) return
        if (myId !in card.encryptedBy.elements) return
        if (myId in card.strippedBy.elements) return
        val (newCiphertext, proof) = scheme.strip(card.ciphertext, myKey.stripKey)
        val op = CardOp.Strip(
            player = myId,
            newCiphertext = newCiphertext,
            proof = proof,
            baseEncryptedBy = card.encryptedBy.elements,
            baseStrippedBy = card.strippedBy.elements,
        )
        _state.update { deck -> deck.applyLocalOp(index, op) }
        seam.broadcast(Cbor.encodeToByteArray(IndexedCardOp(index, op)))
    }

    /**
     * Advance the reveal tracks of a partial multi-member quorum card I am a
     * member of: for each *other* member's track where it is my canonical turn,
     * strip my layer from the track ciphertext and broadcast the result. No-op
     * until every non-member has stripped the main chain (the tracks seed from
     * the quorum-revealed ciphertext).
     */
    private suspend fun quorumStripCard(index: Int) {
        val card = _state.value.cards[index]
        if (!card.isPartialQuorum() || myId !in card.visibilityQuorum) return
        if (card.strippedBy.elements != allPlayers - card.visibilityQuorum) return
        for (member in (card.visibilityQuorum - myId).sortedBy { it.value }) {
            quorumStripTrack(index, member)
        }
    }

    private suspend fun quorumStripTrack(index: Int, member: PlayerId) {
        val card = _state.value.cards[index]
        val done = card.quorumTracks[member]?.strippedBy?.elements ?: emptySet()
        if (myId in done) return
        // Members strip each track sequentially in ascending PlayerId order —
        // concurrent strips of one track from the same base would fork it (each
        // removes a different layer; the merge tie-break would drop one). Wait
        // until exactly my predecessors have stripped.
        val strippers = (card.visibilityQuorum - member).sortedBy { it.value }
        val predecessors = strippers.take(strippers.indexOf(myId)).toSet()
        if (done != predecessors) return
        val base = card.quorumTracks[member]?.ciphertext ?: card.ciphertext
        val (newCiphertext, proof) = scheme.strip(base, myKey.stripKey)
        val op = CardOp.QuorumStrip(
            player = myId,
            forMember = member,
            newCiphertext = newCiphertext,
            proof = proof,
            baseTrackStrippedBy = done,
        )
        _state.update { deck -> deck.applyLocalOp(index, op) }
        seam.broadcast(Cbor.encodeToByteArray(IndexedCardOp(index, op)))
    }

    /**
     * Decode the plaintext of the card at [cardIndex]. Call once the card is
     * [CardPhase.REVEALED]. If my own layer is the one remaining (single-reader
     * quorum), it is stripped locally first; a community card (everyone stripped)
     * decodes directly; a partial multi-member quorum member reads their own
     * reveal track ([QuorumTrack]) and strips their layer locally. Local — does
     * not broadcast.
     *
     * @throws IllegalArgumentException if the card is not yet [CardPhase.REVEALED],
     *   or is revealed to a quorum I am not part of.
     */
    public fun decrypt(cardIndex: Int): ByteArray {
        val card = _state.value.cards[cardIndex]
        require(card.phase() == CardPhase.REVEALED) {
            "Card $cardIndex is not REVEALED (phase=${card.phase()}); cannot decrypt until all non-quorum players have stripped"
        }
        if (card.isPartialQuorum()) {
            val track = card.quorumTracks[myId] ?: throw IllegalArgumentException(
                "Card $cardIndex is revealed to quorum ${card.visibilityQuorum} which does not include me ($myId); " +
                    "only the visibility quorum can decrypt it",
            )
            val (stripped, _) = scheme.strip(track.ciphertext, myKey.stripKey)
            return decodePlaintext(stripped)
        }
        val remainingLayers = card.encryptedBy.elements - card.strippedBy.elements
        return when {
            remainingLayers.isEmpty() -> decodePlaintext(card.ciphertext)
            remainingLayers == setOf(myId) -> {
                val (stripped, _) = scheme.strip(card.ciphertext, myKey.stripKey)
                decodePlaintext(stripped)
            }
            else -> throw IllegalArgumentException(
                "Card $cardIndex is REVEALED but still carries encryption layers $remainingLayers " +
                    "that are not mine ($myId); only the visibility quorum can decrypt it",
            )
        }
    }

    /** Optionally escrow my key to a trusted server for liveness recovery. */
    public suspend fun depositKey(escrow: KeyEscrow) {
        escrow.deposit(myId, EncryptedKey(myKey.encryptKey.raw))
    }

    private fun DeckState.applyLocalOp(index: Int, op: CardOp): DeckState {
        val updated = cards[index].applyOp(op) ?: return this
        return copy(cards = cards.mapIndexed { i, c -> if (i == index) updated else c })
    }
}

/** Wire type for Seam transport: card index + the op to apply. */
@Serializable
internal data class IndexedCardOp(val cardIndex: Int, val op: CardOp)
