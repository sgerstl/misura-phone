package com.misura.phone.screen

import android.animation.ValueAnimator
import android.content.Context
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.misura.phone.store.Pins
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs

/** Keyboard height above the navigation bar: what keyboard padding takes off the Home column. */
internal fun androidx.compose.ui.unit.Density.imeShift(ime: androidx.compose.foundation.layout.WindowInsets, nav: androidx.compose.foundation.layout.WindowInsets) =
    (ime.getBottom(this) - nav.getBottom(this)).coerceAtLeast(0)

/**
 * Keyboard padding for the Home column, except while the app sheet moves or the keyboard moves for it: then the column keeps
 * its height and slides up by the keyboard as a layer, and takes the padding back once the keyboard is still (one layout per
 * move). Padding re-measured all of Home on every keyboard frame (phone trace 4 Dec: 11-25 ms per frame, opening at
 * 35-50 fps). At rest the layout is exactly the padded one; while sliding the column covers more, never less.
 */
@Composable
fun Modifier.sheetImePadding(state: AppSheetState): Modifier {
    val ime = androidx.compose.foundation.layout.WindowInsets.ime
    val nav = androidx.compose.foundation.layout.WindowInsets.navigationBars
    val density = androidx.compose.ui.platform.LocalDensity.current
    // A keyboard move the sheet started keeps the slide until the keyboard has been still for a moment; Home's own typing
    // dock (sheet closed and still) never slides.
    androidx.compose.runtime.LaunchedEffect(state) {
        snapshotFlow { ime.getBottom(density) }.collectLatest {
            if (!state.moving && !state.searching && state.progress.value == 0f && !state.imeMoving) return@collectLatest
            state.imeMoving = true
            kotlinx.coroutines.delay(150)
            state.imeMoving = false
        }
    }
    androidx.compose.runtime.SideEffect { state.slide = { if (state.slid) imeShift(ime, nav).toFloat() else 0f } }
    return layout { measurable, constraints ->
        val pad = if (state.slid) 0 else imeShift(ime, nav)
        val placeable = measurable.measure(constraints.copy(minHeight = (constraints.minHeight - pad).coerceAtLeast(0),
            maxHeight = if (constraints.hasBoundedHeight) (constraints.maxHeight - pad).coerceAtLeast(0) else constraints.maxHeight))
        layout(placeable.width, placeable.height + pad) {
            placeable.placeWithLayer(0, 0) { state.applied = state.slide(this); translationY = -state.applied }
        }
    }
}

internal fun sheetRowAlpha(progress: Float, thumbY: Float, centerY: Float, edgePx: Float, lit: Float): Float {
    val sheet = ((progress - .12f) / (.55f - .12f)).coerceIn(0f, 1f)
    val light = ((thumbY - centerY) / edgePx + 1f).coerceIn(0f, 1f)
    return sheet * (light + (1f - light) * lit.coerceIn(0f, 1f))
}

class AppSheetState internal constructor(context: Context, private val scope: CoroutineScope, view: View, clearFocus: () -> Unit) {
    val progress = Animatable(0f)
    internal var thumbY by mutableFloatStateOf(Float.POSITIVE_INFINITY); private set
    internal val lit = Animatable(0f)
    val list = LazyListState()
    val fieldFocus = FocusRequester()
    internal val keyboard = SheetKeyboard(view, scope, progress, { fieldFocus.requestFocus() }, clearFocus)
    val engaged get() = keyboard.engaged
    val store = Pins(context)
    var searching by mutableStateOf(false); private set
    var closing = false; private set
    // State: the Home column switches between keyboard padding and a keyboard slide on it (layout phase only, no recomposition).
    var moving by mutableStateOf(false); private set
    /** How far the Home column is slid up right now. Window positions read while it slides include it; take it out so every
     *  position the sheet keeps (mask, list bounds, thumb, row light) is in the same unslid frame. */
    internal var slide: androidx.compose.ui.unit.Density.() -> Float = { 0f }
    /** The slide the Home layer actually has. Positions read from layout coordinates add this back, not a fresh [slide]:
     *  the keyboard inset moves between frames and no relayout corrects a position read one frame off (6 Dec: mask 22 px high). */
    internal var applied by mutableFloatStateOf(0f)  // state: the sheet mask redraws when it changes
    /** The keyboard is moving for the sheet (it runs on after the sheet settles: phone trace 6 Dec, sliding only while the
     *  sheet moved saved nothing). */
    internal var imeMoving by mutableStateOf(false)
    internal val slid get() = moving || imeMoving
    var typed by mutableStateOf("")
    var pins by mutableStateOf<List<SheetEntry>>(emptyList()); private set
    var counts by mutableStateOf<Map<String, Int>>(emptyMap()); private set
    var menuOpen by mutableStateOf(false)
    internal var listBounds: Rect? = null
    internal var gestureOffset = Offset.Zero
    private var settling: Job? = null

    fun showKeyboard() = keyboard.show()
    fun hideKeyboard() = keyboard.hide()
    fun close() { keyboard.hide(); settle(false) }

    suspend fun refreshStored() {
        val stored = withContext(Dispatchers.IO) { store.entries() to store.launchCounts() }
        pins = stored.first; counts = stored.second
    }

    fun togglePin(entry: SheetEntry) {
        scope.launch {
            pins = withContext(Dispatchers.IO) { store.toggle(entry); store.entries() }
            list.scrollToItem(0)
        }
    }

