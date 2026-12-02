package com.misura.phone.nav

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Says navigation lines in Misura's voice (OpenAI's speech in the conversation's voice), else the phone's own text-to-speech. One line at
 * a time; a line that waits while a newer one comes is dropped (a turn already passed must never be said). Asks transient focus with the
 * navigation-guidance usage, so a running conversation pauses for it and comes back (VoiceService).
 */
class NavVoice(private val app: Context) {
    private class Line(val epoch: Int, val waiting: Int, val text: String, val headphonesOnly: Boolean, val seq: Int)
    private val lines = Channel<Line>(Channel.CONFLATED)
    /** Moves on with every [clear]: a line from an older epoch is never started, and one playing stops (Codex P1: no turn after stop). */
    @Volatile private var epoch = 0
    /** Moves on with every [dropWaiting]: a line queued before it is never started; one playing goes on. */
    @Volatile private var waiting = 0
    private val audio = app.getSystemService(AudioManager::class.java)
    private val client = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build()
    /** Protected by this monitor, including registration versus supersede/stop. */
    private var inFlight: Call? = null
    private var tts: TextToSpeech? = null
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    init { CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { for (l in lines) if (l.epoch == epoch && l.waiting == waiting) runCatching { speak(l.epoch, l.waiting, l.text, l.headphonesOnly, l.seq) }.onFailure { Log.i(TAG, "speak failed ${it.javaClass.simpleName}") } } }

    /** [headphonesOnly]: said in Misura's voice on connected headphones, else not at all (never the phone's speaker or its own voice). */
    fun say(line: String, headphonesOnly: Boolean = false) = synchronized(this) {
        // Only navigation lines count for [dropWaiting]; the end-of-conversation line is not a turn (Codex re-check 2).
        // Conflation covers the channel, not a line already waiting on synthesis. Retire that one too;
        // playback checks only epoch, so a line that has started sounding still finishes.
        if (headphonesOnly && handed != started) return@synchronized
        val n = if (headphonesOnly) 0 else { waiting++; inFlight?.cancel(); ++handed }
        lines.trySend(Line(epoch, waiting, line, headphonesOnly, n))
        Unit
    }
    /** The last navigation line handed in, and the last one that started to sound: different = the newest was not heard yet. */
    private var handed = 0
    private var started = 0
    private fun sounding(seq: Int) { if (seq > 0) synchronized(this) { started = maxOf(started, seq) } }

    /** Drops what waits; what plays goes on. */
    /** Returns whether a line that had not played yet was dropped. */
    fun dropWaiting(): Boolean = synchronized(this) { waiting++; inFlight?.cancel(); (handed != started).also { started = handed } }

    /** Drops what waits and stops what plays. */
    fun clear() = synchronized(this) { epoch++; waiting++; inFlight?.cancel(); started = handed; tts?.stop(); Unit }

