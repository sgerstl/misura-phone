package com.misura.phone.voice.live

import com.misura.core.voice.VoiceEvent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Gemini Live on Vertex with the phone's own service account. No API-key route: Google documents that key only inside the URL.
 * The EU multi-region host; [token] is read when the socket opens.
 */
internal class GeminiVoice(private val token: () -> String, private val project: String,
    /** Read when the socket opens: the prompt with who the owner is ([voicePrompt]). */
    private val instructions: () -> String = { VOICE_PROMPT }) : VoiceCodec {
    init { require(project.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))) { "project" } }
    override val url = "wss://aiplatform.eu.rep.googleapis.com/ws/google.cloud.aiplatform.v1beta1.LlmBidiService/BidiGenerateContent"
    override fun headers() = mapOf("Authorization" to "Bearer ${token()}", "x-goog-user-project" to project)
    private var item = 0
    private val words = StringBuilder()
    private var speaking = false
    private var cut = false
    /** The voice's own turn: its audio plays under this id, so a cut tells which words were talked over. Per socket: a carried-on
     *  transcript holds the last socket's ids, which a new socket must not reuse (Codex P2). */
    private val socket = java.util.UUID.randomUUID().toString().take(8)
    private var turn = 0
    private val turnId get() = "$socket-o$turn"
    private val spoken = StringBuilder()
    /** The voice's words of this turn so far, under the turn's id. */
    private fun spokenSoFar(): List<VoiceEvent> = spoken.toString().trim().let { w -> if (w.isEmpty()) emptyList() else listOf(VoiceEvent.Said(turnId, w)) }
    /** The turn is over: its words once more (late ones of a cut turn update that same line), and the next turn gets a new id. */
    private fun closeSpoken(): List<VoiceEvent> = spokenSoFar().also { spoken.setLength(0); turn++ }
    /** The server tells no start or end of the owner's speech: the first transcript piece or an interruption starts it, the voice's own move ends it.
     *  Words not yet transcribed while the voice is silent stay unseen (limit). */
    private fun started() = if (speaking) emptyList() else { speaking = true; listOf(VoiceEvent.SpeechStarted) }
    private fun stopped() = if (!speaking) emptyList() else { speaking = false; listOf(VoiceEvent.SpeechStopped) }

    override fun setup() = buildJsonObject {
        putJsonObject("setup") {
            put("model", "projects/$project/locations/eu/publishers/google/models/$MODEL")
            putJsonObject("generationConfig") { putJsonArray("responseModalities") { add("AUDIO") } }
            putJsonObject("inputAudioTranscription") {}
            putJsonObject("outputAudioTranscription") {}
            // Closest documented control to rejecting noise starts. LOW is also the service default;
            // Vertex Live exposes no OpenAI-style input noise-reduction filter here.
            putJsonObject("realtimeInputConfig") {
                putJsonObject("automaticActivityDetection") { put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW") }
            }
            putJsonObject("systemInstruction") { putJsonArray("parts") { addJsonObject { put("text", instructions()) } } }
            putJsonArray("tools") { addJsonObject { putJsonArray("functionDeclarations") { addJsonObject {
                put("name", DO_WORK); put("description", DO_WORK_IS); putJsonObject("parameters") { put("type", "OBJECT"); putJsonObject("properties") { putJsonObject(THREAD) { put("type", "INTEGER"); put("description", THREAD_IS) }; putJsonObject(WORDS) { put("type", "STRING"); put("description", WORDS_IS) } } }
            } } } }
        }
    }.toString()

    override fun audio(pcm: ByteArray) = buildJsonObject {
        putJsonObject("realtimeInput") { putJsonObject("audio") { put("mimeType", "audio/pcm;rate=$VOICE_RATE"); put("data", b64(pcm)) } }
    }.toString()

    /** WHEN_IDLE: the server waits until nobody is talking. */
    override fun result(callId: String, text: String) = listOf(buildJsonObject {
        putJsonObject("toolResponse") { putJsonArray("functionResponses") { addJsonObject {
            put("id", callId); put("name", DO_WORK); putJsonObject("response") { put("result", text); put("scheduling", "WHEN_IDLE") }
        } } }
    }.toString())

    /** No call to answer: a turn of text, and the voice speaks to it. */
    override fun tell(text: String) = content(text, true)
    /** An open turn: the server waits for more before it speaks (ponytail: not yet heard on the phone; Gemini is the second voice). */
    override fun note(text: String) = content(text, false)
    private fun content(text: String, complete: Boolean) = listOf(buildJsonObject {
        putJsonObject("clientContent") { putJsonArray("turns") { addJsonObject { put("role", "user"); putJsonArray("parts") { addJsonObject { put("text", text) } } } }; put("turnComplete", complete) }
    }.toString())

    /** The server drops the rest by itself. */
    override fun interrupted(itemId: String, playedMs: Long) = emptyList<String>()
    override fun due() = emptyList<String>()

    /** The server marks no transcript as final. A tool call or the end of the turn closes the words so far (they came first in every run of 30 Nov; not documented). */
    private fun closeWords() = words.toString().let { w -> words.setLength(0); if (w.isBlank()) emptyList() else listOf(VoiceEvent.Heard("g${item++}", w, true)) }

    override fun parse(message: String) = readVoice(message) { m -> buildList {
        if ("setupComplete" in m) add(VoiceEvent.Ready)
        m.obj("serverContent")?.let { s ->
            val audio = s.obj("modelTurn")?.arr("parts").orEmpty().mapNotNull { (it as? JsonObject)?.obj("inlineData")?.str("data") }
            // New audio after a cut is the next turn: the cut one is over (its words close under its own id first).
            if (cut && audio.isNotEmpty()) { cut = false; addAll(closeSpoken()) }
            s.obj("inputTranscription")?.str("text")?.let { addAll(started()); words.append(it); add(VoiceEvent.Heard("g$item", it, false)) }
            s.obj("outputTranscription")?.str("text")?.let { spoken.append(it) }
            // Playback stops at once; the cut turn keeps its id until its own end, so late words still land on it.
            if (s.flag("interrupted")) { cut = true; addAll(spokenSoFar()); addAll(started()); add(VoiceEvent.Interrupted) }
            audio.forEach { add(VoiceEvent.Audio(turnId, unb64(it))) }
            // The end of a turn that was cut short is not an answer to the words that cut it.
            if (s.flag("turnComplete")) { if (cut) { cut = false; addAll(closeSpoken()) } else { addAll(closeSpoken()); addAll(closeWords()); addAll(stopped()); add(VoiceEvent.SpeechDone) } }
        }
        m.obj("toolCall")?.arr("functionCalls")?.mapNotNull { it as? JsonObject }?.filter { it.str("name") == DO_WORK }
            ?.mapNotNull { c -> c.str("id")?.let { VoiceEvent.HandOver(it, (c.obj("args")?.get(THREAD) as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()?.toInt(), c.obj("args")?.str(WORDS)) } }?.takeIf { it.isNotEmpty() }?.let { calls ->
            if (cut) addAll(closeSpoken())
            cut = false
            addAll(closeWords()); addAll(stopped()); addAll(calls)
        }
        m.obj("toolCallCancellation")?.arr("ids")?.let { ids -> add(VoiceEvent.Cancelled(ids.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content })) }
    } }
    private fun JsonObject.flag(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"

    override fun toString() = "GeminiVoice"
    private companion object { const val MODEL = "gemini-3.8-live" }
}
