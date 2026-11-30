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
internal class GeminiVoice(private val token: () -> String, private val project: String) : VoiceCodec {
    init { require(project.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))) { "project" } }
    override val url = "wss://aiplatform.eu.rep.googleapis.com/ws/google.cloud.aiplatform.v1beta1.LlmBidiService/BidiGenerateContent"
    override fun headers() = mapOf("Authorization" to "Bearer ${token()}", "x-goog-user-project" to project)
    private var item = 0
    private val words = StringBuilder()

    override fun setup() = buildJsonObject {
        putJsonObject("setup") {
            put("model", "projects/$project/locations/eu/publishers/google/models/$MODEL")
            putJsonObject("generationConfig") { putJsonArray("responseModalities") { add("AUDIO") } }
            putJsonObject("inputAudioTranscription") {}
            putJsonObject("outputAudioTranscription") {}
            putJsonObject("systemInstruction") { putJsonArray("parts") { addJsonObject { put("text", VOICE_PROMPT) } } }
            putJsonArray("tools") { addJsonObject { putJsonArray("functionDeclarations") { addJsonObject {
                put("name", DO_WORK); put("description", DO_WORK_IS); putJsonObject("parameters") { put("type", "OBJECT"); putJsonObject("properties") {} }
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

    /** The server drops the rest by itself. */
    override fun interrupted(itemId: String, playedMs: Long) = emptyList<String>()
    override fun due() = emptyList<String>()

    /** The server marks no transcript as final. A tool call or the end of the turn closes the words so far (they came first in every run of 30 Nov; not documented). */
    private fun closeWords() = words.toString().let { w -> words.setLength(0); if (w.isBlank()) emptyList() else listOf(VoiceEvent.Heard("g${item++}", w, true)) }

    override fun parse(message: String) = readVoice(message) { m -> buildList {
        if ("setupComplete" in m) add(VoiceEvent.Ready)
        m.obj("serverContent")?.let { s ->
            s.obj("inputTranscription")?.str("text")?.let { words.append(it); add(VoiceEvent.Heard("g$item", it, false)) }
            if (s.flag("interrupted")) add(VoiceEvent.Interrupted)
            s.obj("modelTurn")?.arr("parts").orEmpty().forEach { p ->
                (p as? JsonObject)?.obj("inlineData")?.str("data")?.let { add(VoiceEvent.Audio("g", unb64(it))) }
            }
            if (s.flag("turnComplete")) { addAll(closeWords()); add(VoiceEvent.SpeechDone) }
        }
        m.obj("toolCall")?.arr("functionCalls")?.mapNotNull { it as? JsonObject }?.filter { it.str("name") == DO_WORK }?.mapNotNull { it.str("id") }?.takeIf { it.isNotEmpty() }?.let { ids ->
            addAll(closeWords()); ids.forEach { add(VoiceEvent.HandOver(it)) }
        }
        m.obj("toolCallCancellation")?.arr("ids")?.let { ids -> add(VoiceEvent.Cancelled(ids.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content })) }
    } }
    private fun JsonObject.flag(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"

    override fun toString() = "GeminiVoice"
    private companion object { const val MODEL = "gemini-3.8-live" }
}
