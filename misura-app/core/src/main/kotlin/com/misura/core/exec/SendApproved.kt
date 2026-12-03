package com.misura.core.exec

import com.misura.core.agent.Agent
import com.misura.core.approval.ApprovalSource
import com.misura.core.task.Task

/**
 * The one way a waiting message card is sent, by a tap on Home or a spoken ok: the card comes back if it was put away, then each message
 * is approved for exactly the words shown or read out ([seen]: task id to digest) and executed. A null entry = that message changed or
 * was no longer waiting, so nothing of it went out by this call. Null = [before] said no. Once claimed, a send runs to a saved outcome (see [Controller.execute]).
 */
suspend fun sendApproved(agent: Agent, controller: Controller, sessionId: String, cardTaskId: String, seen: List<Pair<String, String>>,
    source: ApprovalSource = ApprovalSource.BUTTON, before: suspend () -> Boolean = { true }): List<Task?>? {
    // [before], the card brought back and every approval run on the session's queue in one piece: a correction typed on Home meanwhile
    // comes before the check (and fails it) or after the approvals (Codex re-check). False = nothing goes out.
    val approved = agent.resumeDraftThen(sessionId, cardTaskId, before) { seen.map { (id, digest) -> controller.approve(id, digest, source) != null } }.await()
        ?: return null
    return seen.mapIndexed { i, (id, _) -> if (approved[i]) controller.execute(id) else null }
}
