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
import com.misura.core.voice.VOICE_STOPPED
import com.misura.core.voice.VoiceSends
import com.misura.core.voice.sentLine

/** A waiting message card, read out from the saved tasks (never the model's words) and sent through the same path as the card's tap. */
internal class VoiceCardSends(private val agent: () -> Agent, private val controller: () -> Controller,
    private val task: suspend (String) -> Task?, private val load: suspend (String) -> Session?) : VoiceSends {

    override suspend fun readback(s: Session): Readback? {
        // Busy with a newer request, or a question beside the card: the card is not what is open now (Codex review P1).
        if (s.status == com.misura.core.agent.SessionStatus.THINKING || s.approvalAside != null) return null
        val card = s.say as? Say.Approve ?: return null
        val items = card.all.map { id ->
            val t = task(id)?.takeIf { it.state == TaskState.NEEDS_APPROVAL } ?: return null
            val p = t.payload ?: return null
            Readback.Item(id, p.digest(), p["name"] ?: return null, p["app"] ?: card.app, p["content"] ?: return null)
        }
        return if (items.isEmpty()) null else Readback(s.id, s.revision, card.taskId, items)
    }

    override suspend fun send(r: Readback, claim: () -> Boolean): String {
        // The whole group exactly as read out, checked before the first message is claimed: a second one that changed must not let the
        // first go alone (Codex audit P2). Checked again after the session's queue (a tap or a new request on Home may come first), then
        // the claim; the controller checks each digest again under its task lock.
        suspend fun same() = load(r.sessionId)?.let { readback(it) } == r
        // What each message is now: one not approved by this send may have gone out from the phone meanwhile (Codex review P1).
        suspend fun asNow(went: List<Task?>?) = sentLine(r.items.mapIndexed { n, i -> i.name to (went?.getOrNull(n)?.state ?: task(i.taskId)?.state?.takeIf { it != TaskState.NEEDS_APPROVAL }) })
        if (!same()) return asNow(null).takeIf { r.items.any { task(it.taskId)?.state.let { s -> s != null && s != TaskState.NEEDS_APPROVAL } } } ?: VOICE_CHANGED
        var stopped = false
        // Checked once more on the session's queue, and claimed there, in one piece with the approvals.
        val went = sendApproved(agent(), controller(), r.sessionId, r.cardTaskId, r.items.map { it.taskId to it.digest }, ApprovalSource.VOICE) {
            same() && (claim() || false.also { stopped = true })
        } ?: return if (stopped) VOICE_STOPPED else asNow(null).takeIf { r.items.any { task(it.taskId)?.state.let { s -> s != null && s != TaskState.NEEDS_APPROVAL } } } ?: VOICE_CHANGED
        return asNow(went)
    }
}
