package com.misura.phone.voice.live

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View

/**
 * What Bluetooth opens on the headset's button, also over the lock (debug manifest). Black, takes no touch, shows nothing and leaves once the
 * service is up. Only the Bluetooth stack may start it (the manifest's permission), and the service listens only through a connected headset.
 */
class VoiceEntry : Activity() {
    private val main = Handler(Looper.getMainLooper())
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(View(this).apply { setBackgroundColor(0xff000000.toInt()); setOnTouchListener { _, _ -> true } })
        go()
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); go() }
    private fun go() {
        try { startForegroundService(Intent(this, VoiceService::class.java)) } catch (e: RuntimeException) { Log.w(VoiceService.TAG, "start refused ${e.javaClass.simpleName}") }
        main.removeCallbacksAndMessages(null); main.postDelayed(::finish, 2_500)
    }
    override fun onDestroy() { main.removeCallbacksAndMessages(null); super.onDestroy() }
}
