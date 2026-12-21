package us.tractat.kuilt.nw.sockets

/**
 * Bonjour on one [LocalNetwork]: the little of it that finding peers takes. Closing it withdraws what it
 * published. Everything but [isWorking] and [publishedName] may block.
 */
internal interface MdnsResponder : AutoCloseable {
    /** `false` once it has broken down, for good. Close it and open another. */
    val isWorking: Boolean

    /** The name its advertisement has here, or `null` while the network has not accepted one. It can change. */
    val publishedName: String?

    /** Starts publishing [advertisement]. Call it once. */
    fun publish(advertisement: Advertisement)

    /** Starts reporting who advertises [serviceType], on a thread of its own. Call it once. */
    fun watch(serviceType: String, onSighting: (PeerSighting) -> Unit)

    /** Asks the network again who is there, in case a question or an answer was lost. */
    fun askAgain(serviceType: String)

    /** Takes seconds: a goodbye is sent more than once. A straggling sighting may still be reported afterwards. */
    override fun close()
}
