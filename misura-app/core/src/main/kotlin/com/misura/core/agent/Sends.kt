package com.misura.core.agent

import com.misura.core.task.Task
import com.misura.core.task.TaskState

/**
 * Turns the model's draft into a task waiting for the user's tap (controller NEEDS_APPROVAL).
 * It never sends: only the card's Send tap approves and executes.
 */
interface Drafter {
    suspend fun draft(to: String, text: String): Draft
    /** An explicit destination must never silently fall back to another app. */
    suspend fun draft(to: String, text: String, app: String?): Draft =
        if (app == null) draft(to, text) else Draft.NoChat(to, emptyList())
    /** The draft on the card was replaced or declined: retire it if nobody tapped it yet. The task as it ended up (null = unknown): a Send that already claimed it wins. */
    suspend fun discard(taskId: String): Task?
    /** The controller still awaits a tap on this exact task. Metadata comes from its saved payload, never the model. */
    suspend fun pending(taskId: String): Draft.Ready? = null
    /** One saved group, including sent members for partial-send accounting; empty when no member needs attention. */
    suspend fun restore(taskIds: List<String>): List<Draft.Ready> = taskIds.mapNotNull { pending(it) }
    /** What became of these messages by now, as one line for the model; null = none. Read from the controller, never from history. */
    suspend fun status(taskIds: List<String>): String? = null
}

sealed interface Draft {
    /** [digest] = the saved payload's, when read from the task: what a decline must still match. */
    data class Ready(val taskId: String, val name: String, val app: String, val pkg: String? = null, val digest: String? = null) : Draft
    /**
     * No usable chat for [to]; [known] are reachable chats, newest first; [apps] are learned (label, package) pairs; [reached] = apps
     * where earlier confirmed sends to [to] went (label, package, how often), most first (foundation step 4: a hint, not an identity).
     */
    data class NoChat(val to: String, val known: List<String>, val apps: List<Pair<String, String>> = emptyList(),
        val reached: List<Triple<String, String, Int>> = emptyList()) : Draft
}

/** Read only the controller's waiting task; recovery never re-resolves a recipient or changes a payload. */
fun Task.pendingDraft(): Draft.Ready? {
    if (state != TaskState.NEEDS_APPROVAL || kind != "message") return null
    val p = payload ?: return null
    return Draft.Ready(id, p["name"] ?: return null, p["app"] ?: return null, p["pkg"], p.digest())
}

/** Latest draft-producing turn only. New steps also distinguish successive groups within a list's single turn. */
fun Session.latestDraftIds(): List<String> {
    val drafts = steps.filter { it.taskId != null }
    val last = drafts.lastOrNull() ?: return (say as? Say.Approve)?.all.orEmpty()
    val group = drafts.filter { if (last.draftGroup != null) it.draftGroup == last.draftGroup else it.turn == last.turn }
    // Legacy steps lack group ids. A saved card is a lower bound, even after every task on it was sent.
    val anchor = group.indexOfFirst { it.taskId == (say as? Say.Approve)?.taskId }
    return (if (anchor >= 0) group.drop(anchor) else group).mapNotNull { it.taskId }.distinct()
}

/** Restore only the selected group; never gather pending tasks from unrelated turns. */
suspend fun Session.pendingDraft(load: suspend (List<String>) -> List<Draft.Ready>): Say.Approve? {
    val current = say as? Say.Approve
    val ids = latestDraftIds()
    val pending = load(ids)
    val first = pending.firstOrNull() ?: return null
    if (current != null && current.all == ids) return current
    return Say.Approve(first.taskId, first.name, first.app, also = pending.drop(1).map { Say.Also(it.taskId, it.name) })
}

const val DRAFT_MESSAGE = "draft_message"
const val DISCARD_DRAFT = "discard_draft"
/** What every decline of a message card ends on: Don't, a swipe, a spoken no, discard_draft (owner, 3 Dec). */
const val LEFT_IT = "Left it."
/** A tool result key: the card stays, this line goes beside it, and the turn ends (a decline that could not retire every message). */
const val KEEPS_CARD = "keepsCard"
/** The app hand's tool name (registered by the phone app); a card tap runs it directly. */
const val USE_APP = "use_app"

private val GO = setOf("go", "send", "send it", "send them", "yes", "yes send", "yes send it", "yes send them")
private val PUNCTUATION = setOf(Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
    Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION).map { it.toInt() }.toSet()
/**
 * Whether spoken words are a go for the card in front: the whole utterance, nothing more. "Go ahead and tell her…" or
 * "no" are not. Matched here in code, so the model never decides that the user meant go.
 * Only punctuation and spacing are dropped: anything else ("send 2", a symbol) qualifies the go, so it is no go.
 */
fun isGo(said: String): Boolean =
    // By code point, so punctuation outside the basic plane counts as punctuation too (Codex P3).
    said.lowercase().codePoints().toArray().joinToString("") { c ->
        if (Character.getType(c) in PUNCTUATION || Character.isWhitespace(c) || Character.isSpaceChar(c)) " " else String(Character.toChars(c))
    }.trim().replace(Regex(" +"), " ") in GO