    fun beginDrag() {
        settling?.cancel()
        if (searching) keyboard.hide() else keyboard.beginOpen()
        closing = false; moving = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) { lit.snapTo(0f) }
    }

    fun dragTo(value: Float, openingThumbY: Float) {
        thumbY = openingThumbY
        scope.launch(start = CoroutineStart.UNDISPATCHED) { progress.snapTo(value) }
    }

    fun settle(open: Boolean, velocity: Float = 0f) {
        settling?.cancel()
        menuOpen = false
        closing = !open; moving = true
        // Field, list interaction and Back handling switch only after the finger lifts.
        if (open) searching = true
        else thumbY = Float.POSITIVE_INFINITY
        keyboard.release(open)
        settling = scope.launch {
            if (ValueAnimator.areAnimatorsEnabled()) {
                coroutineScope {
                    if (open && thumbY.isFinite()) launch {
                        lit.animateTo(1f, spring(dampingRatio = 1f, stiffness = 700f, visibilityThreshold = .001f))
                    }
                    progress.animateTo(if (open) 1f else 0f,
                        spring(dampingRatio = 1f, stiffness = 700f, visibilityThreshold = .001f), velocity)
                }
            } else progress.snapTo(if (open) 1f else 0f)
            thumbY = Float.POSITIVE_INFINITY
            lit.snapTo(0f)
            keyboard.settled(open)
            moving = false
            if (!open) { searching = false; closing = false; typed = ""; listBounds = null; list.scrollToItem(0) }
        }
    }
}

@Composable
fun rememberAppSheetState(): AppSheetState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val focus = LocalFocusManager.current
    val state = remember(context, scope, view, focus) { AppSheetState(context, scope, view) { focus.clearFocus() } }
    LaunchedEffect(state) { snapshotFlow { state.progress.value }.collect { state.keyboard.follow(it) } }
    DisposableEffect(state) { onDispose { state.keyboard.hide() } }
    return state
}

/** Observe before children; take only a downward drag, leaving taps, holds and list scrolling alone. */
fun Modifier.appSheetGesture(state: AppSheetState, enabled: Boolean): Modifier = pointerInput(state, enabled) {
    if (!enabled) return@pointerInput
    val travel = 260.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (state.menuOpen) return@awaitEachGesture
        val wasOpen = state.searching
        // Reverse layout: downward drags advance the list, even from index 0.
        if (wasOpen && state.listBounds?.contains(down.position + state.gestureOffset) == true && state.list.canScrollForward) return@awaitEachGesture
        val start = state.progress.value
        val direction = if (wasOpen) -1f else 1f
        // Own release speed: distance over the last ~80 ms of samples. The platform tracker reads a finger as stopped when two
        // samples are over 40 ms apart, so a short fast flick (a few sparse samples) measured 0 and fell back closed (phone, 4 Dec).
        // Finger height on screen: Home (and this detector) slides with the keyboard while the sheet is out, so local y alone
        // would count keyboard motion as finger motion (Codex review 6 Dec).
        fun fingerY(change: androidx.compose.ui.input.pointer.PointerInputChange) = change.position.y - state.applied
        val downY = fingerY(down)
        val samples = ArrayDeque<Pair<Long, Float>>().apply { add(down.uptimeMillis to downY) }
        // Invert the rubber band when catching an interrupted settle outside the range.
        val dragStart = when {
            start < 0f -> start / .25f
            start > 1f -> 1f + (start - 1f) / .25f
            else -> start
        }
        var draggedProgress = start
        var dragging = false
        var released = false
        var lastMove = down.uptimeMillis
        var lastTime = down.uptimeMillis
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (state.menuOpen) break
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                samples.addLast(change.uptimeMillis to fingerY(change))
                while (samples.size > 2 && change.uptimeMillis - samples[1].first >= 80) samples.removeFirst()
                lastTime = change.uptimeMillis
                if (event.changes.count { it.pressed } > 1) break
                if (!change.pressed) { released = true; if (dragging) change.consume(); break }
                val delta = Offset(change.position.x - down.position.x, fingerY(change) - downY)
                if (!dragging) {
                    if ((abs(delta.x) > viewConfiguration.touchSlop && abs(delta.x) >= abs(delta.y)) || delta.y < -viewConfiguration.touchSlop) break
                    if (delta.y <= viewConfiguration.touchSlop) continue
                    state.beginDrag()
                    dragging = true
                }
                if (change.position != change.previousPosition) lastMove = change.uptimeMillis
                change.consume()
                draggedProgress = sheetDragProgress(dragStart + direction * delta.y / travel)
                state.dragTo(draggedProgress,
                    if (wasOpen) Float.POSITIVE_INFINITY else fingerY(change) + state.gestureOffset.y)
            }
        } finally {
            if (dragging) {
                val (t0, y0) = samples.first(); val (t1, y1) = samples.last()
                val velocity = if (released && lastTime - lastMove <= 100 && t1 > t0) direction * (y1 - y0) * 1000f / (t1 - t0) / travel else 0f
                val target = if (!released) wasOpen else if (abs(velocity) > 1.5f) velocity > 0f else draggedProgress > .5f
                val resistance = if (draggedProgress < 0f || draggedProgress > 1f) .25f else 1f
                state.settle(target, velocity * resistance)
            }
        }
    }
}
