package com.misura.phone.screen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.misura.phone.R
import kotlin.math.*

/** How strongly the texture shows on each kind of screen (design-system §12 Atmosphere). Home is 1. */
enum class Atmosphere(val strength: Float) {
    HOME(1f), HOME_QUIET(QUIET), LISTENING(1f), HIDDEN(0f), WORKING(.18f), CARD(.12f), READING(.18f),
    /** A task was opened but has not loaded yet: keep whatever shows now. */
    HOLD(-1f)
}
const val QUIET = .35f
/** Texture redraw interval: 15 fps. Fades run on their own animation clock and stay smooth. */
const val TEXTURE_FRAME_MS = 66L
/** How long Home's texture keeps moving after the last touch before it holds still. */
const val REST_AFTER_MS = 10_000L
/** Voice level smoothing: at 15 fps steps (~80 ms) each update moves about 63% of the way, so the grain follows speech without snapping. */
const val VOICE_SMOOTH_MS = 250f
/** Work shorter than this never brightens the texture, so it cannot flicker in and out. */
const val WORKING_DELAY_MS = 1_000L

/**
 * The fade curve for every texture change (design-system §12, no abrupt changes): an exponential settle, so a fade
 * starts gently, never overshoots and arrives exactly. Over a 300 ms fade one 33 ms frame moves at most ~30% of the way.
 */
val SettleEasing = Easing { t -> (1f - exp(-3f * t)) / (1f - exp(-3f)) }

/** One smoothing step for the voice level (it changes every frame, so it is smoothed rather than animated). */
fun settle(current: Float, target: Float, dtMs: Float, tauMs: Float): Float {
    if (dtMs <= 0f) return current
    val next = current + (target - current) * (1f - exp(-3f * dtMs / tauMs))
    return if (abs(target - next) < .002f) target else next
}

/** Fade time toward [target]: hiding for the request keyboard follows its 340 ms opening; everything else 300 ms. */
fun fadeMs(target: Float): Float = if (target == 0f) 340f else 300f

/** Decorative texture. Never owns touch, focus, microphone or app-sheet state. */
@Composable
fun HomeAtmosphere(listening: Boolean, level: () -> Float, quiet: Boolean, modifier: Modifier = Modifier) =
    HomeAtmosphere(listening, level, { if (quiet) QUIET else 1f }, modifier)

