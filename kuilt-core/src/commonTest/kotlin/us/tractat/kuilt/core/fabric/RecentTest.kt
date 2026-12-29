package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

class RecentTest {
    @Test
    fun theEntryWrittenLongestAgoFallsOut() {
        val recent = Recent<String, Int>(cap = 2)
        recent["ann"] = 1
        recent["bob"] = 2
        recent["ann"] = 3
        recent["eve"] = 4
        assertAll(
            { assertEquals(3, recent["ann"], "written again since") },
            { assertEquals(null, recent["bob"]) },
            { assertEquals(4, recent["eve"]) },
        )
    }
}
