package javax.jmdns.impl // handleRecord and the address records are package-private

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import javax.jmdns.impl.constants.DNSConstants
import javax.jmdns.impl.constants.DNSRecordClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What one peer says of itself, record by record, as a responder on the network would send it. */
internal class Announcement(
    private val name: String,
    serviceType: String,
    private val port: Int,
    private val addresses: List<String>,
    private val id: String = name,
    lasting: Duration = 120.seconds,
) {
    private val type = "$serviceType.local."

    /** Of [serviceType] too, so that an address another run announces for the same name is not taken for this one's. */
    val host: String = "$name-host-${serviceType.removePrefix("_").substringBefore('.')}.local."
    private val ttl = lasting.inWholeSeconds.toInt()

    /** It exists. Responders let this one live far longer than the rest. */
    val pointer: DNSRecord = DNSRecord.Pointer(type, DNSRecordClass.CLASS_IN, false, 75.minutes.inWholeSeconds.toInt(), "$name.$type")
    val service: DNSRecord = DNSRecord.Service("$name.$type", DNSRecordClass.CLASS_IN, true, ttl, 0, 0, port, host)
    val text: DNSRecord = "pid=$id".encodeToByteArray().let {
        DNSRecord.Text("$name.$type", DNSRecordClass.CLASS_IN, true, ttl, byteArrayOf(it.size.toByte()) + it)
    }
    val hosts: List<DNSRecord> = addresses.map {
        val address = InetAddress.getByName(it)
        if (address.address.size == 4) DNSRecord.IPv4Address(host, DNSRecordClass.CLASS_IN, false, ttl, address)
        else DNSRecord.IPv6Address(host, DNSRecordClass.CLASS_IN, false, ttl, address)
    }
    val everything: List<DNSRecord> = listOf(pointer, service, text) + hosts
}

/** Takes [records] in as if they had just come off the network. */
internal fun JmDNSImpl.takeIn(records: List<DNSRecord>): Unit = records.forEach { handleRecord(it, System.currentTimeMillis()) }

/** An IPv6 address record that holds four bytes, as nothing well-behaved sends. */
internal fun malformedAddress(host: String): DNSRecord = MalformedAddress(host, byteArrayOf(10, 0, 0, 1))

private class MalformedAddress(host: String, private val bytes: ByteArray) :
    DNSRecord.IPv6Address(host, DNSRecordClass.CLASS_IN, false, 120, bytes) {
    /** As it is. JmDNS would make a proper address of it. */
    override fun write(out: DNSOutgoing.MessageOutputStream): Unit = out.writeBytes(bytes, 0, bytes.size)
}

/**
 * Really sends [records], over multicast on loopback, so that JmDNS's own thread takes them in. Over an IPv4
 * channel, because on macOS an ordinary socket of Java's cannot multicast on loopback.
 */
internal fun multicastOnLoopback(records: List<DNSRecord>) {
    val message = DNSOutgoing(DNSConstants.FLAGS_QR_RESPONSE or DNSConstants.FLAGS_AA, true)
    records.forEach { message.addAnswer(it, 0) }
    val from = InetAddress.getByName("127.0.0.1")
    DatagramChannel.open(StandardProtocolFamily.INET).use {
        it.bind(InetSocketAddress(from, 0))
        it.setOption(StandardSocketOptions.IP_MULTICAST_IF, NetworkInterface.getByInetAddress(from))
        it.send(ByteBuffer.wrap(message.data()), InetSocketAddress(InetAddress.getByName(DNSConstants.MDNS_GROUP), DNSConstants.MDNS_PORT))
    }
}

/**
 * Ends the thread that listens as soon as it hears a record. By an [Error], because the exceptions a packet can
 * cause are caught before they get that far.
 */
internal fun JmDNSImpl.stopListeningAtTheNextRecord() {
    val listener = DNSListener { _, _, _ -> throw NotImplementedError("the listening thread ends here, on purpose") }
    addListener(listener, null)
}