    private suspend fun speak(e: Int, w: Int, line: String, headphonesOnly: Boolean, seq: Int) {
        val current = { e == epoch && w == waiting && !(headphonesOnly && com.misura.phone.voice.live.VoiceWork.running) }
        val pcm = com.misura.phone.MisuraGraph.openAiVoiceKey()?.let { key -> openAi(key, line, current) }
        // Checked again after the speech came back: a reroute or a stop while it was made drops it (Codex P2).
        if (e != epoch || w != waiting) return
        // A line about the conversation having ended is stale once a new one is on (a click while it was made, Codex P2).
        if (headphonesOnly && com.misura.phone.voice.live.VoiceWork.running) return
        val ears = if (headphonesOnly) headphones() ?: run { Log.i(TAG, "not said: no headphones"); return }  else null
        if (headphonesOnly && pcm == null) { Log.i(TAG, "not said: no voice"); return }
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
        audio.requestAudioFocus(focus)
        try {
            if (pcm != null) {
                // The last checks right before sound: a reroute, a stop or a new conversation meanwhile drops it (Codex re-check).
                if (e != epoch || w != waiting || (headphonesOnly && com.misura.phone.voice.live.VoiceWork.running)) return
                sounding(seq); play(e, pcm, ears) { !(headphonesOnly && com.misura.phone.voice.live.VoiceWork.running) }
            } else phoneVoice(e, w, line, seq)
            Log.i(TAG, "${if (e == epoch) "said" else "cut off"} ${line.length} chars (${if (pcm != null) "Misura's voice" else "phone voice"})")
        } finally { audio.abandonAudioFocusRequest(focus) }
    }

    /** 24 kHz 16-bit mono PCM in the conversation's voice. */
    private suspend fun openAi(key: String, line: String, current: () -> Boolean): ByteArray? {
        val body = buildJsonObject {
            put("model", "gpt-4o-mini-tts"); put("voice", "cedar"); put("input", line); put("response_format", "pcm")
            put("instructions", "A calm, clear walking-navigation prompt. Brisk, no pauses before the street name.")
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("https://api.openai.com/v1/audio/speech").header("Authorization", "Bearer $key").post(body).build()
        // One total allowance, including a single retry: two slow requests must not double the delay.
        val began = System.nanoTime()
        val until = began + TimeUnit.SECONDS.toNanos(8)
        for (attempt in 1..2) {
            val remaining = until - System.nanoTime()
            if (!current() || remaining <= 0) return null
            val call = client.newCall(req).apply { timeout().timeout(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(5_500)), TimeUnit.NANOSECONDS) }
            synchronized(this) {
                if (!current()) return null
                inFlight = call
            }
            try {
                call.execute().use { r ->
                    val pcm = if (r.isSuccessful) r.body?.bytes()?.takeIf { it.isNotEmpty() && it.size % 2 == 0 } else null
                    Log.i(TAG, "speech attempt=$attempt code=${r.code} ms=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)} pcm=${pcm != null}")
                    if (pcm != null) return pcm
                    if (r.code !in 500..599 && r.code != 408 && r.code != 429) return null
                }
            } catch (e: IOException) {
                Log.i(TAG, "speech attempt=$attempt failed=${e.javaClass.simpleName} ms=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)}")
            } finally {
                synchronized(this) { if (inFlight === call) inFlight = null }
            }
            if (attempt == 1 && current() && until - System.nanoTime() > TimeUnit.MILLISECONDS.toNanos(250)) delay(250)
            else return null
        }
        return null
    }

    /** [ears]: only there; silent until Android says the line is routed to it (the music route reports its device late). */
    private suspend fun play(e: Int, pcm: ByteArray, ears: AudioDeviceInfo? = null, still: () -> Boolean = { true }) {
        val t = AudioTrack.Builder().setAudioAttributes(attrs).setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24_000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()).build()
        try {
            if (ears != null) {
                t.preferredDevice = ears; t.setVolume(0f)
                val loud = { runCatching { t.setVolume(if (t.routedDevice?.type == ears.type && still()) 1f else 0f) } }
                t.addOnRoutingChangedListener({ _ -> loud() }, android.os.Handler(android.os.Looper.getMainLooper()))
                t.write(pcm, 0, pcm.size); t.play(); delay(60); loud()
                val until = System.currentTimeMillis() + pcm.size / 48L + 150
                // A new conversation while it waited for the route: stays silent and stops (Codex re-check 2).
                while (System.currentTimeMillis() < until && e == epoch && still()) delay(50)
                if (!still()) runCatching { t.setVolume(0f); t.stop() }
                if (e != epoch) runCatching { t.stop() }
                return
            }
            headset()?.let { t.preferredDevice = it }
            t.write(pcm, 0, pcm.size); t.play()
            val until = System.currentTimeMillis() + pcm.size / 48L + 150 // 24 kHz x 2 bytes = 48 bytes per ms
            while (System.currentTimeMillis() < until && e == epoch) delay(50)
            if (e != epoch) runCatching { t.stop() }
        } finally { t.release() }
    }

    /** Headphones on their music route (the call link is closed by then). */
    private fun headphones() = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }

    /** During a conversation the headset link is the way to the ears; otherwise Android's own route (headphones when connected). */
    private fun headset() = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

    /** The phone's engine, made on the main thread; ready only after its own callback said so (Codex P3). */
    private suspend fun engine(): TextToSpeech? {
        tts?.let { return it }
        val ready = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val made = kotlinx.coroutines.withContext(Dispatchers.Main) { TextToSpeech(app) { ready.complete(it == TextToSpeech.SUCCESS) } }
        if (kotlinx.coroutines.withTimeoutOrNull(5_000) { ready.await() } != true) { made.shutdown(); return null }
        made.setAudioAttributes(attrs); tts = made; return made
    }

    /** Holds the focus until the engine says the line is done (or failed), at most 15 s (Codex P2). */
    private suspend fun phoneVoice(e: Int, w: Int, line: String, seq: Int) {
        val engine = engine() ?: return
        if (e != epoch || w != waiting) return // stopped or rerouted while the engine was starting (Codex P1, re-check)
        sounding(seq) // ponytail: the phone's own voice queues inside the engine; a reroute before it starts still says it (no OpenAI key, or its speech failed for that line)
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.complete(Unit) }
            @Deprecated("Deprecated in Java") override fun onError(id: String?) { done.complete(Unit) }
            override fun onStop(id: String?, interrupted: Boolean) { done.complete(Unit) }
        })
        if (engine.speak(line, TextToSpeech.QUEUE_FLUSH, null, "nav") != TextToSpeech.SUCCESS) return
        kotlinx.coroutines.withTimeoutOrNull(15_000) { done.await() }
    }

    private companion object { const val TAG = "MisuraNav" }
}

/** Receives the SDK's step feed (about once a second while navigating) and hands it to [PocketGuide]. Bound by the SDK only. */
class NavFeedService : android.app.Service() {
    private val tbt = com.google.android.libraries.mapsplatform.turnbyturn.TurnByTurnManager.createInstance()
    private val messenger = android.os.Messenger(object : android.os.Handler(android.os.Looper.getMainLooper()) {
        override fun handleMessage(msg: android.os.Message) {
            if (msg.what == com.google.android.libraries.mapsplatform.turnbyturn.TurnByTurnManager.MSG_NAV_INFO)
                runCatching { tbt.readNavInfoFromBundle(msg.data) }.getOrNull()?.let { PocketGuide.instance?.onNavInfo(it) }
        }
    })
    override fun onBind(i: android.content.Intent?): android.os.IBinder = messenger.binder
}
