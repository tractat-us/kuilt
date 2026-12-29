package us.tractat.kuilt.quilter

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.asRosterOf

/**
 * Wraps a real seam but replaces [peers] with a flow the test owns, so a test can add a
 * phantom peer or drop a real one without touching the underlying fabric. This peer is always listed.
 */
internal class PeersOverrideSeam(
    private val delegate: Seam,
    peers: StateFlow<Set<PeerId>>,
) : Seam by delegate {
    override val peers: StateFlow<Roster> = peers.asRosterOf(delegate.selfId)
}
