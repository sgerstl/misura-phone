package com.misura.core.agent

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable enum class SessionStatus { THINKING, IDLE, FAILED }

/** One conversation with the agent. [revision] goes up whenever [places], [items] or [say] change (what a tap was based on). */
@Serializable
data class Session(
    val id: String, val status: SessionStatus, val revision: Int, val createdAt: Long,
    val steps: List<Step> = emptyList(), val places: Places? = null, val say: Say? = null, val items: Items? = null,
    /** Rows written before the step-stream refactor kept a model-painted card here; [upgraded] turns it into [say]. */
    @SerialName("card") val legacyCard: JsonObject? = null,
    /** Hidden from home, still kept in Earlier. New words clear this. */
    val dismissedAt: Long? = null,
    val pendingCalls: PendingCalls? = null,
    /** A later answer alongside a still-pending approval card. The card remains [say]; speech and screen keep this answer too. */
    val approvalAnswer: Say.Answer? = null,
    /** Non-gated follow-up question or problem beside a pending message; never another approval. */
    val approvalAside: Say? = null,
)

/** Durable evidence until the ordered result turn is appended. Older sessions have no evidence. */
@Serializable data class PendingCalls(val started: Int = 0, val outcomes: List<JsonObject> = emptyList())

fun Session.upgraded(): Session {
    val c = legacyCard ?: return this
    fun f(k: String) = (c[k] as? JsonPrimitive)?.content
    val say = when (f("type")) {
        "text" -> f("line")?.let { Say.Answer(it) }
        "problem" -> f("line")?.let { Say.Problem(it) }
        "choices", "map" -> f("title")?.let { Say.Answer(it) }
        else -> null
    } ?: Say.Answer("Older answer")
    return copy(say = say, legacyCard = null)
}

/**
 * Who put a user turn's text there. Code sets it when it writes the turn; it lives outside [Turn.content], so the model never sees
 * or writes it. Only [OWNER] is the owner's own typed or spoken words in this conversation (start from the field or voice, follow-up,
 * words a running step took). A saved shortcut's or a routine's prompt, a debug ask and the app's own turns (card taps, sent notes)
 * are not: their text may have been written by the model in an earlier conversation.
 */
enum class TurnOrigin { OWNER, SHORTCUT, ROUTINE, DEBUG, APP }

/** One Gemini `Content` object, kept verbatim (thoughtSignature included). [origin]: see [TurnOrigin]; null on model turns, tool responses and turns stored before it existed. */
@Serializable data class Turn(val role: String, val content: JsonObject, val origin: TurnOrigin? = null,
    /** Tools the turn these words began may not use (said by voice); kept so trying the same words again is limited the same way. */
    val deny: Set<String> = emptySet(),
    /** The words came by voice (a voice conversation's hand-over), never from "a call is open": a typed Home turn is false. Kept like [deny], so Try again and card taps go on as they were. */
    val voice: Boolean = false)

data class ToolSpec(val name: String, val description: String, val parameters: JsonObject)
/** [id] is the model's own call id; null when the model gave none (then none goes back on the wire). */
data class ToolCall(val id: String?, val name: String, val args: JsonObject)

/** What one model call cost, as numbers only: tokens the model reported, the request's size, and ms from sending to the full answer (token fetch separate). */
data class Usage(val prompt: Int, val out: Int, val thoughts: Int, val cached: Int, val bytes: Int, val ms: Long, val tokenMs: Long = 0) {
    fun line() = "tok prompt=$prompt out=$out think=$thoughts cached=$cached bytes=$bytes api=${ms}ms auth=${tokenMs}ms"
}

sealed interface BrainReply {
    val content: JsonObject
    val usage: Usage?
    data class Calls(override val content: JsonObject, val calls: List<ToolCall>, override val usage: Usage? = null) : BrainReply
    data class Text(override val content: JsonObject, val text: String, override val usage: Usage? = null) : BrainReply
}

/** [code] is what users and logs see (HTTP status, "network"…); [message] can echo the user's words, so it stays internal. */
class BrainError(message: String, val auth: Boolean = false, val code: String = "error") : Exception(message)

/** Worth one more try: the network dropped (the model's or the sign-in's, "google_oauth_network") or the provider had a 5xx. Sign-in and other 4xx answers are not blips. */
val BrainError.blip get() = !auth && (code.endsWith("network") || (code.toIntOrNull() ?: 0) >= 500)

/** Runs one model call, again after 1.5 s and 4 s while it [blip]s (as hosted-model clients do). Only for calls that have no
 *  effect of their own: nothing has run when the call fails. A timeout is not a blip and is not repeated. */
