package com.misura.core.voice

import com.misura.core.exec.Controller
import com.misura.core.exec.TaskStore
import com.misura.core.task.TaskState
import kotlinx.coroutines.delay

/** What a voice conversation may do with messages waiting on a card. Every effect goes through the controller, as Home's Send does. */
interface VoiceSends {
    /** The messages among [taskIds] still waiting for a go, from their tasks. */
    suspend fun waiting(taskIds: List<String>): List<Waiting>
    /** Approves exactly what was read out (its digest) and sends it: Home's Send. A changed or already handled task is left alone. */
    suspend fun send(msgs: List<Waiting>)
    /** A spoken no: retires the drafts that still wait (owner rule: "don't send" = discard). */
    suspend fun discard(msgs: List<Waiting>)
    /** What happened to these messages, in a few words from their tasks; waits a while for sends still running. */
    suspend fun outcome(msgs: List<Waiting>): String
}

/** The controller behind [VoiceSends]. */
class ControllerVoiceSends(private val tasks: TaskStore, private val controller: Controller, private val clock: () -> Long = System::currentTimeMillis,
    private val settleMs: Long = 20_000) : VoiceSends {
    override suspend fun waiting(taskIds: List<String>) = taskIds.mapNotNull { id -> tasks.load(id)?.takeIf { it.state == TaskState.NEEDS_APPROVAL && it.kind == "message" } }
        .mapNotNull { t -> val p = t.payload ?: return@mapNotNull null
            Waiting(t.id, p.digest(), p["name"] ?: return@mapNotNull null, p["app"] ?: return@mapNotNull null, p["content"] ?: return@mapNotNull null) }

    override suspend fun send(msgs: List<Waiting>) { for (m in msgs) controller.approve(m.taskId, m.digest)?.let { controller.execute(m.taskId) } }

    override suspend fun discard(msgs: List<Waiting>) { for (m in msgs) controller.discard(m.taskId) }

    override suspend fun outcome(msgs: List<Waiting>): String {
        val end = clock() + settleMs
        var states = msgs.map { tasks.load(it.taskId)?.state }
        // Running sends, and uncertain ones the controller is still checking (Codex P2), are waited for, up to [settleMs].
        fun busy() = msgs.zip(states).any { (m, s) -> s == TaskState.EXECUTING || s == TaskState.CHECKING || s == TaskState.OUTCOME_UNKNOWN && controller.isChecking(m.taskId) }
        while (busy() && clock() < end) { delay(250); states = msgs.map { tasks.load(it.taskId)?.state } }
        return outcomeLine(msgs.map { it.name }.zip(states))
    }
}

/** The real state of each message, said once: all the same in one word, else per person (Codex audit P2: a mixed batch is never "sent"). */
fun outcomeLine(each: List<Pair<String, TaskState?>>): String {
    fun word(s: TaskState?) = when (s) {
        TaskState.DONE, TaskState.WAITING -> "Sent"
        TaskState.CANCELLED, TaskState.EXPIRED, TaskState.NEEDS_APPROVAL, TaskState.PLANNING, TaskState.FAILED, null -> "Not sent"
        else -> "Not confirmed" // EXECUTING, CHECKING, OUTCOME_UNKNOWN, PARTIAL: it may have gone out
    }
    val words = each.map { (name, s) -> name to word(s) }
    val all = words.map { it.second }.distinct()
    if (all.size == 1) return when (all.single()) { "Sent" -> "Sent."; "Not sent" -> "Not sent."; else -> "I couldn't confirm it went out." }
    return words.joinToString(" ") { (name, w) -> "$w to $name." }
}
