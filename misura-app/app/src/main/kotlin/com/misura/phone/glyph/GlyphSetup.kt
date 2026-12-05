package com.misura.phone.glyph

import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import com.misura.core.agent.Session
import com.misura.core.agent.SessionStatus
import com.misura.core.agent.SessionStore
import kotlinx.coroutines.CoroutineScope

/** The lights, when this build has the vendor SDK and the phone takes it; else null and nothing else changes. */
internal fun glyphLights(app: Context, scope: CoroutineScope): Lights? {
    val out = runCatching { Class.forName("com.misura.phone.glyph.SdkGlyph").getMethod("install", Context::class.java).invoke(null, app) as GlyphOut? }.getOrNull() ?: return null
    val cr = app.contentResolver
    val nm = app.getSystemService(NotificationManager::class.java)
    return Lights(out, scope, System::currentTimeMillis,
        // The phone's own Glyph switch and brightness (Nothing OS settings): off there is off here.
        brightness = { if (Settings.Global.getInt(cr, "led_effect_enable", 1) == 0) null else Settings.Global.getInt(cr, "led_brightness_value", 2048).coerceIn(200, 4095) },
        needsShowing = { nm.activeNotifications.any { it.tag?.startsWith("needs:") == true } }).also { Glyph.lights = it }
}

/** The Agent's store, telling [lights] which sessions are working as it saves them. */
fun SessionStore.watchedBy(lights: Lights): SessionStore = object : SessionStore by this {
    override suspend fun save(s: Session) { this@watchedBy.save(s); lights.working(s.id, s.status == SessionStatus.THINKING) }
    override suspend fun delete(id: String) { this@watchedBy.delete(id); lights.working(id, false) }
}
