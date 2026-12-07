package us.tractat.kuilt.websocket.tls

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The store a server engine reads holds the leaf's key with the chain `[leaf, CA]`. Engine-free, so it
 * runs on the Android unit-test variant too; `HostTlsServingTest` serves it from a real server.
 */
class HostTlsKeyStoreTest {

    @Test
    fun theStoreHoldsTheLeafKeyWithTheLeafThenTheCa() {
        val identity = lanIdentity()
        val password = "store".toCharArray()

        val store = identity.keyStore("host", password)

        assertAll(
            { assertEquals(listOf(identity.leafCertificate, identity.authority.certificate), store.getCertificateChain("host").toList()) },
            { assertEquals(identity.leafPrivateKey.encoded.toList(), store.getKey("host", password).encoded.toList()) },
            { assertEquals(listOf("host"), store.aliases().toList()) },
        )
    }
}
