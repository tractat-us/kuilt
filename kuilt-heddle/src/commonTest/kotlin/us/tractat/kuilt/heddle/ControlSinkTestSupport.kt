package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.Patch

/** A [ControlLedgerSink] that keeps nothing: for a control plane whose data plane a test never reads. */
internal object DiscardingControlSink : ControlLedgerSink {
    override fun write(patch: Patch<EntitlementLedger>) = Unit

    override fun publish() = Unit
}

/**
 * Writes [patch] the way a control apply does, then publishes it as the apply does once it lets go
 * of the control lock: a test standing in for the control plane does both.
 */
internal fun ControlLedgerSink.writeAndPublish(patch: Patch<EntitlementLedger>) {
    write(patch)
    publish()
}