/**
 * A send's step as it is now. The task decides, never the saved step: waiting on the card = will, going out = working,
 * confirmed = ✓, anything that may not have gone out = ✕ (the card under it says what to do).
 * [checking] = the controller is still re-checking an uncertain send, which reads as still sending.
 */
fun Step.live(t: Task?, checking: Boolean): Step {
    if (taskId == null) return this
    val name = t?.payload?.get("name") ?: label.removePrefix("Send to ")
    val tapped = t?.history?.lastOrNull { it.to == TaskState.EXECUTING }?.at ?: startedAt // clock starts at the Send tap
    return when (t?.state) {
        null, TaskState.NEEDS_APPROVAL, TaskState.PLANNING -> copy(state = StepState.WILL, label = "Send to $name")
        TaskState.EXECUTING, TaskState.CHECKING -> copy(state = StepState.RUNNING, label = "Sending to $name", startedAt = tapped)
        TaskState.OUTCOME_UNKNOWN -> if (checking) copy(state = StepState.RUNNING, label = "Sending to $name", startedAt = tapped)
            else copy(state = StepState.FAILED, label = "Send to $name", result = "not confirmed")
        // The ✓ line carries the fact: what went out, to whom (mockup: "Sent, seen by FriendB").
        TaskState.DONE, TaskState.WAITING -> copy(state = StepState.DONE, label = "Sent to $name",
            result = t.payload?.get("content")?.let { "To $name: “$it”" }) // "Sent." above says it went out; the line says what
        TaskState.FAILED -> copy(state = StepState.FAILED, label = "Send to $name", result = "failed")
        TaskState.PARTIAL -> copy(state = StepState.FAILED, label = "Send to $name", result = "partly sent")
        TaskState.CANCELLED, TaskState.EXPIRED -> copy(state = StepState.FAILED, label = "Send to $name", result = "not sent")
    }
}

/**
 * Steps as shown: send steps follow their tasks; a will step shows only for the draft on the card now
 * (a draft that was replaced never happens, so it leaves no line, whether still pending or already discarded).
 */
fun shownSteps(steps: List<Step>, say: Say?, task: (String) -> Task?, checking: (String) -> Boolean): List<Step> {
    val current = (say as? Say.Approve)?.all.orEmpty().toSet()
    val live = steps.map { s -> s.taskId?.let { id -> s.live(task(id), checking(id)) } ?: s }
        .filter { s -> s.taskId == null || s.taskId in current || (s.state != StepState.WILL && task(s.taskId)?.state != TaskState.CANCELLED) }
    // The card already shows every message on it (who, where, the exact words), one or several: a line per message saying
    // it waits would repeat the card. Once sent, each message has its own ✓ or ✕ line.
    // (Only drafts: a tool's own waiting line, taskId null, always shows; it carries the goal its card is about.)
    return live.filterNot { it.state == StepState.WILL && it.taskId in current }
}

/** How the Agent tells the model that a person has no quick-reply chat. */
internal fun quickReplyMissed(to: String) = "\"$to\" can't be reached by a quick reply"
/** The field of a draft_message result that names who had no quick-reply chat: read as data, never parsed from the words (Codex P2). */
const val QUICK_REPLY_MISS = "quickReplyMiss"

/**
 * The person a message prepared in an app was for, when this request first missed them by quick reply: the one such miss between the
 * owner's last words and the use_app result that made task [taskId] (earlier results of the same turn count; Codex P2). Several misses,
 * or none: null (nothing is guessed).
 */
fun quickReplyMiss(turns: List<Turn>, taskId: String): String? {
    fun obj(o: kotlinx.serialization.json.JsonObject?, k: String) = o?.get(k) as? kotlinx.serialization.json.JsonObject
    fun str(o: kotlinx.serialization.json.JsonObject?, k: String) = (o?.get(k) as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
    fun responses(t: Turn) = (t.content["parts"] as? kotlinx.serialization.json.JsonArray).orEmpty()
        .mapNotNull { (it as? kotlinx.serialization.json.JsonObject)?.get("functionResponse") as? kotlinx.serialization.json.JsonObject }
    fun prepares(r: kotlinx.serialization.json.JsonObject) = str(obj(obj(r, "response"), "prepared"), "taskId") == taskId
    val atTurn = turns.indexOfFirst { t -> responses(t).any(::prepares) }
    if (atTurn < 0) return null
    val since = turns.subList(0, atTurn).indexOfLast { it.role == "user" && it.origin == TurnOrigin.OWNER && it.ownerWords() != null }
    val window = turns.subList(since + 1, atTurn + 1).flatMap(::responses).takeWhile { !prepares(it) }
    return window.filter { str(it, "name") == DRAFT_MESSAGE }.mapNotNull { str(obj(it, "response"), QUICK_REPLY_MISS) }.distinct().singleOrNull()
}

/** [alias] appears in [words] as whole words, any case (Unicode lowercasing, so "ÉLODIE" says "élodie"; Codex P3). */
fun saysName(words: String, alias: String): Boolean = alias.isNotBlank() &&
    Regex("(^|[^\\p{L}\\p{N}])" + Regex.escape(alias.trim().lowercase()) + "($|[^\\p{L}\\p{N}])").containsMatchIn(words.lowercase())
