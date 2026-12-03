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
) {
    private val lock = Any()
    private var socket: VoiceSocket? = null
    private var ready = false
    private var closed = false
    private val early = ArrayDeque<ByteArray>()
    /** A cut is under way: every mic chunk until the capture has drained is from before it, and is dropped. */
    private var cutting = false
    /** The newest cut asked for during this one: it runs right after (never dropped; an older one waiting is replaced). */
    private var next: Int? = null
    /** Cuts whose clear was sent, oldest first: the provider acks in socket order, so each ack is the head's. A lost ack leaves it behind for good: nothing arms (fail safe). */
    private val clears = ArrayDeque<Int>()
    private val desk = deskFor(object : com.misura.core.voice.VoiceSpeaker {
        override fun reply(callId: String, text: String) = send { codec.result(callId, text) }
        override fun announce(text: String) = send { codec.announce(text) }
        override fun manual(on: Boolean) = send { codec.manual(on) }
        override fun respond() = send { codec.respond() }
        // The provider's input is cleared only once the capture's backlog is gone, so its ack means both cuts are done.
        override fun clearInput(cut: Int) { synchronized(lock) { if (closed) return; if (cutting) { next = cut; return }; cutting = true }; cut(cut) }
        override val confirmsPlayback get() = codec.confirmsPlayback
    })
    private fun cut(n: Int) { drain {
        val then = synchronized(lock) { clears.addLast(n); send { codec.clearInput() }; next.also { next = null; cutting = it != null } }
        then?.let { cut(it) }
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
            is VoiceEvent.Cleared -> synchronized(lock) { clears.removeFirstOrNull() }?.let { desk.on(VoiceEvent.Cleared(it)) }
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

    private companion object { const val EARLY = 50; val FATAL = Regex("key|quota|expired|auth|permission|billing") }
}
