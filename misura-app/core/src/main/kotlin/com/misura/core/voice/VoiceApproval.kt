package com.misura.core.voice

import com.misura.core.agent.Session
import com.misura.core.task.TaskState

/**
 * A waiting message card as code reads it out on the headset: exactly what a spoken ok approves. [revision] and each item's digest are
 * checked again right before the send; anything changed means nothing is sent.
 */
data class Readback(val sessionId: String, val revision: Int, val cardTaskId: String, val items: List<Item>) {
    data class Item(val taskId: String, val digest: String, val name: String, val app: String, val content: String)

    /** What the voice is asked to say, word for word. Who, where and the exact words, then how to answer. */
    fun text(): String {
        val apps = items.map { it.app }.distinct()
        val lines = if (items.size == 1) items.single().let { "Message to ${it.name} on ${it.app}: \"${it.content}\"." }
            else "Messages on ${apps.joinToString(" and ")}. " + items.joinToString(" ") { "To ${it.name}${if (apps.size > 1) " on ${it.app}" else ""}: \"${it.content}\"." }
        return "Read this out word for word: $lines Say send, and it goes in ten seconds. Say stop to keep it."
    }

    /** The voice said every recipient, app and message in full (its own transcript of what it generated). */
    fun saidIn(said: String): Boolean {
        val s = norm(said)
        return items.all { s.contains(norm(it.name)) && s.contains(norm(it.app)) && s.contains(norm(it.content)) }
    }
}

/** What reads a card out and sends it: built by the phone app over the task store and the controller. */
interface VoiceSends {
    /** The card's messages when every one of them still waits for approval with its saved words; null otherwise. */
    suspend fun readback(s: Session): Readback?
    /** Sends exactly [r] when nothing changed since it was read out; returns the line the voice says about the outcome. */
    suspend fun send(r: Readback): String
}

/**
 * Lowercase words and numbers. Punctuation goes, except a point, comma or colon between digits: "1.5" is not "15" (Codex audit).
 * Quotes and apostrophes go entirely, so "don't" reads "dont".
 */
fun norm(text: String): String {
    val t = text.lowercase().replace(Regex("[\"'“”‘’]"), "")
    val b = StringBuilder()
    for ((i, c) in t.withIndex()) {
        val keep = c.isLetterOrDigit() || (c in ".,:" && t.getOrNull(i - 1)?.isDigit() == true && t.getOrNull(i + 1)?.isDigit() == true)
        b.append(if (keep) c else ' ')
    }
    return b.toString().trim().replace(Regex(" +"), " ")
}

// Narrower than Home's go ([com.misura.core.agent.isGo]): on a headset a bare "yes" or "go" answers too much else (Codex audit).
private val OK = setOf("ok", "okay", "send", "send it", "send them", "ok send", "ok send it", "okay send it", "ok send them", "okay send them")
private val STOP = setOf("stop", "cancel", "undo", "wait", "no", "dont", "dont send", "dont send it", "stop it", "no stop", "keep it")

/** The whole utterance is a spoken ok, matched in code: the voice model never decides that the owner approved. */
fun isVoiceOk(said: String) = norm(said) in OK
fun isVoiceStop(said: String) = norm(said) in STOP

/** What the voice says once a send ran. Uncertain is never "sent" and never "not sent": nothing is sent again by itself. */
fun sentLine(results: List<Pair<String, TaskState?>>): String {
    fun names(of: List<Pair<String, TaskState?>>) = of.map { it.first }.distinct().joinToString(" and ")
    val sent = results.filter { it.second == TaskState.DONE || it.second == TaskState.WAITING }
    val notSent = results.filter { it.second in setOf(TaskState.FAILED, TaskState.CANCELLED, TaskState.EXPIRED, TaskState.NEEDS_APPROVAL) }
    val changed = results.filter { it.second == null }
    val unsure = results - sent.toSet() - notSent.toSet() - changed.toSet()
    return listOfNotNull(
        sent.takeIf { it.isNotEmpty() }?.let { "Sent to ${names(it)}." },
        changed.takeIf { it.isNotEmpty() }?.let { "The message to ${names(it)} changed meanwhile, so it was not sent." },
        notSent.takeIf { it.isNotEmpty() }?.let { "The message to ${names(it)} did not go out." },
        unsure.takeIf { it.isNotEmpty() }?.let { "I can't tell yet whether the message to ${names(it)} went. Check the phone before sending it again." },
    ).joinToString(" ").ifEmpty { "Nothing was sent." }
}

const val VOICE_UNDO_MS = 10_000L
const val VOICE_STOPPED = "Stopped. It is still waiting on the phone."
const val VOICE_CHANGED = "It changed meanwhile, so I did not send it. Check it on the phone."
