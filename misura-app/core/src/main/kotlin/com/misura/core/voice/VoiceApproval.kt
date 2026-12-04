package com.misura.core.voice

/** How long a tapped go on Home can be taken back before anything leaves. */
const val UNDO_MS = 3_000L

/** One message waiting for the owner's go, as its task saved it (never the card's or a model's words). */
data class Waiting(val taskId: String, val digest: String, val name: String, val app: String, val text: String)

/** What the voice is asked to read out for [msgs], built by code: who, where, the exact words, the question. */
fun readback(msgs: List<Waiting>): String =
    msgs.joinToString(" ") { "Message to ${it.name} on ${it.app}: \"${it.text}\"." } + if (msgs.size == 1) " Send it?" else " Send them?"

/** Case, punctuation and spacing dropped; everything else kept (the same rule as Home's spoken go). */
internal fun plain(s: String): String = s.lowercase().codePoints().toArray().joinToString("") { c ->
    if (Character.getType(c) in PUNCT || Character.isWhitespace(c) || Character.isSpaceChar(c)) " " else String(Character.toChars(c))
}.trim().replace(Regex(" +"), " ")
private val PUNCT = setOf(Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
    Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION).map { it.toInt() }.toSet()

private val YES = setOf("yes", "yeah", "yep", "ok", "okay", "sure", "send", "send it", "send them", "go", "go ahead", "do it", "yes send it", "yes send them",
    "yes please", "ja", "schick es", "senden", "ja senden")
private val NO = setOf("no", "nope", "stop", "don t", "dont", "don t send", "dont send", "do not send", "cancel", "no don t", "nein", "stopp", "nicht senden")

/** A whole utterance that is only a yes (true) or only a no (false); anything else is null. */
fun yesOrNo(utterance: String): Boolean? = when (plain(utterance)) { in YES -> true; in NO -> false; else -> null }

