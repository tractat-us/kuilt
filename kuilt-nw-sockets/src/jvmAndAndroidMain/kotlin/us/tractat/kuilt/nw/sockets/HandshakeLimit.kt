package us.tractat.kuilt.nw.sockets

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import java.net.InetAddress

/**
 * How many accepted connections may be part way through their handshake at once. Until it finishes, a
 * connection has proved nothing, so anyone on the network can hold one open for the whole handshake timeout.
 *
 * [perAddress] is what keeps one device from taking every place in [total]. **It does not stop a device that
 * has many addresses**, and on IPv6 any device can give itself as many as it likes: enough of them take every
 * place, and nobody new gets in until they time out. Peers already connected are not affected.
 */
internal class HandshakeLimit(val total: Int, val perAddress: Int) {
    init {
        require(perAddress in 1 until total) { "one address ($perAddress) must not be able to use the whole limit ($total)" }
    }
}

/** The connections one listener has part way through, counted against [limit]. */
internal class UnfinishedHandshakes(private val limit: HandshakeLimit) {
    private val lock = reentrantLock()
    private val byAddress = HashMap<InetAddress, Int>()
    private var total = 0

    /** Takes a place for a connection from [address], to be given back with [end]. `false` if there is none. */
    fun begin(address: InetAddress): Boolean = lock.withLock {
        val held = byAddress[address] ?: 0
        if (total >= limit.total || held >= limit.perAddress) return false
        total += 1
        byAddress[address] = held + 1
        true
    }

    fun end(address: InetAddress): Unit = lock.withLock {
        val held = byAddress.getValue(address)
        total -= 1
        if (held == 1) byAddress.remove(address) else byAddress[address] = held - 1
    }
}
