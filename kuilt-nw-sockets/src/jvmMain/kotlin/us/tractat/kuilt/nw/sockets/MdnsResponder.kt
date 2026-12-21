package us.tractat.kuilt.nw.sockets

/**
 * Bonjour on one [LocalNetwork]: the little of it that finding peers takes. Closing it withdraws what it
 * published. Everything but [isWorking], [publishedName] and [heard] may block.
 */
internal interface MdnsResponder : AutoCloseable {
    /** `false` once it has broken down, for good. Close it and open another. */
    val isWorking: Boolean

    /** The name its advertisement has here, or `null` while the network has not accepted one. It can change. */
    val publishedName: String?

    /** Starts publishing [advertisement]. Call it once. */
    fun publish(advertisement: Advertisement)

    /** Starts looking for whoever advertises [serviceType]. Call it once. */
    fun watch(serviceType: String)

    /**
     * Who advertises [serviceType] now, as far as has been heard. A peer is among them once its id is known. Cheap,
     * since it asks nobody, and what somebody who has been watching for a while is to go by.
     */
    fun heard(serviceType: String): List<FoundPeer>

    /** Asks the network again who is there, in case a question or an answer was lost. */
    fun askAgain(serviceType: String)

    /** Takes seconds: a goodbye is sent more than once. */
    override fun close()
}
