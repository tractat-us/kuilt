package us.tractat.kuilt.demo.workspace.state

import us.tractat.kuilt.crdt.ElementGoneException
import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonPath
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The five merge probes against [JsonModel]: one `JsonCrdt`, in which a price is set in place. Every probe also asserts
 * merge-order independence inside [MergeProbe].
 */
class JsonModelProbeTest {
    private val m = JsonModel

    /** P1: the edit lands on Due, and its handle still reaches it. */
    @Test fun listIdentityEditLandsOnDue() {
        val r = MergeProbe.listIdentity(m)
        assertAll(
            { assertEquals(VenueView(r.base[1], "Due", 22), r.byHandle(r.base[1])) },
            { assertEquals(listOf("Uno@40", "Due@22", "Tre@30", "Zero@10"), r.rows, "merged shortlist") },
        )
    }

    /** P1b: the same when Uno is removed at that moment, so that Due moves to the front. */
    @Test fun listIdentityHoldsWhenTheVenueAheadIsRemoved() {
        val r = MergeProbe.identityAfterShift(m)
        assertAll(
            { assertEquals(VenueView(r.base[1], "Due", 22), r.byHandle(r.base[1])) },
            { assertEquals(listOf("Due@22", "Tre@30"), r.rows, "merged shortlist") },
        )
    }

    /** After that merge, a UI on `b` that still holds Due's handle sets its price again. */
    @Test fun actionThroughHandleAfterShiftLandsOnDue() {
        val (merged, hs) = MergeProbe.afterShift(m)
        val acted = m.setPrice(merged, MergeProbe.b, hs[1], 20)
        assertEquals(listOf(VenueView(hs[1], "Due", 20), VenueView(hs[2], "Tre", 30)), m.shortlist(acted))
    }

    /** UNSUPPORTED: a UI still holds the handle of a venue that somebody removed. Its price is refused by name, and a second remove does nothing. */
    @Test fun aPriceForARemovedVenueIsRefused() {
        val (s, hs) = MergeProbe.base(m)
        val without = m.merge(s, m.removeVenue(s, MergeProbe.a, hs[1]))
        assertAll(
            { assertFailsWith<ElementGoneException> { m.setPrice(without, MergeProbe.b, hs[1], 20) } },
            { assertEquals(m.shortlist(without), m.shortlist(m.removeVenue(without, MergeProbe.b, hs[1]))) },
        )
    }

    /** P2: one Uno. Both prices stay in the document, and the shortlist shows the higher, which is this model's choice. */
    @Test fun concurrentFieldEditKeepsOneVenueWithBothPrices() {
        val (s, hs) = MergeProbe.base(m)
        val merged = m.merge(m.setPrice(s, MergeProbe.a, hs[0], 35), m.setPrice(s, MergeProbe.b, hs[0], 45))
        val price = JsonPath("shortlist") / merged.doc.elements(JsonPath("shortlist")).first() / "price"
        assertAll(
            { assertEquals(listOf("Uno@45", "Due@25", "Tre@30"), MergeProbe.concurrentFieldEdit(m).rows, "merged shortlist") },
            { assertEquals(JsonContent.Value(JsonContent.Value(35).candidates + JsonContent.Value(45).candidates), merged.doc[price]) },
        )
    }

    /**
     * P3: the document keeps b's price of 28 for Tre, and nothing else of it, since a removed the rest. A venue without a name
     * is no use, so [JsonModel.shortlist] leaves it out. An app that wants the venue back writes the whole of it.
     */
    @Test fun deleteVersusEditLeavesAPriceWithoutAName() {
        val (s, hs) = MergeProbe.base(m)
        val merged = m.merge(m.removeVenue(s, MergeProbe.a, hs[2]), m.setPrice(s, MergeProbe.b, hs[2], 28))
        val last = (merged.doc["shortlist"] as JsonContent.List).elements.last()
        assertAll(
            { assertEquals(listOf("Uno@40", "Due@25"), MergeProbe.deleteVersusEdit(m).rows, "merged shortlist") },
            { assertEquals(JsonContent.Object("price" to JsonContent.Value(28)), last) },
        )
    }

    /** P4: no single answer; both values survive. */
    @Test fun concurrentBudgetHasNoWinnerAndKeepsBoth() {
        assertEquals(null to listOf(30, 50), MergeProbe.concurrentBudget(m))
    }

    /**
     * P5: JVM CBOR (the codec `Quilter` defaults to), of the delta. It does not carry the list, whoever writes. The few bytes
     * more in a longer list are the numbers in it, which have grown.
     */
    @Test fun fieldEditDeltaCarriesNoOtherVenue() = assertAll(
        { assertEquals(67, MergeProbe.fieldEditSize(m), "by the author of the venues") },
        { assertEquals(68, MergeProbe.fieldEditSizeBy(m, MergeProbe.b), "by another") },
        { assertEquals(listOf(64, 71, 71), listOf(1, 10, 30).map { MergeProbe.fieldEditSizeAt(m, it) }, "at 1, 10 and 30 venues") },
    )
}
