package us.tractat.kuilt.core

/**
 * Thrown by [Seam.sendTo] and [Seam.broadcast] when a torn seam refuses the send. The frame has not gone out, and that
 * seam never takes another. A torn mesh throws it from [us.tractat.kuilt.core.fabric.Mesh.addLink] too, and
 * a [Seam.flush] may carry one in [FlushOutcome.Failed].
 *
 * **The seam that tore may be one underneath the seam you called.** A union of two tiers passes on the refusal of one tier
 * while the other still works, and a resumed channel that of its old link once it has a new one. So this type says why the
 * send failed. Whether your own seam is over is what [Seam.state] says.
 *
 * It has a type of its own so that a caller need not guess (#3048). A programming error is an [IllegalStateException]
 * too, and so is a cancellation. An absent peer is [PeerNotConnected], which is not a [SeamTorn].
 *
 * Every seam owes its caller this type, one written outside kuilt too. `SeamConformanceSuite.sendOnTornSeamThrows` asks for it.
 */
public class SeamTorn(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
