@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the guard's NEGATIVE case — `checkNotUnderTestDispatcher` must not fire when the scope is not a TestDispatcher, so the scope handed to it has to be a real one. It is a structural argument only: nothing is launched in it, so there is no virtual-clock decoupling.
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TestDispatcherGuardTest {

    @Test
    fun guard_throwsIllegalStateException_whenStrictAndUnderTestDispatcher() =
        runTest(UnconfinedTestDispatcher()) {
            val ex = assertFailsWith<IllegalStateException> {
                checkNotUnderTestDispatcher(
                    scope = backgroundScope,
                    typeName = "Widget",
                    substitute = "FakeWidget",
                    strict = true,
                    expectVirtualTime = false,
                )
            }
            assertTrue(
                "TestDispatcher" in ex.message!! || "virtual time" in ex.message!!,
                "Diagnostic must mention TestDispatcher or virtual time: ${ex.message}",
            )
            assertTrue("Widget" in ex.message!!, "Diagnostic must name the type: ${ex.message}")
            assertTrue("FakeWidget" in ex.message!!, "Diagnostic must name the substitute: ${ex.message}")
        }

    @Test
    fun guard_printsWarningAndDoesNotThrow_whenNotStrictAndUnderTestDispatcher() =
        runTest(UnconfinedTestDispatcher()) {
            // Must not throw — just emits a warning
            checkNotUnderTestDispatcher(
                scope = backgroundScope,
                typeName = "Widget",
                substitute = "FakeWidget",
                strict = false,
                expectVirtualTime = false,
            )
        }

    @Test
    fun guard_doesNothing_whenExpectVirtualTimeIsTrue_evenWhenStrict() =
        runTest(UnconfinedTestDispatcher()) {
            // strict = true would normally throw; expectVirtualTime = true must take precedence
            checkNotUnderTestDispatcher(
                scope = backgroundScope,
                typeName = "Widget",
                substitute = "FakeWidget",
                strict = true,
                expectVirtualTime = true,
            )
        }

    @Test
    fun realTimeCheck_namesEverySource_underTestDispatcher() =
        runTest(UnconfinedTestDispatcher()) {
            val diagnostic = realTimeUnderTestDispatcherDiagnostic(
                scope = backgroundScope,
                typeName = "Widget",
                realTimeSources = listOf("clock is real.", "random is real."),
            )
            assertNotNull(diagnostic, "a real-time source under a TestDispatcher must be reported")
            assertAll(
                { assertTrue("Widget" in diagnostic, "names the type: $diagnostic") },
                { assertTrue("clock is real." in diagnostic, "names the first source: $diagnostic") },
                { assertTrue("random is real." in diagnostic, "names the second source: $diagnostic") },
                { assertTrue("expectVirtualTime" in diagnostic, "says the opt-out does not apply: $diagnostic") },
            )
        }

    @Test
    fun realTimeCheck_isSilent_whenNoSourceIsReal() =
        runTest(UnconfinedTestDispatcher()) {
            // strict = true: a false positive would throw here.
            checkNoRealTimeUnderTestDispatcher(
                scope = backgroundScope,
                typeName = "Widget",
                realTimeSources = emptyList(),
                strict = true,
            )
        }

    @Test
    fun realTimeCheck_throws_whenStrictAndASourceIsReal() =
        runTest(UnconfinedTestDispatcher()) {
            val ex = assertFailsWith<IllegalStateException> {
                checkNoRealTimeUnderTestDispatcher(
                    scope = backgroundScope,
                    typeName = "Widget",
                    realTimeSources = listOf("clock is real."),
                    strict = true,
                )
            }
            assertTrue("clock is real." in ex.message.orEmpty(), "names the source: ${ex.message}")
        }

    @Test
    fun realTimeCheck_isSilent_whenScopeUsesNonTestDispatcher() {
        // Same structural argument as guard_doesNothing_whenScopeUsesNonTestDispatcher: nothing is
        // launched in this scope. strict = true, so a false positive would throw.
        checkNoRealTimeUnderTestDispatcher(
            scope = CoroutineScope(Dispatchers.Unconfined),
            typeName = "Widget",
            realTimeSources = listOf("clock is real."),
            strict = true,
        )
    }

    @Test
    fun guard_doesNothing_whenScopeUsesNonTestDispatcher() {
        // Deliberately using a real dispatcher: this scope is a structural argument only — no
        // coroutines are launched in it, so there is no virtual-clock decoupling risk. The point
        // of this test is to confirm the guard does NOT fire when the dispatcher is not a TestDispatcher.
        // strict = true means if detection fired it would throw — a false-positive would be caught here.
        val realScope = CoroutineScope(Dispatchers.Unconfined)
        checkNotUnderTestDispatcher(
            scope = realScope,
            typeName = "Widget",
            substitute = "FakeWidget",
            strict = true,
            expectVirtualTime = false,
        )
    }
}
