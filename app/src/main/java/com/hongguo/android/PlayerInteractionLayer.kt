package com.hongguo.android

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Fingers moving apart turn the clean screen on, together off; null until the pinch is clear. */
internal fun pinchCleanScreen(scale: Float): Boolean? = when {
    scale >= 1.18f -> true
    scale <= .85f -> false
    else -> null
}

/** The phases of a sideways drag across the picture. */
internal enum class SeekDragPhase { START, MOVE, END, CANCEL }

/** A drag across the full width moves through the whole episode, or through this much of a longer one. */
internal const val DragSeekSpanMillis = 180_000L

/**
 * Where a sideways drag of [fraction] of the width (negative to the left) lands, from where the drag began; held a
 * second short of the end. Null without a known duration.
 */
internal fun dragSeekTarget(startMs: Long, durationMs: Long, fraction: Float): Long? {
    if (durationMs <= 0) return null
    val span = durationMs.coerceAtMost(DragSeekSpanMillis)
    return (startMs + (span * fraction.toDouble()).toLong()).coerceIn(0, (durationMs - 1_000).coerceAtLeast(0))
}

/**
 * A seek drag may begin only away from the top and bottom edges: a finger landing there is usually pulling the
 * notification shade or making the system home/back gesture (issue #3: pulling the shade moved the progress).
 */
internal fun seekDragMayStart(downY: Float, height: Float, topEdge: Float, bottomEdge: Float): Boolean =
    height > 0f && downY >= topEdge && downY <= height - bottomEdge

/** A clearly sideways movement (not a diagonal page swipe). */
internal fun isSidewaysDrag(dx: Float, dy: Float): Boolean = kotlin.math.abs(dx) >= 2f * kotlin.math.abs(dy)

/** Fingers this close together are one hand's grip on the phone, not a pinch. */
internal const val MinPinchSpanDp = 48f

/** A contact this close to the left or right edge is the palm or the hand holding a narrow-bezel phone. */
internal const val PalmEdgeDp = 8f

/** Whether a contact landing at [downX] counts towards a pinch, away from the side edges. */
internal fun countsForPinch(downX: Float, width: Float, palmEdgePx: Float): Boolean =
    width <= 0f || (downX >= palmEdgePx && downX <= width - palmEdgePx)

/**
 * Sits above the pager and sees every pointer first: once a second finger lands, the gesture belongs to the pinch, so
 * neither the page swipe nor the tap and hold below react, including to the finger left down after the other lifts.
 * A palm resting on the side edge, or two fingers landing almost together, is not a pinch: the single-finger swipe
 * underneath keeps working.
 */
internal fun Modifier.playerPinch(enabled: Boolean, onDecided: (Boolean) -> Unit): Modifier = pointerInput(enabled) {
    if (!enabled) return@pointerInput
    val palmEdge = PalmEdgeDp.dp.toPx()
    val minSpan = MinPinchSpanDp.dp.toPx()
    awaitEachGesture {
        var startSpan = 0f
        var decided = false
        val downAt = HashMap<androidx.compose.ui.input.pointer.PointerId, Float>()
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            event.changes.forEach { if (it.pressed && it.id !in downAt) downAt[it.id] = it.position.x }
            val pressed = event.changes.filter {
                it.pressed && countsForPinch(downAt[it.id] ?: it.position.x, size.width.toFloat(), palmEdge)
            }
            if (pressed.size >= 2) {
                val span = (pressed[0].position - pressed[1].position).getDistance()
                if (startSpan == 0f) { if (span >= minSpan) startSpan = span }
                else if (!decided) pinchCleanScreen(span / startSpan)?.let {
                    decided = true
                    onDecided(it)
                }
            }
            if (startSpan != 0f) event.changes.forEach { it.consume() }
        } while (event.changes.any { it.pressed })
    }
}

