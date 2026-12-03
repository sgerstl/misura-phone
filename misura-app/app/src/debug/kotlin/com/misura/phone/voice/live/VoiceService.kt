package com.misura.phone.voice.live

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.misura.phone.MisuraGraph
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * One voice conversation on the owner's headset. Click 1 opens it, click 2 (the headset closing its audio link) ends it. Only headset audio is
 * sent and nothing is ever played anywhere else. Ending it leaves running work to its card. Logs states and counts, never words.
 */
@SuppressLint("MissingPermission") // checked in onStartCommand
class VoiceService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val wake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "misura:voice").apply { setReferenceCounted(false) } }
    private var headset: BluetoothHeadset? = null
    private var device: BluetoothDevice? = null
    private var focus: AudioFocusRequest? = null
    private var run = 0
    private var waiting = false
    private var retried = false
    @Volatile private var active = false
    @Volatile private var linked = false
    @Volatile private var stopWhy: String? = null
    /** Another app speaks for a moment (navigation turns, a notification sound): Misura holds its voice and microphone until it is done. */
    @Volatile private var paused = false
    @Volatile private var resumedAt = 0L
    @Volatile private var out: HeadsetOut? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val f = IntentFilter(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED)
        f.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED); f.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        // Exported: Bluetooth sends from its own uid, which a not-exported receiver never hears. All three actions are protected: only the system can send them.
        registerReceiver(events, f, RECEIVER_EXPORTED)
        runCatching {
            getSystemService(BluetoothManager::class.java).adapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(p: Int, x: BluetoothProfile) { headset = x as BluetoothHeadset; if (waiting) startLink() }
                override fun onServiceDisconnected(p: Int) { headset = null }
            }, BluetoothProfile.HEADSET)
        }.onFailure { log("no headset profile") }
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Voice conversation", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Misura is listening on your headphones").setOngoing(true).build()
        if (!foreground(n)) { if (!active) stopSelf(); return START_NOT_STICKY }
        if (active) { stopWhy = "second click"; return START_NOT_STICKY }
        if (waiting) { waiting = false; end("cancelled"); return START_NOT_STICKY }
        val r = ++run
        log("conversation $r")
        if (missing().isNotEmpty()) { end("permission missing"); return START_NOT_STICKY }
        wake.acquire(CAP_MS + 60_000); waiting = true; retried = false; stopWhy = null
        if (headset != null) startLink()
        main.postDelayed({ if (waiting && r == run) { waiting = false; end("headset link never opened") } }, 6_000)
        return START_NOT_STICKY
    }

    private fun missing() = VoiceWork.NEEDED.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    /** With location when it is allowed, so a "near me" request works behind the lock. */
    private fun foreground(n: Notification): Boolean {
        val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        val location = if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        for (type in setOf(base or location, base, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)) try {
            startForeground(NOTE, n, type)
            return type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
        } catch (e: RuntimeException) { log("foreground $type refused ${e.javaClass.simpleName}") }
        return false
    }

    private fun startLink() {
        try {
            val h = headset ?: return
            val d = h.connectedDevices.firstOrNull()
            device = d
            if (d == null) { waiting = false; end("no headset"); return }
            if (h.startVoiceRecognition(d) || retried) return
            retried = true
            h.stopVoiceRecognition(d)
            main.postDelayed({ if (waiting) startLink() }, 900)
        } catch (e: RuntimeException) { waiting = false; end("link ${e.javaClass.simpleName}") }
    }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val state = i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            when (i.action) {
                AudioManager.ACTION_AUDIO_BECOMING_NOISY -> if (active) stopWhy = "headphones gone"
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> if (state == BluetoothProfile.STATE_DISCONNECTED) { linked = false; if (active) stopWhy = "headset lost" }
                BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED -> when (state) {
                    BluetoothHeadset.STATE_AUDIO_CONNECTED -> { linked = true; if (waiting) { waiting = false; converse() } }
                    BluetoothHeadset.STATE_AUDIO_DISCONNECTED -> { linked = false; if (active && stopWhy == null) stopWhy = "click or link closed" }
                }
            }
        }
    }

    private fun converse() {
        active = true; VoiceWork.running = true; paused = false
        val r = run
        // Transient, not exclusive, and paused instead of ducked: a short turn by another app pauses the conversation, only a lasting loss ends it (1 Dec: Maps' first turn ended it).
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(HeadsetOut.ATTRS).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { change ->
                log("audio focus $change")
                when (change) {
                    // The time first: the loop must never see "not paused" with the old quiet clock.
                    AudioManager.AUDIOFOCUS_GAIN -> { resumedAt = System.currentTimeMillis(); paused = false; out?.hold() }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> { paused = true; out?.hold() }
                    AudioManager.AUDIOFOCUS_LOSS -> if (active) stopWhy = TAKEN
                }
            }.build()
        if (audio.requestAudioFocus(focus!!) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { end("audio in use"); return }
        Thread({
            val why = try { listen() } catch (e: Exception) { "listen ${e.javaClass.simpleName}" }
            main.post { if (r == run) end(why) }
        }, "misura-voice-in").start()
    }

    /** Owns the microphone and the socket until something ends the conversation. */
    private fun listen(): String {
        val codec = MisuraGraph.voiceCodec() ?: return "no voice key"
        // The sign-in may ask the network: on its own thread, so a click ends the conversation at once and nothing opens afterwards.
        val signIn = java.util.concurrent.FutureTask { codec.headers() }
        Thread(signIn, "misura-voice-key").apply { isDaemon = true }.start()
        while (!signIn.isDone) { stopWhy?.let { return it }; Thread.sleep(50) }
        val headers = try { signIn.get() } catch (e: java.util.concurrent.ExecutionException) { return "sign-in ${e.cause?.javaClass?.simpleName}" }
        stopWhy?.let { return it }
        val request = Request.Builder().url(codec.url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        val out = HeadsetOut(audio, { active && linked }, { paused }) { why -> if (active && stopWhy == null) stopWhy = why }
        this.out = out
        val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).pingInterval(15, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
        // A cut before a spoken yes: the capture loop empties the recorder's backlog, then says so (VoiceLink sends the clear).
        val drainAsk = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
        val link = VoiceLink(codec, out, { reply -> MisuraGraph.voice.open(reply, ::log) }, { why -> if (active && stopWhy == null) stopWhy = why }, ::log,
            drain = { done -> drainAsk.set(done) })
        var rec: AudioRecord? = null
        var ws: WebSocket? = null
        try {
            log("voice $codec")
            // For the log when the connection drops (2 Dec: one drop, cause unknown): when the last message came in and how long its handling
            // took. Protocol pongs never reach onMessage, so these show the provider's messages, not the ping exchange.
            val since = SystemClock.elapsedRealtime()
            val lastIn = java.util.concurrent.atomic.AtomicLong(0); val inSince = java.util.concurrent.atomic.AtomicLong(0)
            fun take(text: String) { val t = SystemClock.elapsedRealtime(); lastIn.set(t); inSince.set(t); try { link.message(text) } finally { inSince.set(0) } }
            val logged = java.util.concurrent.atomic.AtomicBoolean(false)
            // A refused send ends the conversation under the link's lock: only the reason is kept there; the socket's failure that follows the close logs it.
            val sendLost = java.util.concurrent.atomic.AtomicReference<String?>(null)
            // Once per conversation. The snapshot is taken before anything waits on the link's lock; the log line can never stop or delay the end.
            fun lost(what: String, w: WebSocket, t: Throwable?, end: () -> Unit) {
                val li = lastIn.get(); val ins = inSince.get(); val q = w.queueSize()
                // The reason is read after the closed check: a send refused while this waited on the lock has set it by then (Codex re-check).
                val open = !link.isClosed(); val sl = sendLost.get()
                val real = open || sl != null // closed already, with no refused send = the conversation ending, not a drop
                end()
                if (real && logged.compareAndSet(false, true)) runCatching { drop(if (sl != null) "$sl, then $what" else what, q, since, li, ins, t) }
            }
            ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(w: WebSocket, r: Response) = link.opened(object : VoiceSocket {
                    // A socket that cannot keep up (1 MB queued, over 15 s of audio) is a lost connection.
                    override fun send(text: String): Boolean {
                        val q = w.queueSize()
                        if (q >= 1_000_000) { sendLost.compareAndSet(null, "send queue full ($q B)"); return false }
                        return w.send(text).also { if (!it) sendLost.compareAndSet(null, "send refused") }
                    }
                    override fun close() = w.cancel()
                })
                override fun onMessage(w: WebSocket, text: String) = take(text)
                override fun onMessage(w: WebSocket, bytes: ByteString) = take(bytes.utf8())
                override fun onFailure(w: WebSocket, t: Throwable, r: Response?) =
                    lost("failed ${t.javaClass.simpleName}: ${t.message} (cause ${t.cause?.javaClass?.simpleName}, http ${r?.code})", w, t) {
                        link.failed("connection failed ${r?.code ?: t.javaClass.simpleName}")
                    }
                override fun onClosing(w: WebSocket, code: Int, reason: String) =
                    lost("closed by the provider $code ${reason.take(120)}", w, null) { link.failed("connection closed $code") }
            })
            val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, VOICE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, VOICE_RATE * 2).also { rec = it }
            if (mic.state != AudioRecord.STATE_INITIALIZED) return "microphone unavailable"
            audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }?.let { mic.preferredDevice = it }
            mic.startRecording()
            tone(500.0, 1000.0)
            val from = SystemClock.elapsedRealtime()
            val frame = ByteArray(VOICE_RATE / 10 * 2)
            var off = 0; var onHeadset = false
            while (true) {
                stopWhy?.let { return it }
                if (audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_RINGTONE) return "phone call"
                if (SystemClock.elapsedRealtime() - from > CAP_MS) return "time limit"
                if (!paused && out.idle && !link.busy && System.currentTimeMillis() - maxOf(link.lastActivity, resumedAt) > QUIET_MS) return "quiet"
                drainAsk.getAndSet(null)?.let { done -> while (mic.read(frame, 0, frame.size, AudioRecord.READ_NON_BLOCKING) > 0) Unit; done() }
                val k = mic.read(frame, 0, frame.size)
                if (k <= 0) return "microphone $k"
                stopWhy?.let { return it }
                // Paused: silence keeps the link's clock going; the owner's words while another app speaks are not sent, and the mic may be off the headset meanwhile.
                if (paused) { off = 0; link.mic(ByteArray(k)); continue }
                // At the start and the end the microphone falls back to the phone's own for a moment: that audio is dropped.
                if (!linked || mic.routedDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) { if (++off > if (onHeadset) 20 else 50) return "headset microphone not in use"; continue }
                onHeadset = true; off = 0
                link.mic(frame.copyOf(k))
            }
        } finally {
            this.out = null; link.close(); out.stop(); ws?.cancel(); client.dispatcher.executorService.shutdown()
            rec?.let { runCatching { it.stop() }; it.release() }
        }
    }

    /** A short tone in the headset, never elsewhere: silent unless Android routed it there. */
    /**
     * A short tone in the headphones, never elsewhere: silent unless Android routed it there. On the headset link (SCO) while it is open,
     * else on the headphones' music route (the link is already closed when the owner's click ends the conversation).
     */
    private fun tone(from: Double, to: Double, onLink: Boolean = true) {
        val types = if (onLink) setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO) else setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET)
        val device = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in types } ?: return
        // On the music route a longer lead: headphones swallow the first moment while that route comes back.
        val n = VOICE_RATE * 3 / 10; val lead = if (onLink) VOICE_RATE / 10 else VOICE_RATE * 4 / 10
        val pcm = ShortArray(n + lead)
        var phase = 0.0
        for (i in 0 until n) { phase += 2 * PI * (from + (to - from) * i / n) / VOICE_RATE; pcm[lead + i] = (6000 * sin(phase) * min(1.0, min(i, n - i) / 80.0)).toInt().toShort() }
        runCatching {
            // The assistant's own sound, not a system sound: a phone on silent mutes system sounds (1 Dec: tone played, ringer stream muted).
            val attrs = if (onLink) HeadsetOut.ATTRS else android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            val t = AudioTrack.Builder().setAudioAttributes(attrs).setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(VOICE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()).build()
            t.preferredDevice = device; t.setVolume(0f)
            // Loud only while Android says it is on the headphones: the music route reports its device late (1 Dec: still unrouted at 60 ms).
            val loud = { runCatching { t.setVolume(if (t.routedDevice?.type in types) 1f else 0f) } }
            t.addOnRoutingChangedListener({ _ -> loud() }, main)
            t.write(pcm, 0, pcm.size); t.play()
            main.postDelayed({ loud() }, 60)
            main.postDelayed({ t.release() }, if (onLink) 1_000L else 1_600L) // the music route adds ~0.5 s of latency
        }
    }

    private fun end(why: String) {
        log("conversation $run ended: $why")
        val talked = active
        active = false; VoiceWork.running = false; waiting = false
        // The falling tone mirrors the rising one at the start (owner, 1 Dec: no sound at the end). On the link while it is open, then the
        // link closes; after the owner's click the link is gone, so on the music route once Android has switched back to it.
        // Both delayed steps belong to this conversation only: a new one started meanwhile keeps its link and gets no tone (Codex P2).
        val d = device; val ended = run
        val mine = { ended == run && !active && !waiting }
        if (talked && linked) { tone(1000.0, 500.0); main.postDelayed({ if (mine()) runCatching { d?.let { headset?.stopVoiceRecognition(it) } } }, 450) }
        else {
            runCatching { d?.let { headset?.stopVoiceRecognition(it) } }
            if (talked) main.postDelayed({ if (mine()) tone(1000.0, 500.0, onLink = false) }, 700)
        }
        focus?.let { audio.abandonAudioFocusRequest(it) }; focus = null
        // Another app took the audio for good (2 Dec walk: Spotify, started by Misura itself): the conversation ended without a word and the
        // owner could not tell whether Misura still listened. Once the call link is closed, one line on the headphones, over the music.
        // It claims only what is known: the focus loss alone does not prove music is playing (Astra).
        if (talked && why == TAKEN) main.postDelayed({ if (mine()) com.misura.phone.nav.PocketGuide.instance?.sayOnHeadphones(GONE_QUIET) }, 1_200)
        val r = run
        // After the end tone has played and been released (onDestroy drops pending callbacks).
        main.postDelayed({ if (r == run && !active && !waiting) { if (wake.isHeld) wake.release(); stopSelf() } }, 2_600)
    }

    override fun onDestroy() {
        stopWhy = "destroyed"; active = false; VoiceWork.running = false; run++
        main.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(events) }
        runCatching { device?.let { headset?.stopVoiceRecognition(it) }; headset?.let { getSystemService(BluetoothManager::class.java).adapter.closeProfileProxy(BluetoothProfile.HEADSET, it) } }
        focus?.let { audio.abandonAudioFocusRequest(it) }
        if (wake.isHeld) wake.release()
        super.onDestroy()
    }

    private fun log(s: String) { if (com.misura.phone.BuildConfig.DEBUG) Log.i(TAG, s) }

    /**
     * One line that tells why a live conversation lost its connection: the error's own message (OkHttp's missed pong and a 10 s write timeout
     * throw the same exception type), audio still queued, socket age, last provider message, a message still being handled, network, screen.
     * ponytail: diagnostics only, no behaviour change; decide ping/reconnect from the next drop (Codex audit 3 Dec).
     */
    private fun drop(what: String, queued: Long, since: Long, lastIn: Long, inSince: Long, t: Throwable?) {
        val now = SystemClock.elapsedRealtime()
        val net = runCatching {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            val c = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching "none"
            val kind = when {
                c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                else -> "other"
            }
            kind + if (c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) " validated" else " not validated"
        }.getOrElse { "unknown ${it.javaClass.simpleName}" }
        val screen = if (getSystemService(PowerManager::class.java).isInteractive) "on" else "off"
        val note = "drop: $what; queued $queued B; open ${(now - since) / 1000} s; last message " +
            (if (lastIn == 0L) "never" else "${now - lastIn} ms ago") + (if (inSince != 0L) "; handling one for ${now - inSince} ms" else "") +
            "; network $net; screen $screen"
        if (com.misura.phone.BuildConfig.DEBUG) Log.w(TAG, note, t)
    }

    companion object {
        const val TAG = "MisuraVoice"
        private const val TAKEN = "audio taken by another app"
        const val GONE_QUIET = "I've stopped listening. Click when you need me."
        private const val CHANNEL = "voice"
        private const val NOTE = 41
        private const val CAP_MS = 20 * 60_000L
        private const val QUIET_MS = 60_000L
    }
}
