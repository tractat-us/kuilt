package us.tractat.kuilt.nw

import us.tractat.kuilt.core.PeerId

/** The hello of a seam that has dropped nobody, for a test that is not about the count (#4372). */
internal fun NwWire.encodeHello(peerId: PeerId, nonce: ByteArray, drops: NwDropCount = NwDropCount.ZERO): ByteArray =
    encodeHello(NwHello(peerId, nonce, drops))