/**
 * Put below the player's buttons/seek bar. The seek/sideways handler comes before the tap detector in the modifier
 * chain, so its Final-pass consumption reaches the tap detector but not the pager above. A vertical drag cancels the tap detector before its
 * long-press timeout, so the surrounding VerticalPager still owns normal episode swipes.
 * enabled controls both touch and accessibility clicks; a paused player can keep this layer
 * enabled and decide whether to accept a hold in its callback without losing tap-to-resume.
 * Taps report where they landed as a fraction of the width. With [onDoubleTap] set, a single tap waits out the
 * double-tap timeout before it fires.
 * A deliberate sideways swipe seeks without first holding. Once a long press starts 2×, movement belongs to
 * that hold until release and cannot become a seek or a landscape adjustment.
 * With [landscapeGestures] the picture is split 25% : 50% : 25%: a vertical swipe in the left or right column follows
 * its setting (brightness/volume by default), in the middle column it changes episodes. With [pagerOwnsMiddle]
 * (portrait) the middle column is left to the surrounding episode pager, which slides the page with the finger: this
 * layer lets go of a vertical swipe there at once and never consumes it. The outer columns claim their swipe before
 * the pager can start; a side whose setting is off still pages.
 * A touch that lands in the top or bottom edge band is the system's (shade, control center, home gesture): its
 * vertical movement is consumed so the pager behind does not turn the episode, and nothing is adjusted.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerInteractionLayer(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onTap: (Float) -> Unit,
    onHoldSpeedChange: (Boolean) -> Unit,
    tapLabel: String = "播放或暂停",
    onDoubleTap: ((Float) -> Unit)? = null,
    /** The screen-reader click; a tap in the middle by default. */
    onAccessibilityClick: (() -> Unit)? = null,
    /** Named screen-reader actions for what only gestures do, such as skipping or the clean screen. */
    accessibilityActions: List<Pair<String, () -> Unit>> = emptyList(),
    onSeekDrag: ((SeekDragPhase, Float) -> Boolean)? = null,
    /** Non-null in landscape full screen: enables configurable left/right vertical and direct horizontal gestures. */
    landscapeGestures: PlayerGestureSettings? = null,
    onLandscapeVerticalDrag: ((LandscapeGestureKind, LandscapeDragPhase, Float) -> Boolean)? = null,
    /** Portrait: the middle column's vertical swipe belongs to the episode pager around this layer. */
    pagerOwnsMiddle: Boolean = false,
    /** A tap at a position, before [onTap]; returns true when it handled the tap (a control drawn under the finger). */
    onTapAt: ((Offset, IntSize) -> Boolean)? = null,
    /** Vertical speed (px/s, negative upward) of a vertical gesture, reported just before its END or CANCEL. */
    onVerticalVelocity: ((Float) -> Unit)? = null,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val haptics = LocalHapticFeedback.current
    val currentTap by rememberUpdatedState(onTap)
    val currentDoubleTap by rememberUpdatedState(onDoubleTap)
    val currentAccessibilityClick by rememberUpdatedState(onAccessibilityClick)
    val currentHoldChange by rememberUpdatedState(onHoldSpeedChange)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentSeekDrag by rememberUpdatedState(onSeekDrag)
    val currentLandscapeGestures by rememberUpdatedState(landscapeGestures)
    val currentLandscapeVerticalDrag by rememberUpdatedState(onLandscapeVerticalDrag)
    val currentTapAt by rememberUpdatedState(onTapAt)
    val currentVerticalVelocity by rememberUpdatedState(onVerticalVelocity)
    // Set once a touch has clearly moved: its release is then not a tap and its hold not a long press. Shared with the
    // tap detector below without consuming anything, so the pager around keeps seeing the movement untouched.
    val gestureMoved = remember { BooleanArray(1) }
    // A tap claimed by [onTapAt] on release; the detector's own onTap / onDoubleTap for it is skipped.
    val tapClaimedAt = remember { LongArray(1) }
    val hasLandscapeGestures = landscapeGestures != null
    val currentEdges by rememberUpdatedState(playerSystemEdges())
    val currentWindowFocused by rememberUpdatedState(LocalWindowInfo.current.isWindowFocused)
    var foreground by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var holding by remember { mutableStateOf(false) }

    fun releaseHold() {
        if (holding) {
            holding = false
            currentHoldChange(false)
        }
    }

    DisposableEffect(lifecycle, enabled) {
        if (!enabled || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) releaseHold()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> foreground = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    foreground = false
                    releaseHold()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            releaseHold()
        }
    }

    Box(modifier.fillMaxSize()
        .semantics {
            role = Role.Button
            if (!enabled || !foreground) disabled()
            if (accessibilityActions.isNotEmpty())
                customActions = accessibilityActions.map { (label, action) -> CustomAccessibilityAction(label) { action(); true } }
            onClick(label = tapLabel) {
                if (currentEnabled && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    currentAccessibilityClick?.invoke() ?: currentTap(.5f)
                    true
                } else false
            }
        }
        .pointerInput(enabled, foreground, lifecycle, onSeekDrag != null, hasLandscapeGestures, pagerOwnsMiddle) {
            if (!enabled || !foreground) return@pointerInput
            val draggable = onSeekDrag != null || hasLandscapeGestures
            var taken = false
            var dragged = 0f
            var activeLandscapeMode: LandscapeGestureKind? = null
            var landscapeDx = 0f
            var landscapeDy = 0f
            val velocity = VelocityTracker()
            // A fast swipe may go straight from its first move to release. Preview the distance
            // beyond the threshold immediately, using the same offset for subsequent moves.
            fun initialSeekDistance(dx: Float, slop: Float): Float {
                val distance = dx - dx.coerceIn(-slop, slop)
                currentSeekDrag?.invoke(SeekDragPhase.MOVE, distance / size.width.coerceAtLeast(1))
                return distance
            }
            fun finish(phase: SeekDragPhase) {
                if (taken) currentSeekDrag?.invoke(phase, dragged / size.width.coerceAtLeast(1))
                taken = false
                dragged = 0f
            }
            fun finishLandscape(commit: Boolean) {
                val mode = activeLandscapeMode ?: return
                activeLandscapeMode = null
                when (mode) {
                    LandscapeGestureKind.HORIZONTAL_SEEK -> {
                        val phase = if (commit) SeekDragPhase.END else SeekDragPhase.CANCEL
                        currentSeekDrag?.invoke(phase, landscapeDx / size.width.coerceAtLeast(1))
                    }
                    LandscapeGestureKind.BRIGHTNESS, LandscapeGestureKind.VOLUME, LandscapeGestureKind.EPISODE -> {
                        val phase = if (commit) LandscapeDragPhase.END else LandscapeDragPhase.CANCEL
                        currentVerticalVelocity?.invoke(runCatching { velocity.calculateVelocity().y }.getOrDefault(0f))
                        currentLandscapeVerticalDrag?.invoke(mode, phase, landscapeDy)
                    }
                }
                landscapeDx = 0f
                landscapeDy = 0f
            }
            try {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    gestureMoved[0] = false
                    velocity.resetTracking()
                    velocity.addPosition(down.uptimeMillis, down.position)
                    val slop = viewConfiguration.touchSlop
                    // The system's edge: keep the pager still, adjust nothing.
                    if (inSystemEdgeBand(down.position.y, size.height.toFloat(), currentEdges.top, currentEdges.bottom)) {
                        var guarding = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val moved = change.position - down.position
                            // Consumed from touch slop on, before the pager behind would start dragging.
                            if (!guarding && (kotlin.math.abs(moved.y) >= slop || kotlin.math.abs(moved.x) >= slop)) {
                                guarding = true
                                gestureMoved[0] = true
                            }
                            if (guarding) change.consume()
                        }
                        return@awaitEachGesture
                    }
                    if (!draggable) {
                        // No seek or column gestures: only keep a moving finger from counting as a tap or hold.
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val moved = change.position - down.position
                            if (kotlin.math.abs(moved.x) >= slop || kotlin.math.abs(moved.y) >= slop) {
                                gestureMoved[0] = true
                                break
                            }
                        }
                        return@awaitEachGesture
                    }
                    // Columns apply to this touch unless it starts in the middle while the pager owns that column.
                    val zoneGestures = hasLandscapeGestures &&
                        !(pagerOwnsMiddle && gestureZone(down.position.x, size.width.toFloat()) == GestureZone.MIDDLE)
                    val allowedToStart = if (zoneGestures) {
                        landscapeGestureMayStart(
                            down.position.x, down.position.y,
                            size.width.toFloat(), size.height.toFloat(),
                            currentEdges.left, currentEdges.right, currentEdges.top, currentEdges.bottom,
                        )
                    } else {
                        seekDragMayStart(down.position.y, size.height.toFloat(), currentEdges.top, currentEdges.bottom)
                    }
                    if (!allowedToStart) return@awaitEachGesture
                    // Leave room for a short sideways arc before a portrait episode swipe.
                    val seekSlop = maxOf(32.dp.toPx(), slop * 4f)
                    var landscapeDismissed = false
                    while (true) {
                        val event = awaitPointerEvent()
                        if (zoneGestures && event.changes.count { it.pressed } > 1) {
                            finishLandscape(commit = false)
                            finish(SeekDragPhase.CANCEL)
                            break
                        }
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        velocity.addPosition(change.uptimeMillis, change.position)
                        if (!change.pressed) {
                            // The shade or another window taking focus mid-drag means the finger was not seeking.
                            finishLandscape(commit = currentWindowFocused)
                            finish(if (currentWindowFocused) SeekDragPhase.END else SeekDragPhase.CANCEL)
                            break
                        }
                        // Long press owns the rest of this gesture, including sideways/vertical drift.
                        if (holding) continue
                        if (change.isConsumed) {
                            finishLandscape(commit = false)
                            finish(SeekDragPhase.CANCEL)
                            break
                        }
                        val currentMode = activeLandscapeMode
                        if (currentMode != null) {
                            val delta = change.positionChangeIgnoreConsumed()
                            change.consume()
                            when (currentMode) {
                                LandscapeGestureKind.HORIZONTAL_SEEK -> {
                                    landscapeDx += delta.x
                                    currentSeekDrag?.invoke(SeekDragPhase.MOVE, landscapeDx / size.width.coerceAtLeast(1))
                                }
                                LandscapeGestureKind.BRIGHTNESS, LandscapeGestureKind.VOLUME, LandscapeGestureKind.EPISODE -> {
                                    landscapeDy += delta.y
                                    currentLandscapeVerticalDrag?.invoke(currentMode, LandscapeDragPhase.MOVE, landscapeDy)
                                }
                            }
                            continue
                        }
                        if (taken) {
                            dragged += change.positionChangeIgnoreConsumed().x
                            change.consume()
                            currentSeekDrag?.invoke(SeekDragPhase.MOVE, dragged / size.width.coerceAtLeast(1))
                            continue
                        }
                        if (zoneGestures) {
                            if (landscapeDismissed) {
                                change.consume()
                                continue
                            }
                            val moved = change.position - down.position
                            // ">=": the pager starts dragging at exactly touch slop on its axis, and this layer sees each
                            // move first (Main pass runs child before parent), so consuming here keeps the pager still.
                            if (kotlin.math.abs(moved.x) >= slop || kotlin.math.abs(moved.y) >= slop) {
                                // Portrait keeps its sideways seek regardless of the full-screen horizontal setting.
                                val settings = currentLandscapeGestures?.let {
                                    if (pagerOwnsMiddle) it.copy(horizontal = LandscapeHorizontalGesture.SEEK) else it
                                }
                                val kind = if (settings != null) {
                                    resolveLandscapeGestureKind(down.position.x, size.width.toFloat(), moved.x, moved.y, settings)
                                } else null
                                // A side switched off in portrait leaves the swipe to the pager, untouched, as before.
                                if (kind == null && pagerOwnsMiddle) break
                                val canStart = currentWindowFocused && currentEnabled &&
                                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                                when (kind) {
                                    LandscapeGestureKind.HORIZONTAL_SEEK -> {
                                        if (canStart && currentSeekDrag?.invoke(SeekDragPhase.START, 0f) == true) {
                                            activeLandscapeMode = LandscapeGestureKind.HORIZONTAL_SEEK
                                            landscapeDx = initialSeekDistance(moved.x, slop)
                                            change.consume()
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        } else {
                                            landscapeDismissed = true
                                            change.consume()
                                        }
                                    }
                                    LandscapeGestureKind.BRIGHTNESS, LandscapeGestureKind.VOLUME, LandscapeGestureKind.EPISODE -> {
                                        if (canStart && currentLandscapeVerticalDrag?.invoke(kind, LandscapeDragPhase.START, 0f) == true) {
                                            activeLandscapeMode = kind
                                            gestureMoved[0] = true
                                            change.consume()
                                            if (kind == LandscapeGestureKind.EPISODE) {
                                                // The distance covered before the swipe was recognised counts towards it.
                                                landscapeDy = moved.y
                                            } else {
                                                // A quick swipe may end on its next event: apply what lies beyond the slop now.
                                                landscapeDy = moved.y - moved.y.coerceIn(-slop, slop)
                                                if (landscapeDy != 0f)
                                                    currentLandscapeVerticalDrag?.invoke(kind, LandscapeDragPhase.MOVE, landscapeDy)
                                            }
                                        } else {
                                            landscapeDismissed = true
                                            change.consume()
                                        }
                                    }
                                    null -> {
                                        landscapeDismissed = true
                                        change.consume()
                                    }
                                }
                            }
                            continue
                        }
                        val moved = change.position - down.position
                        // A vertical swipe belongs to the episode pager around this layer: let go of it at once, and
                        // never consume any of its movement, or the pager would stop tracking this touch.
                        if (kotlin.math.abs(moved.y) >= slop && kotlin.math.abs(moved.y) >= kotlin.math.abs(moved.x)) {
                            gestureMoved[0] = true
                            break
                        }
                        if (onSeekDrag == null) continue
                        val sideways = isSidewaysDrag(moved.x, moved.y)
                        if (kotlin.math.abs(moved.x) <= seekSlop || !sideways) {
                            // Clearly moving: no tap or hold on release, without consuming what the pager may still need.
                            if (kotlin.math.abs(moved.x) > slop) gestureMoved[0] = true
                            continue
                        }
                        gestureMoved[0] = true
                        taken = currentWindowFocused && currentEnabled &&
                            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            currentSeekDrag?.invoke(SeekDragPhase.START, 0f) == true
                        // Even a rejected swipe must cancel the tap detector.
                        change.consume()
                        if (!taken) break
                        dragged = initialSeekDistance(moved.x, seekSlop)
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                }
            } finally {
                finishLandscape(commit = false)
                finish(SeekDragPhase.CANCEL)
            }
        }
        .pointerInput(enabled, foreground, lifecycle, onDoubleTap != null) {
            if (!enabled || !foreground) return@pointerInput
            try {
                // A control drawn over the picture without its own touch handling (so a swipe starting on it still
                // reaches this layer) answers on release, without waiting out the double-tap timeout.
                fun claimedTap(): Boolean {
                    val claimed = tapClaimedAt[0] != 0L &&
                        android.os.SystemClock.uptimeMillis() - tapClaimedAt[0] <= TapClaimWindowMillis
                    tapClaimedAt[0] = 0L
                    return claimed
                }
                detectTapGestures(
                    onPress = { position ->
                        val pressedAt = android.os.SystemClock.uptimeMillis()
                        try {
                            val released = tryAwaitRelease()
                            if (released && !holding && !gestureMoved[0] && currentEnabled &&
                                android.os.SystemClock.uptimeMillis() - pressedAt < viewConfiguration.longPressTimeoutMillis &&
                                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                currentTapAt?.invoke(position, size) == true)
                                tapClaimedAt[0] = android.os.SystemClock.uptimeMillis()
                        } finally { releaseHold() }
                    },
                    onDoubleTap = if (onDoubleTap == null) null else { position ->
                        if (!claimedTap() && currentEnabled && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            !gestureMoved[0])
                            currentDoubleTap?.invoke(position.x / size.width.coerceAtLeast(1))
                    },
                    onTap = { position ->
                        if (!claimedTap() && currentEnabled && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            !gestureMoved[0])
                            currentTap(position.x / size.width.coerceAtLeast(1))
                    },
                    onLongPress = { position ->
                        if (currentEnabled && !gestureMoved[0] &&
                            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !holding) {
                            holding = true
                            // A short buzz confirms that holding switched to 2×.
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            currentHoldChange(true)
                        }
                    },
                )
            } finally {
                releaseHold()
            }
        })
}

