package us.tractat.kuilt.quilter

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam

/**
 * Wraps a real seam but replaces [peers] with a flow the test owns, so a test can add a
 * phantom peer or drop a real one without touching the underlying fabric.
 */
internal class PeersOverrideSeam(
    private val delegate: Seam,
    override val peers: StateFlow<Set<PeerId>>,
) : Seam by delegate
