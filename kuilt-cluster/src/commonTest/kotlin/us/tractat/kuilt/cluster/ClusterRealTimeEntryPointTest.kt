package us.tractat.kuilt.cluster

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Under a `TestDispatcher`, a cluster entry point left on its real-time defaults throws naming
 * itself and its own parameters, not the `Quilter` it builds (#3890). A consumer calls
 * `overlayServer`; `clock` and `random` are names it has never seen.
 *
 * Each test calls one entry point with every default and pins the message's opening and each
 * parameter it must name, so renaming a parameter without its hint reds here.
 */
class ClusterRealTimeEntryPointTest {

    @Test
    fun attachmentDirectoryNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("attachment-directory-real-time"))
            assertNamesItsParameters("attachmentDirectory", "replicationClock", "replicationRandom") {
                attachmentDirectory(self = PeerId("s1"), interServerSeam = seam, scope = backgroundScope, clock = { 0L })
            }
        }

    @Test
    fun overlayServerNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            // One loom per seam: an InMemoryLoom hosts a single session.
            val core = InMemoryLoom().host(Pattern("overlay-core-real-time"))
            val directory = InMemoryLoom().host(Pattern("overlay-directory-real-time"))
            assertNamesItsParameters("overlayServer", "replicationClock", "replicationRandom") {
                overlayServer(
                    self = PeerId("s1"),
                    coreSeam = core,
                    directorySeam = directory,
                    scope = backgroundScope,
                    clock = { 0L },
                )
            }
        }
}

/**
 * Asserts [build] throws the real-time check of [entryPoint] itself: the message opens with the
 * entry point, and tells the caller to pass each of [parameters].
 */
internal inline fun assertNamesItsParameters(entryPoint: String, vararg parameters: String, build: () -> Unit) {
    val message = assertFailsWith<IllegalStateException> { build() }.message.orEmpty()
    assertAll(
        {
            assertTrue(
                message.startsWith("$entryPoint constructed under a TestDispatcher"),
                "names $entryPoint, the entry point the caller called: $message",
            )
        },
        *parameters.map { parameter ->
            { assertTrue("as `$parameter`." in message, "tells the caller to pass `$parameter`: $message") }
        }.toTypedArray(),
    )
}
