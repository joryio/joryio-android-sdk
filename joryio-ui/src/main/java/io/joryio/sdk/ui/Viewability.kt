package io.joryio.sdk.ui

import android.graphics.Rect
import android.view.View
import io.joryio.sdk.messaging.IN_APP_DISPLAY_DWELL_MS
import io.joryio.sdk.placements.PLACEMENT_VIEWABLE_FRACTION

/**
 * The viewability rule of Joryio's inline views (PlacementView, CardFeedView):
 * at least [PLACEMENT_VIEWABLE_FRACTION] of a view on screen for
 * [IN_APP_DISPLAY_DWELL_MS] while the window has focus. One implementation, so
 * a placement and a card count a view the same way.
 */
internal object Viewability {
    /** Share of [v] on screen; a zero-size view (an empty spot) counts as 1 while it is on screen. */
    fun fraction(v: View): Double {
        if (!v.isShown || !v.isAttachedToWindow) return 0.0
        val r = Rect()
        if (v.width == 0 || v.height == 0) {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val frame = Rect()
            v.getWindowVisibleDisplayFrame(frame)
            return if (frame.contains(loc[0], loc[1]) || frame.contains(loc[0] + 1, loc[1])) 1.0 else 0.0
        }
        if (!v.getGlobalVisibleRect(r)) return 0.0
        return (r.width().toDouble() * r.height()) / (v.width.toDouble() * v.height)
    }
}

/**
 * Dwell timers: each target's callback runs once, after it has been viewable
 * (its fraction >= PLACEMENT_VIEWABLE_FRACTION, window focused) for
 * IN_APP_DISPLAY_DWELL_MS without a break. The host calls [check] on scroll /
 * layout / focus changes and [cancel] when it detaches. Timers run on [host]'s
 * handler; the secondary constructor is the one the views use, the primary one
 * lets a JVM test drive the clock.
 */
internal class ViewabilityTracker(
    private val focused: () -> Boolean,
    private val post: (Runnable, Long) -> Unit,
    private val unpost: (Runnable) -> Unit,
) {
    constructor(host: View) : this({ host.hasWindowFocus() }, { r, d -> host.postDelayed(r, d) }, { r -> host.removeCallbacks(r) })

    private class Tracker(val fraction: () -> Double, val onViewable: () -> Unit) {
        var timer: Runnable? = null
        var done = false
    }

    private val trackers = ArrayList<Tracker>()

    /** True once every target has reported (or none is left). */
    val finished: Boolean get() = trackers.all { it.done }

    fun add(target: View, onViewable: () -> Unit) = add({ Viewability.fraction(target) }, onViewable)

    /** A target measured by its own [fraction] (a Compose node). */
    fun add(fraction: () -> Double, onViewable: () -> Unit) {
        trackers.add(Tracker(fraction, onViewable))
    }

    fun cancel() {
        trackers.forEach { t -> t.timer?.let(unpost) }
        trackers.clear()
    }

    fun check() {
        val isFocused = focused()
        for (t in trackers.toList()) {
            if (t.done) continue
            val viewable = isFocused && t.fraction() >= PLACEMENT_VIEWABLE_FRACTION
            if (viewable && t.timer == null) {
                val r = Runnable {
                    t.timer = null
                    if (!t.done && focused() && t.fraction() >= PLACEMENT_VIEWABLE_FRACTION && t in trackers) {
                        t.done = true
                        t.onViewable()
                    }
                }
                t.timer = r
                post(r, IN_APP_DISPLAY_DWELL_MS)
            } else if (!viewable) {
                t.timer?.let(unpost)
                t.timer = null
            }
        }
    }
}