suspend fun <T> retryBlips(block: suspend () -> T): T {
    for (wait in longArrayOf(1_500, 4_000)) try { return block() } catch (e: BrainError) { if (!e.blip) throw e; kotlinx.coroutines.delay(wait) }
    return block()
}

/** Stands in for an app package on a step that worked on the web, not in an app: the step shows the search icon. */
const val WEB = "web"
/** Same, for a step that wrote to or took from Misura's own notes. */
const val NOTE = "note"
/** The notebook tool's name, and the reserved argument code puts on its calls ("voice" | "typed", from the turn's own flag; whatever the model wrote there is replaced). */
const val NOTE_TOOL = "note"
const val NOTE_VIA = "NOTE_VIA"
/** The isolated owner-ask call's one-field yes/no tool ([Agent]). */
const val OWNER_ASKED_TOOL = "owner_asked"
internal val OWNER_ASKED = ToolSpec(OWNER_ASKED_TOOL, "Say whether the owner, in their own latest words, asked for this. asked = true only for a clear yes; any doubt is false.", schema("asked" to "boolean", required = listOf("asked")))

interface Brain { suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply }
/**
 * Which session a tool call runs for. The agent puts it in the coroutine context around every tool run ([Agent]), so a tool that keeps state
 * between calls (UseApp's parked screen) can tell whose it is without every tool's signature changing. Null (a call made outside the agent) = nobody's.
 */
class RunningFor(val session: String) : kotlin.coroutines.AbstractCoroutineContextElement(RunningFor) { companion object Key : kotlin.coroutines.CoroutineContext.Key<RunningFor> }

interface Tool {
    val spec: ToolSpec
    suspend fun run(args: JsonObject): JsonObject
    /** Same, for tools that take a while: [note] puts what the tool is doing right now on its step line. */
    suspend fun run(args: JsonObject, note: suspend (String) -> Unit): JsonObject = run(args)
    /** The step line while it runs ("Searching bibimbap in Kreuzberg"): plain words, never the tool's name. */
    fun label(args: JsonObject): String
    /** One-line result once done ("6 places found"), or null. */
    fun summary(result: JsonObject): String?
    /** Package of the app this tool works through; its step shows that app's mark. */
    val app: String? get() = null
    /** For a tool that works through whichever app the call names. */
    fun appFor(args: JsonObject): String? = app
    /** This tool hands things over that nobody can confirm ([doneLine]): an answer in the same model reply was written before the outcome and is not shown. */
    val handsOver: Boolean get() = false
    /** Set when [result] handed something over that nobody can confirm: code says this line, the model never words it, and the same call is refused for the rest of the turn. */
    fun doneLine(result: JsonObject): String? = null
    /** What makes two calls the same hand-over, however the model wrote them. */
    fun effectKey(args: JsonObject): String = args.toString()
    /** The app that got it: unless the model said more is left, use_app on it is refused for the rest of the turn. */
    fun effectApp(result: JsonObject): String? = null
    /** Acts only on the user's own word (it writes memory): refused once another tool brought outside text into the same turn. */
    val userOnly: Boolean get() = false
    /** Writes only when the owner, in their own latest words, asked for it ([ownerAction]): code checks with an isolated model call and the turn's origin before [run]. Unlike [userOnly], the text may come from the whole conversation. */
    val ownerRequest: Boolean get() = false
    /** Object of [ownerAction] in the isolated owner-request check; code-owned, never outside text. */
    val ownerSubject: String get() = "a note"
    /** With [ownerRequest]: what the owner must have asked for in this call ("add", "edit", "delete"); null = this call needs no ask (a read). */
    fun ownerAction(args: JsonObject): String? = null
    /**
     * Words the user said while this tool is running. True = the tool took them and carries on from where it is;
     * false = it can't (the default): then the running work is stopped and the words start a new turn.
     */
    fun steer(text: String): Boolean = false
}

interface SessionStore {
    suspend fun load(id: String): Session?
    suspend fun save(s: Session)
    suspend fun turns(id: String): List<Turn>
    suspend fun append(id: String, t: Turn)
    suspend fun delete(id: String)
    suspend fun recent(limit: Int): List<Session>
    /** The task's first line: the first readable user turn with text. Stores may read less than the whole history to find it. */
    suspend fun firstText(id: String): String? = firstText(turns(id))
}

/** The text parts of a turn. */
fun turnTexts(t: Turn): List<String> = (t.content["parts"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.content }

/** The first thing you said: the first user turn that has text. */
fun firstText(turns: List<Turn>): String? = turns.firstOrNull { isFirstText(it) }?.let { turnTexts(it).first() }

/** The one predicate every first-line lookup uses (the in-memory list and the store that reads turn by turn). */
fun isFirstText(t: Turn): Boolean = t.role == "user" && turnTexts(t).isNotEmpty()
