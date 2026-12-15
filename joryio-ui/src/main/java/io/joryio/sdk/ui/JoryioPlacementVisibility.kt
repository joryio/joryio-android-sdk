package io.joryio.sdk.ui

import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.MainThread
import androidx.annotation.RestrictTo
import io.joryio.sdk.placements.Placement
import io.joryio.sdk.placements.PlacementItem

/**
 * Viewability for a placement item your app draws itself (from
 * `Joryio.getPlacements`): it calls `item.markDisplayed()` once at least half
 * of the view ([io.joryio.sdk.placements.PLACEMENT_VIEWABLE_FRACTION]) was on
 * screen for one second ([io.joryio.sdk.messaging.IN_APP_DISPLAY_DWELL_MS])
 * without a break, with the window focused - the rule [PlacementView] applies
 * to the items it draws, through the same code. The same name and rule on
 * every Joryio SDK (`JoryioPlacementVisibility` on iOS, React Native and
 * Unity, `trackPlacementVisibility` on the web).
 *
 * ```kotlin
 * JoryioPlacementVisibility.track(item, heroCard)          // a View
 * Modifier.joryioPlacementVisibility(item)                 // Compose (joryio-compose)
 * JoryioPlacementVisibility.track(placement, emptySpot)    // a held-out person's empty spot
 * ```
 *
 * It reports once per tracking: scrolling the view away before the second is
 * up starts the second again, and once it has reported it stops. It follows
 * the view's attach / detach by itself, so the return value may be ignored;
 * [cancel] stops it early (for example when a RecyclerView row is bound to
 * another item). Main thread only.
 */
class JoryioPlacementVisibility private constructor(
    private val host: View,
    fraction: () -> Double,
    onViewable: () -> Unit,
) {
    private val tracker = ViewabilityTracker(host)
    private var cancelled = false

    private val scrollListener = ViewTreeObserver.OnScrollChangedListener { check() }
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { check() }
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { check() }
    private var observing: ViewTreeObserver? = null

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = observe()
        override fun onViewDetachedFromWindow(v: View) {
            unobserve()
            // Off screen now: drops a running dwell (fraction is 0 while detached).
            tracker.check()
        }
    }

    init {
        tracker.add(fraction) { if (!cancelled) { onViewable(); stop() } }
        host.addOnAttachStateChangeListener(attachListener)
        if (host.isAttachedToWindow) observe()
    }

    /** Measure again now. Scroll, layout and focus changes call it by themselves. */
    @MainThread
    fun check() {
        if (!cancelled) tracker.check()
    }

    /** Stop measuring; nothing is reported after it. */
    @MainThread
    fun cancel() {
        cancelled = true
        stop()
    }

    private fun stop() {
        tracker.cancel()
        unobserve()
        host.removeOnAttachStateChangeListener(attachListener)
    }

    private fun observe() {
        if (cancelled || observing != null) return
        val vto = host.viewTreeObserver
        vto.addOnScrollChangedListener(scrollListener)
        vto.addOnGlobalLayoutListener(layoutListener)
        vto.addOnWindowFocusChangeListener(focusListener)
        observing = vto
        tracker.check()
    }

    private fun unobserve() {
        val vto = observing?.takeIf { it.isAlive } ?: host.viewTreeObserver
        vto.removeOnScrollChangedListener(scrollListener)
        vto.removeOnGlobalLayoutListener(layoutListener)
        vto.removeOnWindowFocusChangeListener(focusListener)
        observing = null
    }

    companion object {
        /** Track the view that shows [item]: `item.markDisplayed()` once it was viewable. */
        @JvmStatic
        @MainThread
        fun track(item: PlacementItem, view: View): JoryioPlacementVisibility =
            JoryioPlacementVisibility(view, { Viewability.fraction(view) }) { item.markDisplayed() }

        /** Track a held-out person's empty spot (`placement.isControl`): `placement.markDisplayed()` once it was viewable. */
        @JvmStatic
        @MainThread
        fun track(placement: Placement, view: View): JoryioPlacementVisibility =
            JoryioPlacementVisibility(view, { Viewability.fraction(view) }) { placement.markDisplayed() }

        /** The same rule for anything else: [onViewable] runs once, on the main thread (the React Native bridge uses it). */
        @JvmStatic
        @MainThread
        fun track(view: View, onViewable: () -> Unit): JoryioPlacementVisibility =
            JoryioPlacementVisibility(view, { Viewability.fraction(view) }, onViewable)

        /**
         * For joryio-compose: a node measured by its own [fraction], with
         * [host] (the ComposeView) for focus, timers and attach state.
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
        @JvmStatic
        fun trackMeasured(host: View, fraction: () -> Double, onViewable: () -> Unit): JoryioPlacementVisibility =
            JoryioPlacementVisibility(host, { if (host.isShown && host.isAttachedToWindow) fraction() else 0.0 }, onViewable)
    }
}
