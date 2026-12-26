package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.Seam

/**
 * Every link and count of each composite, for the report of a run that hangs. The harness has cancelled the body of the test
 * by then, and so what the body was sending has been withdrawn.
 */
internal fun linksOf(vararg ends: Pair<String, Seam>): String =
    ends.joinToString("\n") { (name, seam) -> "$name: ${(seam as CompositeSeam).peersStrandOrNull()?.links ?: "the lock is held"}" }
