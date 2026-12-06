package io.joryio.sdk.compose

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalView
import io.joryio.sdk.placements.Placement
import io.joryio.sdk.placements.PlacementItem
import io.joryio.sdk.ui.JoryioPlacementVisibility

/**
 * Viewability for a placement item a Compose screen draws itself (from
 * `Joryio.getPlacements`): `item.markDisplayed()` once at least half of this
 * node was on screen for one second, with the window focused -
 * [JoryioPlacementVisibility], the rule PlacementView and JoryioPlacement
 * apply, with the node's own bounds (clipped by its parents, so a LazyColumn
 * scrolling it away counts).
 *
 * ```kotlin
 * HeroCard(item, Modifier.joryioPlacementVisibility(item))
 * ```
 *
 * Once per item: a new item in the same place is tracked from zero.
 */
fun Modifier.joryioPlacementVisibility(item: PlacementItem): Modifier = visibility(item) { item.markDisplayed() }

/** For a held-out person's empty spot (`placement.isControl`): `placement.markDisplayed()` once it was on screen for one second. */
fun Modifier.joryioPlacementVisibility(placement: Placement): Modifier = visibility(placement) { placement.markDisplayed() }

private fun Modifier.visibility(key: Any, onViewable: () -> Unit): Modifier = composed {
    val host = LocalView.current
    // The last measured share; read by the shared rule on every check.
    val measured = remember(key) { DoubleArray(1) }
    val tracking = remember(key, host) { JoryioPlacementVisibility.trackMeasured(host, { measured[0] }, onViewable) }
    DisposableEffect(tracking) { onDispose { tracking.cancel() } }
    onGloballyPositioned { coords ->
        measured[0] = visibleFraction(coords)
        tracking.check()
    }
}

/** Share of the node inside the window (its bounds clipped by every parent); a zero-size node counts as 1 while inside the window. */
internal fun visibleFraction(coords: LayoutCoordinates): Double {
    if (!coords.isAttached) return 0.0
    val w = coords.size.width.toDouble()
    val h = coords.size.height.toDouble()
    if (w <= 0 || h <= 0) {
        // An empty spot: viewable while its position is inside the window.
        val p = coords.positionInWindow()
        val root = coords.findRootCoordinates().size
        return if (p.x >= 0 && p.y >= 0 && p.x <= root.width && p.y <= root.height) 1.0 else 0.0
    }
    val r = coords.boundsInWindow()
    if (r.isEmpty) return 0.0
    return (r.width.toDouble() * r.height.toDouble()) / (w * h)
}
