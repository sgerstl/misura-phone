package com.misura.phone.voice.live

import com.misura.core.voice.VoiceDesk
import com.misura.core.voice.VoiceEvent

internal interface VoiceSocket { fun send(text: String): Boolean; fun close() }
/** The owner's ears. [interrupt] drops what is queued and tells how much of each item was heard, in ms. */
internal interface VoiceOut {
    fun play(itemId: String, pcm: ByteArray); fun interrupt(): Map<String, Long>
    /** No more audio comes for [itemId]: call [played] once all of it has played on the headset, never if any of it was cut or not heard there. */
    fun ended(itemId: String, played: () -> Unit) {}
}

/** One conversation: the provider's socket on one side, the desk and the headset on the other. Safe from any thread. */
internal class VoiceLink(
    private val codec: VoiceCodec, private val out: VoiceOut,
    deskFor: (com.misura.core.voice.VoiceSpeaker) -> VoiceDesk,
    /** Ends the conversation, with a word for the log. Called at most once. */
    private val ended: (String) -> Unit,
    private val onStep: (String) -> Unit = {},
    /**
     * Empties what the microphone has captured but not yet handed over, then calls done (on the capture's thread): audio from before a
     * cut must never reach the provider after it. The default has nothing buffered.
     */
    private val drain: (done: () -> Unit) -> Unit = { it() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var socket: VoiceSocket? = null
    private var ready = false
    private var closed = false
    private val early = ArrayDeque<ByteArray>()
    /** A cut is under way: every mic chunk until the capture has drained is from before it, and is dropped. */
    private var cutting = false
    /** Another cut was asked for during this one: it runs right after (never dropped). */
    private var again = false
    /** Clears sent and not yet acknowledged, and when the last went: the desk hears "cleared" only for the last one. */
    private var clears = 0
    private var clearedAt = 0L
    private val desk = deskFor(object : com.misura.core.voice.VoiceSpeaker {
        override fun reply(callId: String, text: String) = send { codec.result(callId, text) }
        override fun announce(text: String) = send { codec.announce(text) }
        override fun manual(on: Boolean) = send { codec.manual(on) }
        override fun respond() = send { codec.respond() }
        // The provider's input is cleared only once the capture's backlog is gone, so its ack means both cuts are done.
        override fun clearInput() { synchronized(lock) { if (closed) return; if (cutting) { again = true; return }; cutting = true
            // An ack that never came (refused, lost) is no debt for ever: after the desk's own wait it no longer counts.
            if (clears > 0 && now() - clearedAt > CLEAR_DEBT_MS) clears = 0 }; cut() }
        override val confirmsPlayback get() = codec.confirmsPlayback
    })
    private fun cut() { drain {
        val more = synchronized(lock) { clears++; clearedAt = now(); send { codec.clearInput() }; again.also { again = false; cutting = it } }
        if (more) cut()
    } }
    /** When either side last spoke or the voice last handed over. */
    @Volatile var lastActivity = System.currentTimeMillis(); private set

    /** A hand-over is still being worked on: silence is not the end. */
    val busy get() = desk.busy

    fun opened(s: VoiceSocket) { synchronized(lock) { if (!closed) { socket = s; if (!s.send(codec.setup())) end("connection closed"); return } }; s.close() }

    /** 100 ms of headset audio. Held (at most 5 s) until the provider is ready. */
    fun mic(pcm: ByteArray) = synchronized(lock) {
        if (closed) return@synchronized
        if (cutting) return@synchronized
        if (!ready) { early.addLast(pcm); while (early.size > EARLY) early.removeFirst() } else { if (socket?.send(codec.audio(pcm)) == false) end("connection closed"); for (m in codec.due()) socket?.send(m) }
    }

    fun message(text: String) {
        val events = synchronized(lock) { if (closed) return; codec.parse(text).also { for (m in codec.due()) socket?.send(m) } }
        for (e in events) when (e) {
            is VoiceEvent.Ready -> synchronized(lock) { if (!ready && !closed) { ready = true; onStep("ready"); early.forEach { socket?.send(codec.audio(it)) }; early.clear() } }
            is VoiceEvent.Audio -> { lastActivity = System.currentTimeMillis(); if (!isClosed()) out.play(e.itemId, e.pcm) }
            is VoiceEvent.Interrupted -> { val cut = out.interrupt(); if (cut.isNotEmpty()) { onStep("talked over"); desk.talkedOver(cut.keys); cut.forEach { (id, ms) -> send { codec.interrupted(id, ms) } } } }
            // Only the ack of the last clear sent, with no cut still running, tells the desk the cut is done.
            is VoiceEvent.Cleared -> if (synchronized(lock) { if (clears > 0) clears--; clears == 0 && !cutting }) desk.on(e)
            is VoiceEvent.ItemDone -> out.ended(e.itemId) { desk.on(VoiceEvent.PlayedOut(e.itemId)) }
            is VoiceEvent.Failed -> { onStep("provider: ${e.code}"); if (FATAL.containsMatchIn(e.code)) synchronized(lock) { end("service ${e.code}") } }
            else -> { if (e !is VoiceEvent.SpeechDone) lastActivity = System.currentTimeMillis(); desk.on(e) }
        }
    }
    /** Over, by either side: a socket failure after this is the conversation ending, not a drop. */
    fun isClosed() = synchronized(lock) { closed }
    fun failed(why: String) = synchronized(lock) { end(why) }

    private fun send(make: () -> List<String>) = synchronized(lock) { if (!closed) { lastActivity = System.currentTimeMillis(); for (m in make()) if (socket?.send(m) == false) { end("connection closed"); break } } }
    private fun end(why: String) { if (!closed) { shut(); ended(why) } }
    private fun shut() { closed = true; early.clear(); desk.close(); runCatching { socket?.close() }; socket = null }
    /** The conversation is over; running work goes on to its card. */
    fun close() = synchronized(lock) { if (!closed) shut() }

    private companion object { const val EARLY = 50; const val CLEAR_DEBT_MS = 6_000L; val FATAL = Regex("key|quota|expired|auth|permission|billing") }
}
