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
    private val proof = PlayProof() // under [lock]

    /** [played] once every frame of [itemId] played, all of it on the headset; never if it was cut, muted or the route moved meanwhile. */
    override fun ended(itemId: String, played: () -> Unit) = synchronized(lock) { if (!over && itemId in spans) proof.ended(itemId, played) }

    /** Called by the writer thread between chunks and while idle. */
    private fun playedOut() {
        val fire = synchronized(lock) {
            val t = track ?: return
            proof.due(t.playbackHeadPosition.toLong() and 0xffffffffL, queue.map { it.item }.toSet() + listOfNotNull(current),
                t.routedDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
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
        gen++; queue.clear(); spans.clear(); written = 0; proof.cut()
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
            t.setVolume(0f); if (!held()) t.play()
            // Off the headset: muted, and inside the same lock as an acknowledgement, so nothing written so far counts as heard.
            t.addOnRoutingChangedListener({ r -> synchronized(lock) { proof.routeChanged(); runCatching { if (r.routedDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) t.setVolume(0f) } } },
                android.os.Handler(android.os.Looper.getMainLooper()))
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
                        if (!there) proof.routeChanged() // read right here, before the write: off the headset poisons what is in flight
                        wrong = if (there) 0 else wrong + 1
                        t.write(c.pcm, i, n, AudioTrack.WRITE_NON_BLOCKING).also { if (it > 0) { written += it / 2; spans[c.item]?.let { s -> s[1] = written }; proof.wrote(c.item, written, there) } }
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
        val ATTRS: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }
}
