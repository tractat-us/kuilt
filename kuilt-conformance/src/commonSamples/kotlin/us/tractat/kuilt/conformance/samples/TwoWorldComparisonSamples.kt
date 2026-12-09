package us.tractat.kuilt.conformance.samples

import us.tractat.kuilt.conformance.RecordingLoom
import us.tractat.kuilt.conformance.RoomTranscripts
import us.tractat.kuilt.conformance.TwoWorldComparison

/**
 * Fails when a co-player could tell that two tables held the same player. Each [RecordingLoom] is a
 * co-player's loom at one table, in one world: in world A one player sits at both tables, in world B
 * a different player sits at each.
 */
public fun sampleTwoWorldComparison(
    tableOneWorldA: RecordingLoom,
    tableTwoWorldA: RecordingLoom,
    tableOneWorldB: RecordingLoom,
    tableTwoWorldB: RecordingLoom,
) {
    val comparison = TwoWorldComparison.of(
        oneDevice = RoomTranscripts(tableOneWorldA.received(), tableTwoWorldA.received()),
        twoDevices = RoomTranscripts(tableOneWorldB.received(), tableTwoWorldB.received()),
    )
    // Empty transcripts share nothing: check something was recorded before trusting a pass.
    check(comparison.runsCompared > 0) { "the co-players recorded nothing" }
    // A red names each linking value, as hex and as text, with where it sits at each table.
    check(!comparison.linked) { comparison.report() }
}
