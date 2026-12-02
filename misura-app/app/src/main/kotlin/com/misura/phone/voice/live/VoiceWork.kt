package com.misura.phone.voice.live

import com.misura.core.agent.Agent
import com.misura.core.agent.Session
import com.misura.core.agent.TurnOrigin
import com.misura.core.voice.VoiceDesk
import kotlinx.coroutines.CoroutineScope

/** How a voice conversation reaches the Agent. [com.misura.phone.MisuraGraph] builds exactly this, and the route test drives it. */
internal class VoiceWork(private val scope: CoroutineScope, private val agent: () -> Agent, private val load: suspend (String) -> Session?,
    private val turns: suspend (String) -> List<com.misura.core.agent.Turn>, private val now: () -> Long = System::currentTimeMillis) {
    @Volatile private var desk: VoiceDesk? = null
    /** When the last conversation last handed over or answered. */
    @Volatile private var lastAt = 0L

    /**
     * A conversation, one at a time. Within [RESUME_MS] of the last one it carries on that one's session, so a second click (2 Dec walk:
     * music had ended the first) keeps the place, the route and what was said; otherwise its own session, opened by the first hand-over.
     * The Agent sees the earlier turns and their results, so nothing done already runs again.
     * ponytail: no "new conversation" command; add one if a carried-on session ever gets in the way. A click while the first hand-over is
     * still opening its session (seconds) starts a new one; hand the pending start over here if that ever shows up (Codex P2, accepted).
     */
    fun open(reply: (String, String) -> Unit, onStep: (String) -> Unit = {}): VoiceDesk {
        val prev = desk; prev?.close()
        val resume = prev?.sessionId?.takeIf { now() - lastAt < RESUME_MS }
        if (resume != null) onStep("carries on the last conversation")
        return VoiceDesk(scope, { agent().start(it, TurnOrigin.OWNER, DENIED, voice = true) }, { id, text -> agent().followUp(id, text, deny = DENIED, voice = true) }, load,
            { com.misura.core.agent.ownerUtterances(turns(it)).lastOrNull() }, reply, onStep = { lastAt = now(); onStep(it) }, resume = resume,
            handedOver = if (resume != null) prev.ownWords else emptyList()).also { desk = it }
    }

    /** The Agent's onSettled with the voice joined to it. A throw on one side never keeps the other from hearing. */
    fun joined(others: (Session) -> Unit): (Session) -> Unit = { s -> runCatching { others(s) }; desk?.settled(s) }

    companion object {
        /** Misheard words must not become memory, a routine or a shortcut. Everything else keeps its card and its tap on the phone. */
        val DENIED = setOf("remember", "routine", "shortcut")
        /** How long after the last conversation a click carries it on. */
        const val RESUME_MS = 15 * 60_000L
        /** What a conversation on headphones needs from the owner; asked for in Misura settings (debug builds). */
        val NEEDED = listOf(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.BLUETOOTH_CONNECT)
        /** A conversation is on: the hidden hand may light a dark screen for its work. */
        @Volatile var running = false
    }
}
