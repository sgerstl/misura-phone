package com.misura.phone.voice.live

import com.misura.core.agent.Agent
import com.misura.core.agent.Say
import com.misura.core.agent.Session
import com.misura.core.approval.ApprovalSource
import com.misura.core.exec.Controller
import com.misura.core.exec.sendApproved
import com.misura.core.task.Task
import com.misura.core.task.TaskState
import com.misura.core.voice.Readback
import com.misura.core.voice.VOICE_CHANGED
import com.misura.core.voice.VoiceSends
import com.misura.core.voice.sentLine

/** A waiting message card, read out from the saved tasks (never the model's words) and sent through the same path as the card's tap. */
internal class VoiceCardSends(private val agent: () -> Agent, private val controller: () -> Controller,
    private val task: suspend (String) -> Task?, private val load: suspend (String) -> Session?) : VoiceSends {

    override suspend fun readback(s: Session): Readback? {
        val card = s.say as? Say.Approve ?: return null
        val items = card.all.map { id ->
            val t = task(id)?.takeIf { it.state == TaskState.NEEDS_APPROVAL } ?: return null
            val p = t.payload ?: return null
            Readback.Item(id, p.digest(), p["name"] ?: return null, p["app"] ?: card.app, p["content"] ?: return null)
        }
        return if (items.isEmpty()) null else Readback(s.id, s.revision, card.taskId, items)
    }

    override suspend fun send(r: Readback): String {
        // The whole group exactly as read out, checked before the first message is claimed: a second one that changed must not let the
        // first go alone (Codex audit P2). The controller checks each digest again under its task lock.
        val now = load(r.sessionId)?.let { readback(it) }
        if (now != r) return VOICE_CHANGED
        val went = sendApproved(agent(), controller(), r.sessionId, r.cardTaskId, r.items.map { it.taskId to it.digest }, ApprovalSource.VOICE)
        return sentLine(r.items.zip(went) { i, t -> i.name to t?.state })
    }
}
