package app.thebox.ui.sports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** (Owner request 2026-11-28) The power-play chip's room on the card row. The side rule and the drawing are in `HubScreenshotTest`. */
class HubPpTest {
    @Test
    fun theChipFitsOrTheNameGivesWayOrItIsDropped() {
        assertEquals("fits as is", 0f, HubPp.nameGive(freePx = 70f, chipPx = 63f, maxGivePx = 40f))
        assertEquals("the name column gives up the difference", 12f, HubPp.nameGive(freePx = 51f, chipPx = 63f, maxGivePx = 40f))
        assertEquals(40f, HubPp.nameGive(freePx = 23f, chipPx = 63f, maxGivePx = 40f))
        assertNull("more than the name may give: no chip", HubPp.nameGive(freePx = 22f, chipPx = 63f, maxGivePx = 40f))
    }
}