/** The edge bands, in pixels, where the system's own edge gestures start. */
internal data class SeekEdges(val top: Float, val bottom: Float, val left: Float, val right: Float)

/** Long enough to cover the double-tap timeout and a second press after a tap claimed by a drawn control. */
private const val TapClaimWindowMillis = 1_000L

/**
 * The bands along the screen edges where the system's own gestures start (notification shade and control center at
 * the top, home and recents at the bottom, back at the sides), measured even while the bars are hidden. HyperOS can
 * hide the gesture handle, leaving no bottom inset: the minimums keep a band there anyway.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun playerSystemEdges(): SeekEdges {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val topInset = maxOf(WindowInsets.statusBarsIgnoringVisibility.getTop(density), WindowInsets.systemGestures.getTop(density),
        WindowInsets.displayCutout.getTop(density))
    val bottomInset = maxOf(WindowInsets.navigationBarsIgnoringVisibility.getBottom(density),
        WindowInsets.systemGestures.getBottom(density))
    val leftInset = WindowInsets.systemGestures.getLeft(density, layoutDirection)
    val rightInset = WindowInsets.systemGestures.getRight(density, layoutDirection)
    return with(density) {
        SeekEdges(
            top = maxOf(topInset + 16.dp.toPx(), 48.dp.toPx()),
            bottom = maxOf(bottomInset + 12.dp.toPx(), 40.dp.toPx()),
            left = maxOf(leftInset.toFloat(), 20.dp.toPx()),
            right = maxOf(rightInset.toFloat(), 20.dp.toPx()),
        )
    }
}
