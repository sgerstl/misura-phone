package com.misura.phone.voice.live

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.util.concurrent.LinkedBlockingQueue

/** Plays the voice on the headset link and nowhere else: silent until Android routes it there, and the conversation ends if it never does. */
internal class HeadsetOut(private val audio: AudioManager, private val linked: () -> Boolean, private val held: () -> Boolean = { false }, private val fail: (String) -> Unit) : VoiceOut {
    private class Chunk(val item: String, val pcm: ByteArray, val gen: Int)
    private val lock = Any()
    private val queue = LinkedBlockingQueue<Chunk>()
    private val spans = LinkedHashMap<String, LongArray>() // item -> first and last frame written; -1 = none yet
    private var gen = 0
    private var written = 0L
    private var track: AudioTrack? = null
    @Volatile private var over = false
    private var current: String? = null // the item being written: unheard while held, though no longer in the queue
    private val muted = HashSet<String>() // items with any frame written while the sound was not on the headset
    private val ends = LinkedHashMap<String, () -> Unit>() // items whose audio is all here, waiting to be played out

    /** [played] once every frame of [itemId] has played, all of it on the headset; never if it was cut, muted or had no audio (Codex audit P1). */
    override fun ended(itemId: String, played: () -> Unit) = synchronized(lock) { if (!over && itemId in spans) ends[itemId] = played }

    /** Called by the writer thread between chunks and while idle. */
    private fun playedOut() {
        val fire = synchronized(lock) {
            val t = track ?: return
            val head = t.playbackHeadPosition.toLong() and 0xffffffffL
            val queued = queue.map { it.item }.toSet() + listOfNotNull(current)
            val done = ends.filterKeys { id -> id !in queued && spans[id]?.let { it[0] >= 0 && head >= it[1] } == true }
            done.keys.forEach { ends.remove(it) }
            done.filterKeys { it !in muted }.values.toList()
        }
        fire.forEach { runCatching { it() } }
    }
    private val thread = Thread(::run, "misura-voice-out").apply { start() }
    val idle get() = queue.isEmpty()

    override fun play(itemId: String, pcm: ByteArray) = synchronized(lock) { if (!over) { spans.getOrPut(itemId) { longArrayOf(-1, 0) }; queue.add(Chunk(itemId, pcm, gen)) } }

    override fun interrupt(): Map<String, Long> = synchronized(lock) {
        val head = track?.let { it.playbackHeadPosition.toLong() and 0xffffffffL } ?: 0
        val queued = queue.map { it.item }.toSet() + listOfNotNull(current)
        val cut = LinkedHashMap<String, Long>()
        for ((id, f) in spans) if (f[0] < 0) cut[id] = 0 else if (head < f[1] || id in queued) cut[id] = (minOf(head, f[1]) - f[0]).coerceAtLeast(0) * 1000 / VOICE_RATE
        gen++; queue.clear(); spans.clear(); written = 0; ends.clear(); muted.clear()
        if (!over) track?.let { it.pause(); it.flush(); if (!held()) it.play() }
        cut
    }

    /** [held] changed (another app has the audio for a moment): what is buffered or queued waits. The state is [held] itself, so a late or early call can't undo it. */
    fun hold() = synchronized(lock) { if (!over) track?.let { runCatching { if (held()) it.pause() else it.play() } } }

    fun stop() { over = true; thread.interrupt(); synchronized(lock) { queue.clear(); runCatching { track?.pause(); track?.flush() } } }

    private fun open() = AudioTrack.Builder().setAudioAttributes(ATTRS)
        .setAudioFormat(AudioFormat.Builder().setSampleRate(VOICE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(VOICE_RATE / 5 * 2).setTransferMode(AudioTrack.MODE_STREAM).build().also { t ->
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }?.let { t.preferredDevice = it }
            t.setVolume(0f); muteOffHeadset(t); if (!held()) t.play()
            // Off the headset, even for a moment: nothing written so far counts as heard (Codex P1: a muted tail must not arm a yes).
            t.addOnRoutingChangedListener({ r -> if (r.routedDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) synchronized(lock) { muted += spans.keys; muted += ends.keys } }, android.os.Handler(android.os.Looper.getMainLooper()))
        }

    private fun run() {
        var wrong = 0
        try {
            while (!over) {
                // Taken under the lock, so interrupt() always sees a chunk as queued or as current.
                val c = synchronized(lock) { queue.poll()?.also { current = it.item } } ?: run { playedOut(); Thread.sleep(10); null } ?: continue
                synchronized(lock) { if (c.gen == gen && !over) { val t = track ?: open().also { track = it }; check(t.state == AudioTrack.STATE_INITIALIZED); spans[c.item]?.let { if (it[0] < 0) { it[0] = written; it[1] = written } } } }
                var i = 0
                while (i < c.pcm.size && !over) {
                    if (!linked()) return
                    // ponytail: held speech plays on resume however long the pause; drop it if long pauses make it stale.
                    if (held()) { Thread.sleep(50); continue }
                    val n = minOf(4800, c.pcm.size - i) and 1.inv()
                    if (n == 0) break
                    val w = synchronized(lock) {
                        val t = track
                        if (c.gen != gen || t == null) return@synchronized null
                        val there = t.routedDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        t.setVolume(if (there) 1f else 0f)
                        if (!there) muted += c.item
                        wrong = if (there) 0 else wrong + 1
                        t.write(c.pcm, i, n, AudioTrack.WRITE_NON_BLOCKING).also { if (it > 0) { written += it / 2; spans[c.item]?.let { s -> s[1] = written } } }
                    } ?: break
                    if (wrong > 40) return fail("speech not on the headset")
                    if (w < 0) return fail("audio out $w")
                    i += w
                    if (w == 0) Thread.sleep(15)
                }
                synchronized(lock) { current = null }
                playedOut()
            }
        } catch (_: InterruptedException) {
        } catch (e: RuntimeException) { if (!over) fail("audio out ${e.javaClass.simpleName}") }
        finally { synchronized(lock) { over = true; queue.clear(); track?.release(); track = null } }
    }

    companion object {
        /** What is already in the buffer must not come out of the phone when the headset goes. Android's news may still come a moment late. */
        fun muteOffHeadset(t: AudioTrack) = t.addOnRoutingChangedListener({ r -> runCatching { if (r.routedDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) t.setVolume(0f) } }, android.os.Handler(android.os.Looper.getMainLooper()))
        val ATTRS: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }
}
