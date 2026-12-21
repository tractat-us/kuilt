package us.tractat.kuilt.nw

import com.sun.jna.Library
import com.sun.jna.NativeLibrary
import org.junit.Assume.assumeTrue
import us.tractat.kuilt.test.assertAll
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * [NwNativeLib.load] hands out one `libkuilt.dylib` for the life of the process, even when every caller
 * drops it and garbage is collected in between (#4364).
 *
 * ## Why this watches JNA's [NativeLibrary]
 * JNA's cache holds a [NativeLibrary] weakly. Once it is collected, the next load opens the dylib again.
 * From a jar, that unpacks a second file and maps a second copy, which can crash the process. In this
 * module's own tests the dylib is a file in a build directory, so a second load finds the image already
 * mapped, and neither a symbol's address nor the file's path can show the fault. Whether JNA kept its
 * [NativeLibrary] shows it from either place, without calling into the dylib. The interface proxy cannot
 * stand in for it: JNA builds a new one on each load.
 *
 * ## How it knows the garbage was collected
 * The C library is opened through the same JNA cache and dropped at the same moment. The test goes on only
 * after a collection has cleared that one, so a kept dylib was kept by [NwNativeLib], not by luck.
 *
 * Another test in the same JVM that still holds the dylib would hide the fault. To check that this test can
 * fail, run it alone.
 */
class NwNativeLibSingleCopyTest {

    @Test
    fun aLibraryDroppedByEveryCallerIsTheSameOneOnTheNextLoad() {
        assumeTrue("libkuilt.dylib is macOS-only; this test no-ops elsewhere.", isMacOs())
        val dropped = loadAndDrop()
        val control = openAndDropTheCLibrary()

        collectUntilCleared(control)
        val survivor = dropped.get()

        assertAll(
            { assertNull(control.get(), "the rig must collect a library that only JNA's cache still knows") },
            { assertNotNull(survivor, "the dylib was collected, so the next load opens a second copy") },
            { assertSame(survivor, nativeLibrary(), "the next load must be the library already open") },
        )
    }

    /** Loaded in its own frame, so no local of the test method keeps the library reachable. */
    private fun loadAndDrop(): WeakReference<NativeLibrary> = WeakReference(nativeLibrary())

    private fun openAndDropTheCLibrary(): WeakReference<NativeLibrary> = WeakReference(NativeLibrary.getInstance("c"))

    private fun nativeLibrary(): NativeLibrary {
        val lib = assertNotNull(NwNativeLib.load(), "Native.load returned null on macOS")
        return (Proxy.getInvocationHandler(lib) as Library.Handler).nativeLibrary
    }

    @Suppress("ExplicitGarbageCollectionCall")
    private fun collectUntilCleared(ref: WeakReference<*>) {
        repeat(GC_ATTEMPTS) {
            System.gc()
            if (ref.get() == null) return
            Thread.sleep(GC_POLL_MILLIS)
        }
    }

    private fun isMacOs(): Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("mac")

    private companion object {
        const val GC_ATTEMPTS = 200
        const val GC_POLL_MILLIS = 50L
    }
}
