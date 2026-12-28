package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.FeatureSupport

/**
 * One fabric's row in the table that [renderMatrix] makes.
 *
 * @property fabric the fabric's name, which labels the row.
 * @property capability what its loom says ([us.tractat.kuilt.core.Loom.capability]).
 * @property meshEvidence for a fabric that says [Reach.DIRECT], why that is believed: the `MeshConformanceSuite`
 *   subclass that runs it with three or more peers, or a note that it never has more than two.
 */
public data class MatrixEntry(
    val fabric: String,
    val capability: TransportCapability,
    val meshEvidence: String? = null,
)

/**
 * What each fabric promises, as a markdown table with a row for each of [entries], in order. A promise that a fabric
 * does not make shows its reason. Refuses a fabric that says [Reach.DIRECT] with no [MatrixEntry.meshEvidence].
 */
public fun renderMatrix(entries: List<MatrixEntry>): String {
    for (entry in entries) {
        require(entry.capability.reach != Reach.DIRECT || !entry.meshEvidence.isNullOrBlank()) {
            "fabric '${entry.fabric}' says DIRECT, so it must say why in meshEvidence " +
                "(a MeshConformanceSuite subclass, or that it has two peers at most)"
        }
    }
    val rows = entries.map { entry ->
        val says = entry.capability
        listOf(
            entry.fabric,
            says.encrypted.cell(),
            says.confirmsFlush.cell(),
            says.watchesPath.cell(),
            says.reach.name,
            says.features.support.entries.joinToString("; ") { (feature, support) -> "$feature ${support.cell()}" },
            entry.meshEvidence.orEmpty(),
        )
    }
    val header = listOf("Fabric", "encrypted", "confirmsFlush", "watchesPath", "reach", "features", "mesh evidence")
    return (listOf(header, header.map { "---" }) + rows).joinToString("\n") { it.joinToString(" | ", "| ", " |") }
}

private fun Claim.cell(): String = when (this) {
    Claim.Yes -> "✓"
    is Claim.No -> no(why)
}

private fun FeatureSupport.cell(): String = when (this) {
    FeatureSupport.Native -> "native"
    FeatureSupport.Shared -> "shared"
    is FeatureSupport.None -> no(why)
}

private fun no(why: String): String = "– ${why.replace("|", "\\|")}"