/** [target] is read only by the frame loop and the drawing, never by composition. */
@Composable
fun HomeAtmosphere(listening: Boolean, level: () -> Float, targetIn: () -> Float, modifier: Modifier = Modifier, touchedAt: () -> Long = { 0L }) {
    val context = LocalContext.current
    // Long-lived collectors and the frame loop always read the latest callback.
    val targetNow by rememberUpdatedState(targetIn)
    val target: () -> Float = { targetNow() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun motionEnabled() = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    var motion by remember { mutableStateOf(motionEnabled()) }
    var screenOn by remember { mutableStateOf(context.getSystemService(PowerManager::class.java).isInteractive) }
    var time by remember { mutableFloatStateOf(0f) }
    val shown = remember { Animatable(target().coerceAtLeast(0f)) }
    // The brightest the texture is during the current fade (its end once settled): sets which glyphs are too faint to draw.
    val cut = remember { mutableFloatStateOf(target().coerceAtLeast(0f)) }
    val blend = remember { Animatable(if (listening) 1f else 0f) }
    val voice = remember { mutableFloatStateOf(0f) }
    val listeningNow by rememberUpdatedState(listening)
    // Each change is its own finite fade that continues from the current value, so a reversal never jumps.
    LaunchedEffect(shown) {
        snapshotFlow { target().coerceAtLeast(0f) }.collectLatest { goal ->
            cut.floatValue = maxOf(shown.value, goal)
            if (motion) shown.animateTo(goal, tween(fadeMs(goal).toInt(), easing = SettleEasing)) else shown.snapTo(goal)
            if (goal > 0f) cut.floatValue = goal
        }
    }
    LaunchedEffect(listening, motion) {
        val goal = if (listening) 1f else 0f
        if (motion) blend.animateTo(goal, tween(300, easing = SettleEasing)) else blend.snapTo(goal)
    }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { motion = motionEnabled() }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { screenOn = intent.action == Intent.ACTION_SCREEN_ON }
        }
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        context.registerReceiver(receiver, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }, Context.RECEIVER_NOT_EXPORTED)
        onDispose { context.contentResolver.unregisterContentObserver(observer); context.unregisterReceiver(receiver) }
    }
    LaunchedEffect(lifecycle, motion, screenOn) {
        if (motion && screenOn) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var previous = 0L
            val since = android.os.SystemClock.uptimeMillis()
            while (true) {
                // At rest (owner, 3 Dec): REST_AFTER_MS after the last touch or coming to the front, while not listening or fading,
                // the texture holds still and draws nothing until a touch, listening or a new target (idle Home was 37% CPU moving).
                val quietFor = android.os.SystemClock.uptimeMillis() - maxOf(since, touchedAt())
                if (!listeningNow && quietFor > REST_AFTER_MS && shown.value == target().coerceAtLeast(0f) && blend.value == 0f && voice.floatValue == 0f) {
                    val touch = touchedAt(); val goal = target()
                    snapshotFlow { Triple(touchedAt(), listeningNow, target()) }.first { (t, l, g) -> t != touch || l || g != goal }
                    previous = 0L
                    continue
                }
                // Settled out of sight (typing, full app list, also while listening there): no frames until it should show again.
                if (shown.value == 0f && target() <= 0f) {
                    snapshotFlow { target() }.first { it > 0f }
                    previous = 0L
                }
                withInfiniteAnimationFrameNanos { frame ->
                    if (previous == 0L) previous = frame
                    val dt = ((frame - previous) / 1_000_000f).coerceAtMost(200f)
                    time += dt / 1000f
                    voice.floatValue = settle(voice.floatValue, if (listeningNow) level().coerceIn(0f, 1f) else 0f, dt, VOICE_SMOOTH_MS)
                    previous = frame
                }
                // Sleep between redraws instead of waking every display frame: the texture moves slowly, 15 fps is enough
                // (owner, 21 Nov) and roughly halves its main-thread cost versus 30 fps.
                delay(TEXTURE_FRAME_MS)
            }
        }
    }
    val paint = remember(context) { Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = ResourcesCompat.getFont(context, R.font.ibm_plex_mono_medium)
        textAlign = Paint.Align.CENTER
    } }
    // Its own offscreen layer, kept as one image: every frame of another animation on Home (the your-go ring) would otherwise replay
    // all these glyphs on the GPU, so a resting texture still cost most of an idle Home (phone profile, 3 Dec).
    val showing by remember { derivedStateOf { (if (motion) shown.value else target().coerceAtLeast(0f)) >= .005f } }
    // The fade is this layer's alpha, not each glyph's: glyph alpha is linear in strength, so the picture is the same, and a fade
    // (the app sheet opening fades the texture to quiet, then off) no longer replays every glyph on every display frame (phone
    // trace 6 Dec, sheet opening and closing: frames over 8.3 ms about a quarter fewer).
    Canvas(modifier.clearAndSetSemantics {}.graphicsLayer {
        compositingStrategy = CompositingStrategy.Offscreen
        alpha = (if (motion) shown.value else target().coerceAtLeast(0f)).coerceIn(0f, 1f)
    }.drawWithCache {
        paint.textSize = 9.dp.toPx()
        // Nothing look (§13): the same field drawn as a dot-matrix display. Square grid, each cell's strength picks a dot size
        // instead of a character, no wobble, white with red only in the densest cells.
        val dots = com.misura.phone.cards.Looks.nothing
        val cell = 8.dp.toPx()
        val line = if (dots) cell else 10.dp.toPx()
        val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        val columns = ceil(size.width / cell).toInt()
        val rows = ceil(size.height / line).toInt()
        // Cache spatial phases, not frame state; only this drawing leaf observes time and voice amplitude.
        val grain = FloatArray(columns * rows) { i -> ((sin(i * 127.1) * 43758.5453) % 1.0 + 1.0).rem(1.0).toFloat() }
        val chars = " .:+*ox#%@".map(Char::toString)
        // Each glyph drawn once into an alpha-only strip (3 Dec): an ALPHA_8 bitmap draws in the paint's colour, so each cell stamps
        // its glyph with its own colour and alpha instead of laying out text every frame. Centred like Paint.Align.CENTER, on the baseline.
        val fm = paint.fontMetrics
        val slot = ceil(chars.maxOf { paint.measureText(it) } + 2f).toInt()
        val glyphH = ceil(fm.descent - fm.ascent + 2f).toInt()
        val atlas = android.graphics.Bitmap.createBitmap(slot * chars.size, glyphH, android.graphics.Bitmap.Config.ALPHA_8)
        android.graphics.Canvas(atlas).let { c -> chars.forEachIndexed { k, ch -> c.drawText(ch, k * slot + slot / 2f, 1f - fm.ascent, paint) } }
        val src = android.graphics.Rect(); val dst = android.graphics.RectF()
        val stamp = Paint(Paint.FILTER_BITMAP_FLAG)
        // Everything that depends only on where a cell is, worked out once per size, not per frame (3 Dec: per-frame math for ~30k
        // cells was most of Misura's idle CPU on Home). Same numbers as before; [field0] is the field without a voice.
        val n = columns * rows
        val nxA = FloatArray(n); val nyA = FloatArray(n); val dxA = FloatArray(n); val field0 = FloatArray(n)
        val gentleA = FloatArray(n); val topA = FloatArray(n); val edgeA = FloatArray(n); val wobble = FloatArray(n)
        for (row in 0 until rows) for (col in 0 until columns) {
            val i = row * columns + col
            val nx = col * cell / size.width * 600f; val ny = row * line / size.height * 1280f
            val dx = (nx - 300f) / 430f; val dy = (ny - 1140f) / 520f
            nxA[i] = nx; nyA[i] = ny; dxA[i] = nx - 300f
            field0[i] = exp(-1.45f * (dx * dx + dy * dy))
            gentleA[i] = .5f + sin(ny * .033f + sin(nx * .013f) * 1.4f) * .45f
            topA[i] = ((ny - 360f) / 270f).coerceIn(0f, 1f)
            edgeA[i] = ((1280f - ny) / 65f).coerceIn(0f, 1f).let { e -> e * e * (3f - 2f * e) }
            wobble[i] = sin(nx / 75f + ny / 85f)
        }
        // Cells that can never show without the voice: texture is at most ~1.1, so normal <= 1.09 * field * top; under .065 the
        // glyph is skipped anyway, and with no edge its alpha is 0. Listening or speech walks every cell as before.
        val quietCells = (0 until n).filter { field0[it] * topA[it] * 1.09f >= .065f && edgeA[it] > 0f }.toIntArray()
        val allCells = IntArray(n) { it }
        onDrawBehind {
            val t = if (motion) time else 0f
            // Strength (the fade) is the layer's alpha. Read here only: whether anything shows, and [cut] (changes in steps), which
            // sets the faint-glyph cut as before.
            val goal = if (motion) cut.floatValue else target().coerceAtLeast(0f)
            val mix = if (motion) blend.value else 0f
            val speech = if (motion) voice.floatValue else 0f
            if (!showing) return@onDrawBehind
            drawIntoCanvas { canvas ->
                for (i in if (mix <= .001f && speech == 0f) quietCells else allCells) {
                    val x = (i % columns) * cell
                    val y = (i / columns) * line
                    val nx = nxA[i]
                    val ny = nyA[i]
                    val g = grain[i]
                    val phase = g * (2f * PI.toFloat())
                    val dx = dxA[i] / (430f * (1f + speech * .2f))
                    val dy = (ny - 1140f) / 520f
                    val field = if (speech == 0f) field0[i] else exp(-1.45f * (dx * dx + dy * dy))
                    val gentle = gentleA[i]
                    val local = .5f + .5f * sin(t * (.55f + g * .35f) + phase + wobble[i])
                    val texture = local * .4f + gentle * .45f + g * .15f + sin(t * (.65f + g * .3f) + phase) * .12f
                    val top = topA[i]
                    val normal = (.1f + texture * .9f) * field * top
                    // Listening has no line or shape: the voice brightens and stirs the same grain in the open area above
                    // the headline, and the texture behind the Listening label and field stays faint.
                    val heard = if (mix > .001f) {
                        val area = exp(-((ny - 820f) / 210f).pow(2)) * exp(-dx * dx * .8f)
                        val stir = .5f + .5f * sin(t * (1.2f + g * 1.4f) * (1f + speech * 1.5f) + phase * 3f + sin(nx / 41f - ny / 53f) * 2f)
                        normal * .3f + area * (stir * .55f + g * .45f) * (.1f + speech * .5f)
                    } else normal
                    val density = (normal + (heard - normal) * mix).coerceIn(0f, 1f)
                    if (density < .065f) continue
                    val alpha = min(.78f, density * .88f) * edgeA[i]
                    // Under 2% opacity a glyph is invisible on the dark screen: skip it, so quiet screens draw far fewer glyphs.
                    if (alpha * goal < .02f) continue
                    val k = (density * chars.size).toInt().coerceIn(1, chars.lastIndex)
                    if (dots) {
                        if (k == chars.lastIndex) dot.setARGB((alpha * 255).toInt(), 215, 25, 33)
                        else dot.setARGB((alpha * .55f * 255).toInt(), 255, 255, 255)
                        canvas.nativeCanvas.drawCircle(x + cell / 2f, y + cell / 2f, cell * (.10f + .034f * k), dot)
                        continue
                    }
                    stamp.setARGB((alpha * 255).toInt(), (219 + density * 30).toInt(), (86 + density * 35).toInt(), (36 + density * 12).toInt())
                    val left = x + sin(t * .55f + phase) - slot / 2f
                    val glyphTop = y + cos(t * .47f + phase) + fm.ascent - 1f
                    src.set(k * slot, 0, (k + 1) * slot, glyphH)
                    dst.set(left, glyphTop, left + slot, glyphTop + glyphH)
                    canvas.nativeCanvas.drawBitmap(atlas, src, dst, stamp)
                }
            }
        }
    }) {}
}
