package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** [heldAgentMixes] over one Keychain: two names are two services. Over [FakeKeychain]. */
class HeldAgentsApartKeychainTest {
    @Test
    fun twoNamesInOneKeychainStayApart() = runTest {
        val keychain = FakeKeychain()
        val support = freshDirectory("kuilt-held-agents")
        val appId = freshAppId()
        fun named(appId: String) = keychainDeviceKeyStore(appId, support, keychain) {}
        assertEquals(emptySet(), heldAgentMixes({ named(appId) }, { named("$appId-agents") }))
    }
}
