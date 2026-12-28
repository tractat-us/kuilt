package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [heldAgentMixes] over one Android Keystore, which every name on the phone shares: a persona key is
 * told apart by its alias alone, and here one name starts with the other.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HeldAgentsApartKeystoreTest {
    @Test
    fun twoNamesInOneKeystoreStayApart() = runTest {
        val noBackup = Files.createTempDirectory("kuilt-held-agents").toFile()
        val keystore = FakeKeystore()
        fun named(appId: String) = platformStore(appId, noBackup, keystore, 33) { NOW }
        assertEquals(emptySet(), heldAgentMixes({ named("board") }, { named("board-agents") }))
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
