package us.tractat.kuilt.identity

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** [heldAgentMixes] over the browser's IndexedDB: two names are two databases. */
class HeldAgentsApartBrowserTest {
    @Test
    fun twoNamesInOneBrowserStayApart(): TestResult = runTest {
        val appId = "test-${Random.nextLong().toULong().toString(16)}"
        assertEquals(emptySet(), heldAgentMixes({ DeviceKeyStore.platform(appId) }, { DeviceKeyStore.platform("$appId-agents") }))
    }
}
