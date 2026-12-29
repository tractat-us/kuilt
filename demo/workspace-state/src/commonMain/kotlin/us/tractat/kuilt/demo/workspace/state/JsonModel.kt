package us.tractat.kuilt.demo.workspace.state

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ElementId
import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonPath
import us.tractat.kuilt.crdt.JsonValue
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece

/**
 * The JSON model's state: the document plus the delta of the mutation that produced it.
 *
 * [lastDelta] is the `Patch.delta` that the write returned — exactly what a replicator would
 * broadcast — kept only so [JsonModel.encodedSize] can measure it. [JsonModel.merge] produces a
 * state with no last delta.
 */
public data class JsonState(val doc: JsonCrdt, val lastDelta: JsonCrdt?)

/**
 * The JSON dinner model: one [JsonCrdt] document `{"shortlist": [{name, price}], "budget": 30}`.
 *
 * A venue's handle is its [ElementId] in the `shortlist`. Every write goes by path, so a price is set in place and nothing
 * beside it travels.
 */
public object JsonModel : DinnerModel<JsonState> {
    override val name: String = "json"

    private val shortlist = JsonPath("shortlist")
    private val budget = JsonPath("budget")
    private const val NAME = "name"
    private const val PRICE = "price"

    override fun empty(replica: ReplicaId): JsonState = JsonState(JsonCrdt.empty(), lastDelta = null)

    override fun addVenue(
        s: JsonState,
        replica: ReplicaId,
        name: String,
        price: Int,
    ): Pair<JsonState, VenueHandle> {
        val venue = JsonContent.Object(NAME to JsonContent.Value(name), PRICE to JsonContent.Value(price))
        lateinit var id: ElementId
        val patch = s.doc.edit(replica) { id = insert(shortlist, after = elements(shortlist).lastOrNull(), venue) }
        return s.after(patch) to VenueHandle(id)
    }

    /** @throws us.tractat.kuilt.crdt.ElementGoneException if somebody removed the venue. */
    override fun setPrice(s: JsonState, replica: ReplicaId, venue: VenueHandle, price: Int): JsonState =
        s.after(s.doc.edit(replica) { set(shortlist / venue.element / PRICE, JsonContent.Value(price)) })

    override fun removeVenue(s: JsonState, replica: ReplicaId, venue: VenueHandle): JsonState =
        s.after(s.doc.edit(replica) { remove(shortlist / venue.element) })

    override fun setBudget(s: JsonState, replica: ReplicaId, budget: Int): JsonState =
        s.after(s.doc.edit(replica) { set(this@JsonModel.budget, JsonContent.Value(budget)) })

    override fun merge(a: JsonState, b: JsonState): JsonState = JsonState(a.doc.piece(b.doc), lastDelta = null)

    /**
     * The venues that have a name. One that was removed while somebody set its price comes back with a price and no name, and
     * this model leaves it out: a venue without a name is no use to anybody. A price written twice at once shows as the higher.
     */
    override fun shortlist(s: JsonState): List<VenueView> = s.doc.elements(shortlist).mapNotNull { id ->
        val names = values(s.doc[shortlist / id / NAME]).map { (it as JsonValue.Str).value }
        val prices = numbers(s.doc[shortlist / id / PRICE])
        if (names.isEmpty() || prices.isEmpty()) null else VenueView(VenueHandle(id), names.min(), prices.max())
    }

    /** Ascending by amount: every concurrent write survives the merge. */
    override fun budgetCandidates(s: JsonState): List<Int> = numbers(s.doc[budget]).sorted()

    /**
     * The one value when there is exactly one, and `null` otherwise. `JsonCrdt` picks no winner between
     * concurrent writes, so with two or more candidates there is no
     * single answer — any choice would be an application policy, not the model's. `null` with an
     * empty [budgetCandidates] means the budget was never set.
     */
    override fun effectiveBudget(s: JsonState): Int? = numbers(s.doc[budget]).singleOrNull()

    override fun causalDots(s: JsonState): Set<Dot> = s.doc.causalDots()

    /** CBOR (the codec `Quilter` defaults to) over [JsonCrdt.serializer], applied to the last `Patch.delta`. */
    @OptIn(ExperimentalSerializationApi::class)
    override fun encodedSize(s: JsonState): Int {
        val delta = checkNotNull(s.lastDelta) {
            "json: this state came from merge, not a mutation, so it has no last delta to measure"
        }
        return Cbor { alwaysUseByteString = true }.encodeToByteArray(JsonCrdt.serializer(), delta).size
    }

    private val VenueHandle.element: ElementId get() = id as ElementId

    private fun JsonState.after(patch: Patch<JsonCrdt>): JsonState = JsonState(doc.piece(patch), lastDelta = patch.delta)

    private fun values(content: JsonContent?): Set<JsonValue> = (content as? JsonContent.Value)?.candidates.orEmpty()

    private fun numbers(content: JsonContent?): List<Int> = values(content).map { (it as JsonValue.Num).value.toInt() }
}
