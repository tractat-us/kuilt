package us.tractat.kuilt.websocket.tls

import us.tractat.kuilt.test.assertAll
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.interfaces.ECPublicKey
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

class HostCertificateAuthorityTest {

    @Test
    fun caIsAnEcdsaP256CaWithItsExtensions() {
        val ca = lanAuthority().certificate
        val key = ca.publicKey as ECPublicKey
        assertAll(
            { assertEquals("SHA256withECDSA", ca.sigAlgName) },
            { assertEquals(256, key.params.curve.field.fieldSize) },
            { assertEquals(0, ca.basicConstraints, "a CA with path length 0") },
            { assertTrue(ca.keyUsage[5], "keyCertSign") },
            { assertTrue(ca.keyUsage[6], "cRLSign") },
            { assertTrue(ca.criticalExtensionOIDs.containsAll(listOf("2.5.29.19", "2.5.29.15", "2.5.29.30"))) },
            { assertEquals(ca.subjectX500Principal, ca.issuerX500Principal) },
            { assertContentEquals(keyIdOf(ca.getExtensionValue("2.5.29.14")), keyIdOf(ca.getExtensionValue("2.5.29.35"))) },
        )
    }

    @Test
    fun leafIsAServerCertificateUnderTheCaKeyIdentifier() {
        val identity = lanIdentity()
        val leaf = identity.leafCertificate
        assertAll(
            { assertEquals(-1, leaf.basicConstraints, "not a CA") },
            { assertTrue(leaf.keyUsage[0], "digitalSignature") },
            { assertEquals(listOf(SERVER_AUTH), leaf.extendedKeyUsage) },
            { assertEquals(hostNames, identity.names) },
            { assertEquals(identity.authority.certificate.subjectX500Principal, leaf.issuerX500Principal) },
            {
                assertContentEquals(
                    keyIdOf(identity.authority.certificate.getExtensionValue("2.5.29.14")),
                    keyIdOf(leaf.getExtensionValue("2.5.29.35")),
                )
            },
        )
    }

    @Test
    fun leafLivesAtMost825Days() {
        val leaf = lanAuthority().issue(hostNames, LeafLifetime.Maximum, mintClock).leafCertificate
        assertAll(
            { assertEquals(825L, (leaf.notAfter.time - leaf.notBefore.time) / 1.days.inWholeMilliseconds) },
            { assertEquals(0L, (leaf.notAfter.time - leaf.notBefore.time) % 1.days.inWholeMilliseconds) },
            { assertFailsWith<IllegalArgumentException> { LeafLifetime(826) } },
            { assertFailsWith<IllegalArgumentException> { LeafLifetime(0) } },
        )
    }

    @Test
    fun reissueKeepsTheLeafKeyAndTheCa() {
        val original = lanIdentity()
        val moved = HostNames(listOf("alice.local"), listOf(InetAddress.getByName("10.0.0.7")))
        val reissued = original.reissue(moved, LeafLifetime(90), clockAfter(3.days))
        assertAll(
            { assertEquals(original.leafCertificate.publicKey, reissued.leafCertificate.publicKey) },
            { assertEquals(original.leafPrivateKey, reissued.leafPrivateKey) },
            { assertEquals(original.caPin, reissued.caPin) },
            { assertNotEquals(original.leafCertificate.serialNumber, reissued.leafCertificate.serialNumber) },
            { assertEquals(moved, reissued.names) },
            {
                caPinningTrustManager(original.caPin, clockAfter(3.days))
                    .checkServerTrusted(reissued.certificateChain.toTypedArray(), "ECDHE_ECDSA")
            },
        )
    }

    @Test
    fun needsReissueOnANameChangeOrAnApproachingEnd() {
        // The leaf lives 825 days from an hour before mintedAt.
        val identity = lanIdentity()
        val moved = HostNames(listOf("alice.local"), listOf(InetAddress.getByName("10.0.0.7")))
        assertAll(
            { assertEquals(false, identity.needsReissue(hostNames, mintClock, renewBefore = 30.days)) },
            { assertEquals(false, identity.needsReissue(hostNames, clockAfter(790.days), renewBefore = 30.days)) },
            { assertEquals(true, identity.needsReissue(hostNames, clockAfter(800.days), renewBefore = 30.days)) },
            { assertEquals(true, identity.needsReissue(hostNames, clockAfter(900.days), renewBefore = 30.days)) },
            { assertEquals(true, identity.needsReissue(moved, mintClock, renewBefore = 30.days)) },
        )
    }

