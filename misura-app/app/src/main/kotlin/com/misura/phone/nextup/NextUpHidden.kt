package com.misura.phone.nextup

import android.content.Context

/**
 * The events the owner swiped off the next-up tile, as `"$eventId:$begin"` (a repeating event is hidden one occurrence at a time).
 * Entries whose event began more than two days ago are dropped on every write, so the set never grows.
 */
class NextUpHidden(ctx: Context) {
    private val prefs = ctx.applicationContext.getSharedPreferences("next-up-hidden", Context.MODE_PRIVATE)

    fun all(): Set<String> = synchronized(LOCK) { prefs.getStringSet(KEY, null)?.toSet().orEmpty() }

    fun hide(eventId: Long, begin: Long, now: Long = System.currentTimeMillis()) = synchronized(LOCK) {
        val kept = all().filter { (it.substringAfter(':').toLongOrNull() ?: 0L) >= now - KEEP_MS } + key(eventId, begin)
        prefs.edit().putStringSet(KEY, kept.toSet()).commit()
        Unit
    }

    companion object {
        fun key(eventId: Long, begin: Long) = "$eventId:$begin"
        private const val KEY = "hidden"
        private const val KEEP_MS = 2 * 24 * 3_600_000L
        private val LOCK = Any()
    }
}
