package com.misura.phone.hands

import android.content.SharedPreferences
import com.misura.core.agent.Session
import com.misura.core.agent.Turn
import com.misura.core.agent.ownerUtterances
import com.misura.core.agent.quickReplyMiss
import com.misura.core.agent.saysName
import com.misura.core.exec.AttemptStatus
import com.misura.core.exec.TaskStore
import com.misura.core.task.Task
import com.misura.core.task.TaskState
import com.misura.phone.store.StorageCipher
import com.misura.phone.store.putSecret
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Which apps a person was reached in, learned only from confirmed sends (foundation step 4). A hint, not an identity: no chat titles
 * or chat ids are kept; the app's own chat and the card still show who it is before the go. Stored sealed (fail-closed): a store that
 * can't be read is left as it is and nothing new is written over it.
 * ponytail: one encrypted JSON value; fine for hundreds of names, split per name if it ever grows.
 */
class RouteHints(private val prefs: SharedPreferences, private val cipher: StorageCipher = StorageCipher.shared) {
    @Serializable data class Hint(val pkg: String, val count: Int, val attempts: List<String>)

    /** Null = there is a store but it can't be read now. */
    private fun all(): Map<String, List<Hint>>? {
        val raw = prefs.getString(KEY, null) ?: return emptyMap()
        val plain = cipher.decrypt(raw) ?: return null
        return runCatching { Json.decodeFromString<Map<String, List<Hint>>>(plain) }.getOrNull()
    }

    /** Apps [alias] was confirmed in, most first. */
    @Synchronized fun of(alias: String): List<Hint> = all()?.get(key(alias)).orEmpty()

    /** One confirmed send to [alias] in [pkg] by attempt [attemptId]; the same attempt counts once. False = not saved. */
    @Synchronized fun record(alias: String, pkg: String, attemptId: String): Boolean {
        val all = all() ?: return false
        val k = key(alias); val list = all[k].orEmpty()
        if (list.any { attemptId in it.attempts }) return true
        val hint = list.firstOrNull { it.pkg == pkg }?.let { it.copy(count = it.count + 1, attempts = (it.attempts + attemptId).takeLast(20)) } ?: Hint(pkg, 1, listOf(attemptId))
        return prefs.putSecret(KEY, Json.encodeToString(all + (k to (list.filter { it.pkg != pkg } + hint).sortedByDescending { it.count })), cipher)
    }

    private fun key(alias: String) = alias.trim().lowercase().replace(Regex("\\s+"), " ")
    private companion object { const val KEY = "route_hints" }
}

/**
 * Learns from a confirmed send (the controller's onSent). Only a message, only confirmed, only once per attempt, and only for a name the
 * owner said themselves in that conversation: the draft's own `alias` (draft_message's `to`), or for a message prepared in an app, the
 * one quick-reply miss of that request. Anything else teaches nothing.
 */
class RouteLearning(private val sessionFor: suspend (String) -> Session?, private val turns: suspend (String) -> List<Turn>,
    private val tasks: TaskStore, private val hints: RouteHints) {
    suspend fun sent(t: Task) {
        if (t.kind != "message" || (t.state != TaskState.DONE && t.state != TaskState.WAITING)) return
        val p = t.payload ?: return
        val pkg = p["pkg"] ?: return
        val attempt = tasks.attemptsFor(t.id).lastOrNull { it.status == AttemptStatus.CONFIRMED } ?: return
        val s = sessionFor(t.id) ?: return
        val history = turns(s.id)
        val alias = p["alias"] ?: quickReplyMiss(history, t.id) ?: return
        if (ownerUtterances(history).none { saysName(it, alias) }) return
        hints.record(alias, pkg, attempt.id)
    }
}
