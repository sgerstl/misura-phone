package com.misura.phone.voice.live

import com.misura.core.agent.Agent
import com.misura.core.agent.Session
import com.misura.core.agent.TurnOrigin
import com.misura.core.voice.VoiceDesk
import kotlinx.coroutines.CoroutineScope

/** How a voice conversation reaches the Agent. [com.misura.phone.MisuraGraph] builds exactly this, and the route test drives it. */
internal class VoiceWork(private val scope: CoroutineScope, private val agent: () -> Agent, private val load: suspend (String) -> Session?,
    private val turns: suspend (String) -> List<com.misura.core.agent.Turn>) {
    @Volatile private var desk: VoiceDesk? = null

    /** A new conversation: its own session, opened by the first hand-over. One at a time. */
    fun open(reply: (String, String) -> Unit, onStep: (String) -> Unit = {}): VoiceDesk {
        desk?.close()
        return VoiceDesk(scope, { agent().start(it, TurnOrigin.OWNER, DENIED) }, { id, text -> agent().followUp(id, text, deny = DENIED) }, load, { com.misura.core.agent.ownerUtterances(turns(it)).lastOrNull() }, reply, onStep = onStep).also { desk = it }
    }

    /** The Agent's onSettled with the voice joined to it. A throw on one side never keeps the other from hearing. */
    fun joined(others: (Session) -> Unit): (Session) -> Unit = { s -> runCatching { others(s) }; desk?.settled(s) }

    companion object {
        /** Misheard words must not become memory, a routine or a shortcut. Everything else keeps its card and its tap on the phone. */
        val DENIED = setOf("remember", "routine", "shortcut")
        /** What a conversation on headphones needs from the owner; asked for in Misura settings (debug builds). */
        val NEEDED = listOf(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.BLUETOOTH_CONNECT)
        /** A conversation is on: the hidden hand may light a dark screen for its work. */
        @Volatile var running = false
    }
}
