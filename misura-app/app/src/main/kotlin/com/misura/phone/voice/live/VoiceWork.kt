package com.misura.phone.voice.live

import com.misura.core.agent.Agent
import com.misura.core.agent.Session
import com.misura.core.agent.TurnOrigin
import com.misura.core.voice.Transcript
import com.misura.core.voice.VoiceDesk
import kotlinx.coroutines.CoroutineScope

/** How a voice conversation reaches the Agent. [com.misura.phone.MisuraGraph] builds exactly this, and the route test drives it. */
internal class VoiceWork(private val scope: CoroutineScope, private val agent: () -> Agent, private val load: suspend (String) -> Session?,
    private val turns: suspend (String) -> List<com.misura.core.agent.Turn>, private val now: () -> Long = System::currentTimeMillis,
    /** Who the owner is (briefing and notes) and the head of their files' index, for the voice's own prompt; null = none. Debug builds only. */
    private val about: () -> String? = { null }, private val index: () -> String? = { null },
    /** What a spoken yes may send, through the controller (foundation step 3b); null = no spoken go. */
    private val sends: () -> com.misura.core.voice.VoiceSends? = { null }) {
    @Volatile private var desk: VoiceDesk? = null
    /** What the voice is told when its socket opens: [VOICE_PROMPT] with who the owner is, made afresh by each [open]. The codec reads it. */
    @Volatile var instructions: String = VOICE_PROMPT; private set
    /** When the last conversation last handed over or answered. */
    @Volatile private var lastAt = 0L

    /**
     * A conversation, one at a time. Within [RESUME_MS] of the last one it carries on that one's session, so a second click (2 Dec walk:
     * music had ended the first) keeps the place, the route and what was said; otherwise its own session, opened by the first hand-over.
     * The Agent sees the earlier turns and their results, so nothing done already runs again.
     * ponytail: no "new conversation" command; add one if a carried-on session ever gets in the way. A click while the first hand-over is
     * still opening its session (seconds) starts a new one; hand the pending start over here if that ever shows up (Codex P2, accepted).
     */
    fun open(reply: com.misura.core.voice.VoiceSpeaker, onStep: (String) -> Unit = {}): VoiceDesk {
        val prev = desk; prev?.close()
        // The last conversation was active until its last hand-over, answer or line said on either side: a brainstorm with no hand-over
        // (no session yet) is a conversation too (Codex P2).
        val active = prev != null && now() - maxOf(lastAt, prev.transcript.changedAt ?: Long.MIN_VALUE) < RESUME_MS
        val resume = prev?.sessionId?.takeIf { active }
        if (active) onStep("carries on the last conversation")
        // A memory that cannot be read leaves the voice without it, never without a conversation.
        instructions = voicePrompt(runCatching { about() }.getOrNull(), runCatching { index() }.getOrNull())
        // Both sides of the talk, kept with the last conversation whether or not it has a session: a click within RESUME_MS carries it on.
        val transcript = if (active) prev!!.transcript.also { it.carry() } else Transcript(now)
        return VoiceDesk(scope, { text, context -> agent().start(text, TurnOrigin.OWNER, DENIED, voice = true, context = context) },
            { id, text, context -> agent().followUp(id, text, deny = DENIED, voice = true, context = context) }, load,
            { com.misura.core.agent.ownerUtterances(turns(it)).lastOrNull() }, reply, onStep = { lastAt = now(); onStep(it) }, resume = resume,
            handedOver = if (resume != null) prev.ownWords else emptyList(), transcript = transcript,
            waitingForApproval = { agent().awaitingApproval(it) }, sends = sends(),
            // A spoken no is the card's Don't: the same decline, for exactly the messages read out.
            decline = { id, expected -> agent().declineDraft(id, expected).await() },
            carried = if (active) prev!!.unanswered else emptyMap(), carriedThreads = if (active) prev!!.threadList else emptyMap()).also { desk = it }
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
