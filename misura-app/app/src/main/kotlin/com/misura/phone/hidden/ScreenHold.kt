package com.misura.phone.hidden

import android.content.Context
import android.os.PowerManager

/**
 * A hidden display sleeps with the phone's own screen (it shares its power group), so an app on it stops behind a dark screen. While a voice
 * conversation is on, the hand's work lights the screen, dim and still locked, and lets it go dark again afterwards. Never unlocks anything.
 */
internal object ScreenHold {
    /** Set by tests; otherwise a voice conversation. */
    @Volatile var wanted: () -> Boolean = { com.misura.phone.voice.live.VoiceWork.running }
    /** A hand run's budget and grace; a screen parked longer must not keep the phone lit. */
    private const val MAX_MS = 180_000L
    private var lock: PowerManager.WakeLock? = null

    /** [wake] presses the wake key through the shell: an app may not turn the screen on by itself. */
    @Suppress("DEPRECATION") // the only lock that keeps a screen on without a window of ours in front
    @Synchronized fun opened(ctx: Context, wake: () -> Unit) {
        if (!wanted()) return
        val power = ctx.getSystemService(PowerManager::class.java)
        if (!power.isInteractive) wake()
        val l = lock ?: power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "misura:hand").apply { setReferenceCounted(false) }.also { lock = it }
        l.acquire(MAX_MS)
    }

    internal val held @Synchronized get() = lock?.isHeld == true

    @Synchronized fun closed() { lock?.let { if (it.isHeld) it.release() } }
}
