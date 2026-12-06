package com.misura.phone.glyph

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The phone's light strips: one brightness per LED (0..4095), or null = all off. Only a debug build with the vendor SDK has one. */
fun interface GlyphOut { fun frame(levels: IntArray?) }

/** What Misura shows on the lights, frame by frame. Pure: time in, levels out. Laid out for the Nothing Phone (3a): C 0-19 (long), A 20-30, B 31-35. */
internal object GlyphFrames {
    const val LEDS = 36
    private val C = 0..19; private val A = 20..30; private val B = 31..35
    const val SWEEP_MS = 26 * 40L
    // ponytail: ring order guessed from the layout (C, then A, then B); flip a strip here if the lap jumps on the phone.
    private val RING = C.toList() + A.toList() + B.toList()
    private const val LAP_MS = 2_000L
    private const val TAIL = 6.0
    private const val BLINK_MS = 3_000L

    /** Working: a soft light with a tail runs round all three strips, one lap every [LAP_MS], never bright. */
    fun working(t: Long, max: Int): IntArray {
        val head = (t % LAP_MS).toDouble() / LAP_MS * RING.size
        val out = IntArray(LEDS)
        RING.forEachIndexed { k, led ->
            val behind = ((head - k) % RING.size + RING.size) % RING.size
            if (behind < TAIL) out[led] = (max * 0.4 * (1 - behind / TAIL)).toInt()
        }
        return out
    }

    /** Needs you: the middle strip blinks twice, every 3 s. */
    fun needs(t: Long, max: Int): IntArray {
        val p = t % BLINK_MS
        val on = p < 150 || p in 300 until 450
        return IntArray(LEDS) { if (on && it in A) max else 0 }
    }

    /** Done: a light runs up the long strip once with a fading tail; null once it is over. */
    fun sweep(t: Long, max: Int): IntArray? {
        if (t >= SWEEP_MS) return null
        val head = (t / 40).toInt()
        return IntArray(LEDS) { i -> if (i in C && i <= head && head - i < 6) max * (6 - (head - i)) / 6 else 0 }
    }
}

/**
 * Misura's states on the lights: needs you > a result just came (one sweep) > working. Mirrors the alert shade: "needs you" is whether one
 * of Misura's needs-you alerts is in the shade right now ([needsShowing], read again each second), so a swipe or Home clearing it ends it.
 * The loop runs only while something shows. [brightness] = the phone's own Glyph brightness, null when the owner switched Glyphs off.
 */
class Lights(
    private val out: GlyphOut, private val scope: CoroutineScope, private val clock: () -> Long,
    private val brightness: () -> Int?, private val needsShowing: () -> Boolean,
) {
    private val thinking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var sweepFrom: Long? = null
    @Volatile private var needsFrom: Long? = null
    private var loop: Job? = null

    /** A session started or stopped working. */
    fun working(sessionId: String, on: Boolean) { if (if (on) thinking.add(sessionId) else thinking.remove(sessionId)) wake() }

    /** A result alert was posted. */
    fun done() { sweepFrom = clock(); wake() }

    /** The shade changed: [needsPosted] = a new needs-you alert went up, so the blinking starts over. */
    fun nudge(needsPosted: Boolean = false) { if (needsPosted) needsFrom = clock(); wake() }

    @Synchronized private fun wake() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            var checked: Long? = null; var needs = false; var max: Int? = null
            while (isActive) {
                val now = clock()
                if (checked == null || now - checked >= CHECK_MS) { checked = now; needs = runCatching(needsShowing).getOrDefault(false)
                    needsFrom = if (needs) needsFrom ?: now else null; max = runCatching(brightness).getOrNull() }
                val sweep = sweepFrom?.let { GlyphFrames.sweep(now - it, max ?: 0) }.also { if (it == null) sweepFrom = null }
                val from = needsFrom
                val frame = when {
                    max == null -> null
                    sweep != null -> sweep
                    // ponytail: five minutes of blinking, then the alert alone asks; a new needs-you starts it again.
                    needs && from != null && now - from < NEEDS_MAX_MS -> GlyphFrames.needs(now - from, max)
                    thinking.isNotEmpty() -> GlyphFrames.working(now, max)
                    else -> null
                }
                runCatching { out.frame(frame) }
                if (frame == null) break
                delay(FRAME_MS)
            }
        }
    }

    companion object {
        const val FRAME_MS = 40L
        const val CHECK_MS = 1_000L
        const val NEEDS_MAX_MS = 5 * 60_000L
    }
}

/** The app's lights, when this build can drive any (debug with the vendor SDK on the phone). */
object Glyph {
    @Volatile var lights: Lights? = null
}
