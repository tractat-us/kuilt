package us.tractat.kuilt.nw.sockets

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

private const val MDNS_PORT = 5353
private const val PTR = 12
private const val TXT = 16
private const val SRV = 33
private const val IN = 1

/** Says that every earlier record of this kind under this name is out of date. */
private const val FLUSH = 0x8000

/**
 * A peer that is not there: it puts on the phone's own networks what another device's Bonjour would, and the
 * phone hears itself. Unlike a real one it can fall silent, and say how long it is to be remembered.
 */
internal class PretendPeer(serviceType: String, private val name: String, onlyOn: String? = null) : AutoCloseable {
    private val group = InetSocketAddress(InetAddress.getByName("224.0.0.251"), MDNS_PORT)
    private val socket = MulticastSocket(MDNS_PORT) // an answer from any other port is not believed
    private val devices = NetworkInterface.getNetworkInterfaces().toList()
        .filter { device -> (onlyOn == null || device.name == onlyOn) && device.isUp && !device.isLoopback && device.supportsMulticast() && device.inetAddresses.asSequence().any { it is Inet4Address } }

    private val type = "$serviceType.local".split('.')
    private val instance = listOf(name) + type

    /** Announces it as being at [addresses] and [port], to be forgotten after [seconds], or at once for a goodbye. */
    fun announce(port: Int, addresses: List<InetAddress>, seconds: Int) {
        val host = listOf("pretend-$name", "local")
        announceNameOnly(seconds)
        send(listOf(
            record(instance, SRV, IN or FLUSH, seconds) {
                writeInt(0) // priority and weight
                writeShort(port)
                name(host)
            },
            record(instance, TXT, IN or FLUSH, seconds) { text("$TXT_KEY_PEER_ID=$name") },
        ) + addresses.map { address -> record(host, if (address is Inet4Address) 1 else 28, IN or FLUSH, seconds) { write(address.address) } })
    }

    /** All that is still remembered of a device two minutes after it vanished. Nobody answers for the rest. */
    fun announceNameOnly(seconds: Int): Unit = send(listOf(record(type, PTR, IN, seconds) { name(instance) }))

    private fun send(records: List<ByteArray>) {
        val message = bytes {
            writeShort(0)
            writeShort(0x8400) // an answer, and it is the authority
            writeShort(0)
            writeShort(records.size)
            writeInt(0)
            records.forEach { write(it) }
        }
        check(devices.isNotEmpty()) { "the phone is on no network" }
        devices.forEach { device ->
            socket.networkInterface = device
            socket.send(DatagramPacket(message, message.size, group))
        }
    }

    override fun close(): Unit = socket.close()

    private fun record(name: List<String>, kind: Int, kindOfNetwork: Int, seconds: Int, contents: DataOutputStream.() -> Unit) = bytes {
        name(name)
        writeShort(kind)
        writeShort(kindOfNetwork)
        writeInt(seconds)
        val data = bytes(contents)
        writeShort(data.size)
        write(data)
    }

    private fun DataOutputStream.name(labels: List<String>) {
        labels.forEach { text(it) }
        writeByte(0)
    }

    private fun DataOutputStream.text(text: String) {
        val encoded = text.encodeToByteArray()
        writeByte(encoded.size)
        write(encoded)
    }

    private fun bytes(write: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()
}