    @Test
    fun aLeafEndsNoLaterThanItsCa() {
        val authority = HostCertificateAuthority.mint("ten-day CA", PermittedNames.LocalNetwork, 10.days, mintClock)
        val identity = authority.issue(hostNames, LeafLifetime.Maximum, mintClock)
        assertAll(
            { assertEquals(authority.certificate.notAfter, identity.leafCertificate.notAfter) },
            { caPinningTrustManager(authority.pin, mintClock).checkServerTrusted(identity.certificateChain.toTypedArray(), "ECDHE_ECDSA") },
        )
    }

    @Test
    fun issueRefusesNamesTheCaMayNotVouchFor() {
        val authority = lanAuthority()
        assertAll(
            { assertFailsWith<IllegalArgumentException> { authority.issue(HostNames(listOf("example.com"), emptyList()), LeafLifetime(30), mintClock) } },
            {
                assertFailsWith<IllegalArgumentException> {
                    authority.issue(HostNames(emptyList(), listOf(InetAddress.getByName("8.8.8.8"))), LeafLifetime(30), mintClock)
                }
            },
        )
    }

    @Test
    fun issueRefusesOnceTheCaHasExpired() {
        val authority = HostCertificateAuthority.mint("short CA", PermittedNames.LocalNetwork, 2.days, mintClock)
        assertFailsWith<IllegalArgumentException> { authority.issue(hostNames, LeafLifetime(1), clockAfter(5.days)) }
    }

    @Test
    fun encodeThenDecodeKeepsTheWholeIdentity() {
        val identity = lanIdentity()
        val kept = HostTlsIdentity.decode(identity.encode())
        assertAll(
            { assertContentEquals(identity.leafCertificate.encoded, kept.leafCertificate.encoded) },
            { assertContentEquals(identity.authority.certificate.encoded, kept.authority.certificate.encoded) },
            { assertContentEquals(identity.leafPrivateKey.encoded, kept.leafPrivateKey.encoded) },
            { assertEquals(identity.caPin, kept.caPin) },
            // The kept CA key still signs: a restart can re-sign the leaf under the same pin.
            {
                val reissued = kept.reissue(hostNames, LeafLifetime(30), mintClock)
                caPinningTrustManager(identity.caPin, mintClock).checkServerTrusted(reissued.certificateChain.toTypedArray(), "ECDHE_ECDSA")
            },
        )
    }

    @Test
    fun encodingIsPemOpensslReads() {
        val text = lanIdentity().encode().decodeToString()
        assertAll(
            { assertEquals(2, Regex("-----BEGIN CERTIFICATE-----").findAll(text).count()) },
            { assertEquals(2, Regex("-----BEGIN PRIVATE KEY-----").findAll(text).count()) },
            { assertTrue(text.lines().all { it.length <= 64 }) },
        )
    }

    @Test
    fun decodeRefusesPiecesThatDoNotBelongTogether() {
        val oneIdentity = lanIdentity()
        val one = Pem.decode(oneIdentity.encode().decodeToString())
        val other = Pem.decode(lanIdentity().encode().decodeToString())
        fun encoded(blocks: List<Pair<String, ByteArray>>) =
            blocks.joinToString("") { (label, der) -> Pem.encode(label, der) }.encodeToByteArray()
        assertAll(
            // Control: the same re-encoding of untouched blocks decodes.
            { HostTlsIdentity.decode(encoded(one)) },
            { assertFailsWith<IllegalArgumentException> { HostTlsIdentity.decode(encoded(listOf(one[0], one[1], other[2], one[3]))) } },
            { assertFailsWith<IllegalArgumentException> { HostTlsIdentity.decode(encoded(listOf(one[0], one[1], one[2], other[3]))) } },
            { assertFailsWith<IllegalArgumentException> { HostTlsIdentity.decode(encoded(listOf(other[0], one[1], one[2], one[3]))) } },
            { assertFailsWith<IllegalArgumentException> { HostTlsIdentity.decode(encoded(listOf(one[1], one[0], one[2], one[3]))) } },
            { assertFailsWith<IllegalArgumentException> { HostTlsIdentity.decode(encoded(one.take(3))) } },
            // Valid base64 that is not a certificate.
            {
                assertFailsWith<IllegalArgumentException> {
                    HostTlsIdentity.decode(encoded(listOf(Pem.CERTIFICATE to byteArrayOf(1, 2, 3), one[1], one[2], one[3])))
                }
            },
            // A leaf the kept CA really signed, but over an RSA key: the EC leaf key cannot be its own.
            {
                val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                val rsaLeaf = oneIdentity.authority.signLeaf(rsa.public, hostNames, LeafLifetime(30), mintedAt)
                assertFailsWith<IllegalArgumentException> {
                    HostTlsIdentity.decode(encoded(listOf(Pem.CERTIFICATE to rsaLeaf.encoded, one[1], one[2], one[3])))
                }
            },
        )
    }

