@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package us.tractat.kuilt.test

import kotlinx.cinterop.toKString
import platform.Foundation.NSTemporaryDirectory
import platform.posix.getenv

/**
 * The folder an Apple test should make its temporary files in, ending in `/`.
 *
 * Under Gradle it is the test task's own folder, which the `kuilt.kmp-library` convention plugin names
 * in `KUILT_TEST_TMPDIR` and empties before every run, so a file a test leaves behind lasts only until
 * the next run (#4347). `NSTemporaryDirectory()` outlives the process and macOS did not clear it: one
 * Mac collected tens of thousands of `kuilt-*` folders there. Setting `TMPDIR` does not move it, which
 * is why the plugin passes a variable of its own. Outside such a task, for a test binary run by hand,
 * the answer is `NSTemporaryDirectory()`.
 *
 * The folder is shared by every test in the run, so a caller still picks a name no other test uses.
 */
public fun testTemporaryDirectory(): String {
    val dir = getenv(TEST_TMPDIR_VARIABLE)?.toKString()?.takeIf { it.isNotEmpty() } ?: NSTemporaryDirectory()
    return dir.trimEnd('/') + "/"
}

/** The variable the convention plugin sets; on the iOS simulator it arrives as `SIMCTL_CHILD_` plus this. */
private const val TEST_TMPDIR_VARIABLE = "KUILT_TEST_TMPDIR"
