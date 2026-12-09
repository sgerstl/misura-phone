package com.misura.phone.glyph

import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.nothing.ketchum.Common
import com.nothing.ketchum.Glyph as Ketchum
import com.nothing.ketchum.GlyphManager

/**
 * Nothing's Glyph SDK behind [GlyphOut]. Built only when `app/libs-local/glyph.aar` is on this machine (the SDK has no licence file, so it
 * is never in the repository); installed by reflection from MisuraGraph. Phone (3a) layout only: other models get no lights.
 */
@Suppress("unused") // reflection
object SdkGlyph {
    @JvmStatic fun install(ctx: Context): GlyphOut? {
        if (!Common.is24111()) return null
        val gm = GlyphManager.getInstance(ctx.applicationContext)
        val open = java.util.concurrent.atomic.AtomicBoolean(false)
        gm.init(object : GlyphManager.Callback {
            override fun onServiceConnected(c: ComponentName) {
                open.set(runCatching { gm.register(Ketchum.DEVICE_24111); gm.openSession() }.isSuccess)
                Log.i("MisuraGlyph", "session ${if (open.get()) "open" else "refused"}")
            }
            override fun onServiceDisconnected(c: ComponentName) { open.set(false) }
        })
        return GlyphOut { levels -> if (open.get()) runCatching { if (levels == null) gm.turnOff() else gm.setFrameColors(levels) } }
    }
}