    @Test
    fun pinIsUnpaddedBase64UrlSha256OfTheCaKey() {
        val authority = lanAuthority()
        val digest = MessageDigest.getInstance("SHA-256").digest(authority.certificate.publicKey.encoded)
        val expected = Base64.UrlSafe.encode(digest).trimEnd('=')
        assertAll(
            { assertEquals(expected, authority.pin.encoded) },
            { assertEquals(43, authority.pin.encoded.length) },
            { assertEquals(authority.pin, CaPin.parse(authority.pin.encoded)) },
            { assertFailsWith<IllegalArgumentException> { CaPin.parse(authority.pin.encoded + "=") } },
            { assertFailsWith<IllegalArgumentException> { CaPin.parse(digest.joinToString("") { "%02x".format(it) }) } },
            { assertFailsWith<IllegalArgumentException> { CaPin.parse(authority.pin.encoded.dropLast(1) + "+") } },
        )
    }

    @Test
    fun namesRefuseWhatNoCertificateCanCarry() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { HostNames(emptyList(), emptyList()) } },
            { assertFailsWith<IllegalArgumentException> { HostNames(listOf("*.local"), emptyList()) } },
            { assertFailsWith<IllegalArgumentException> { HostNames(listOf(".local"), emptyList()) } },
            { assertFailsWith<IllegalArgumentException> { IpRange.parse("192.168.1.0/16") } },
            { assertFailsWith<IllegalArgumentException> { IpRange.parse("10.0.0.0/33") } },
            { assertFailsWith<IllegalArgumentException> { IpRange.parse("example.com/8") } },
            // Address-shaped but not addresses: refused as input, never handed to a resolver.
            { assertFailsWith<IllegalArgumentException> { IpRange.parse("999.1.1.1/8") } },
            { assertFailsWith<IllegalArgumentException> { IpRange.parse("zz::/8") } },
            { assertFailsWith<IllegalArgumentException> { IpRange.parse("1.2.3/8") } },
            { assertFailsWith<IllegalArgumentException> { IpRange.parse("1::2::3/128") } },
            { assertFailsWith<IllegalArgumentException> { IpRange.parse("1:2:3:4:5:6:7:8:9/128") } },
            { assertFailsWith<IllegalArgumentException> { IpRange.parse("10.0.0.0/+8") } },
            { assertEquals("10.0.0.0/8", IpRange.parse("10.0.0.0/8").toString()) },
            { assertEquals("2001:db8:0:0:0:0:0:0/32", IpRange.parse("2001:db8::/32").toString()) },
            { assertEquals("0:0:0:0:0:0:0:1/128", IpRange.parse("::1/128").toString()) },
            { assertEquals("0:0:0:0:0:0:0:0/0", IpRange.parse("::/0").toString()) },
            { assertEquals("1:2:3:4:5:6:7:8/128", IpRange.parse("1:2:3:4:5:6:7:8/128").toString()) },
            { assertEquals("64:ff9b:0:0:0:0:a00:7/128", IpRange.parse("64:ff9b::10.0.0.7/128").toString()) },
            { assertEquals("ALICE.local".lowercase(), HostNames(listOf("ALICE.local"), emptyList()).dnsNames.single()) },
        )
    }

    @Test
    fun namesRefuseWhatNoPeerDialsAHostBy() {
        // The CA's "permits nothing" subtrees are `invalid`, `0.0.0.0/32` and `::/128` (#4225): a leaf
        // naming one of them would fall inside the very subtree meant to match nothing. Each refusal
        // sits beside a near miss that is accepted, so a red means the refusal is too wide, not absent.
        val lan = InetAddress.getByName("10.0.0.7")
        assertAll(
            { assertFailsWith<IllegalArgumentException> { HostNames(emptyList(), listOf(InetAddress.getByName("0.0.0.0"))) } },
            { assertFailsWith<IllegalArgumentException> { HostNames(emptyList(), listOf(InetAddress.getByName("::"))) } },
            { assertFailsWith<IllegalArgumentException> { HostNames(listOf("alice.local"), listOf(lan, InetAddress.getByName("0.0.0.0"))) } },
            { assertFailsWith<IllegalArgumentException> { HostNames(listOf("invalid"), emptyList()) } },
            { assertFailsWith<IllegalArgumentException> { HostNames(listOf("alice.invalid"), emptyList()) } },
            { assertFailsWith<IllegalArgumentException> { HostNames(listOf("alice.local", "ALICE.INVALID"), listOf(lan)) } },
            { assertEquals(listOf(lan), HostNames(emptyList(), listOf(lan)).ipAddresses) },
            { assertEquals(listOf("notinvalid"), HostNames(listOf("notinvalid"), emptyList()).dnsNames) },
            { assertEquals(listOf("invalid.local"), HostNames(listOf("invalid.local"), emptyList()).dnsNames) },
        )
    }

    @Test
    fun aCaPinnedChainRejectionIsACertificateException() {
        // The trust manager's contract for a JSSE engine: refusals are CertificateException, never a
        // runtime exception escaping the handshake.
        val identity = lanIdentity()
        assertFailsWith<CertificateException> {
            caPinningTrustManager(lanAuthority().pin, mintClock).checkServerTrusted(identity.certificateChain.toTypedArray(), "ECDHE_ECDSA")
        }
    }

    @Test
    fun aCaPermittingOnlyAddressesVouchesForNoDnsName() {
        val ipOnly = HostCertificateAuthority.mint("ip-only CA", PermittedNames(emptyList(), listOf(IpRange.parse("10.0.0.0/8"))), 3650.days, mintClock)
        val inRange = InetAddress.getByName("10.0.0.7")
        assertAll(
            // Control: the form it permits still issues.
            { ipOnly.issue(HostNames(emptyList(), listOf(inRange)), LeafLifetime(30), mintClock) },
            { assertFailsWith<IllegalArgumentException> { ipOnly.issue(HostNames(listOf("bank.example.com"), emptyList()), LeafLifetime(30), mintClock) } },
            { assertFailsWith<IllegalArgumentException> { ipOnly.issue(HostNames(listOf("bank.example.com"), listOf(inRange)), LeafLifetime(30), mintClock) } },
        )
    }

    @Test
    fun aCaPermittingOnlyDnsNamesVouchesForNoAddress() {
        val dnsOnly = HostCertificateAuthority.mint("dns-only CA", PermittedNames(listOf("local"), emptyList()), 3650.days, mintClock)
        assertAll(
            // Control: the form it permits still issues.
            { dnsOnly.issue(HostNames(listOf("alice.local"), emptyList()), LeafLifetime(30), mintClock) },
            { assertFailsWith<IllegalArgumentException> { dnsOnly.issue(HostNames(emptyList(), listOf(InetAddress.getByName("8.8.8.8"))), LeafLifetime(30), mintClock) } },
            { assertFailsWith<IllegalArgumentException> { dnsOnly.issue(HostNames(emptyList(), listOf(InetAddress.getByName("2001:db8::1"))), LeafLifetime(30), mintClock) } },
        )
    }

    @Test
    fun mintRefusesALifetimeEndingPastTheYear9999() {
        assertFailsWith<IllegalArgumentException> {
            HostCertificateAuthority.mint("forever CA", PermittedNames.LocalNetwork, (20_000 * 365).days, mintClock)
        }
    }

    @Test
    fun aCaEndingAfter2049WritesGeneralizedTime() {
        // UTCTime has a two-digit year, so an end past 2049 written as UTCTime would read back a
        // century early. Reading back the exact instant proves the GeneralizedTime branch ran.
        val lifetime = (30 * 365).days
        val ca = HostCertificateAuthority.mint("30-year CA", PermittedNames.LocalNetwork, lifetime, mintClock)
        assertAll(
            { assertEquals((mintedAt - 1.hours + lifetime).toEpochMilliseconds(), ca.certificate.notAfter.time) },
            { assertTrue(ca.certificate.notAfter.time > Instant.parse("2050-01-01T00:00:00Z").toEpochMilliseconds()) },
            { ca.issue(hostNames, LeafLifetime.Maximum, mintClock) },
        )
    }

    @Test
    fun oidEncodesAFirstSubidentifierPastSevenBits() {
        // X.690's own example: {2 999 3} is 88 37 03.
        assertContentEquals(byteArrayOf(0x06, 0x03, 0x88.toByte(), 0x37, 0x03), Der.oid("2.999.3"))
    }

    /** The last 20 bytes of an SKI or AKI extension value are the key identifier itself. */
    private fun keyIdOf(extensionValue: ByteArray): ByteArray = extensionValue.copyOfRange(extensionValue.size - 20, extensionValue.size)
}
