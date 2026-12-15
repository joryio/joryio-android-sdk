package io.joryio.sdk.ui

import io.joryio.sdk.messaging.IN_APP_DISPLAY_DWELL_MS
import io.joryio.sdk.placements.PLACEMENT_VIEWABLE_FRACTION
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * D500: the viewability rule behind JoryioPlacementVisibility (and
 * PlacementView, CardFeedView): at least half on screen for one second
 * without a break, with the window focused, reported once - driven here with
 * a fake clock in place of the host view's handler.
 */
class PlacementVisibilityTest {
    private var now = 0L
    private val due = mutableListOf<Pair<Long, Runnable>>()
    private var focused = true
    private var fraction = 0.0
    private var reports = 0

    private val tracker = ViewabilityTracker(
        focused = { focused },
        post = { r, delay -> due.add(now + delay to r) },
        unpost = { r -> due.removeAll { it.second === r } },
    ).also { it.add({ fraction }) { reports++ } }

    /** Move the clock, running what falls due. */
    private fun advance(ms: Long) {
        val until = now + ms
        while (true) {
            val next = due.filter { it.first <= until }.minByOrNull { it.first } ?: break
            due.remove(next)
            now = next.first
            next.second.run()
        }
        now = until
    }

    private fun show(f: Double) {
        fraction = f
        tracker.check()
    }

    @Test
    fun `half on screen for one second reports once`() {
        show(PLACEMENT_VIEWABLE_FRACTION)
        advance(IN_APP_DISPLAY_DWELL_MS - 1)
        assertEquals(0, reports)
        advance(1)
        assertEquals(1, reports)
    }

    @Test
    fun `scrolled away before the second reports nothing, and the dwell starts again`() {
        show(0.6)
        advance(IN_APP_DISPLAY_DWELL_MS - 100)
        show(0.49)
        advance(IN_APP_DISPLAY_DWELL_MS * 2)
        assertEquals(0, reports)
        show(1.0)
        advance(IN_APP_DISPLAY_DWELL_MS - 1)
        assertEquals(0, reports)
        advance(1)
        assertEquals(1, reports)
    }

    @Test
    fun `viewable twice reports once`() {
        show(1.0)
        advance(IN_APP_DISPLAY_DWELL_MS)
        show(0.0)
        show(1.0)
        advance(IN_APP_DISPLAY_DWELL_MS * 3)
        assertEquals(1, reports)
        assertEquals(true, tracker.finished)
    }

    @Test
    fun `without window focus or after cancel nothing is reported`() {
        focused = false
        show(1.0)
        advance(IN_APP_DISPLAY_DWELL_MS * 2)
        assertEquals(0, reports)
        focused = true
        show(1.0)
        tracker.cancel()
        advance(IN_APP_DISPLAY_DWELL_MS * 2)
        assertEquals(0, reports)
    }
}
