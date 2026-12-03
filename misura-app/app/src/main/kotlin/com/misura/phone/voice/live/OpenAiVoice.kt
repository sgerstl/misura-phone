package com.misura.phone.voice.live

import com.misura.core.voice.VoiceEvent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** GPT Realtime. The transcriber is a separate small model; place names suffer from it (voice eval 30 Nov). */
internal class OpenAiVoice(private val key: String, private val clock: () -> Long = System::currentTimeMillis,
    /** Read when the socket opens: the prompt with who the owner is ([voicePrompt]). */
    private val instructions: () -> String = { VOICE_PROMPT }) : VoiceCodec {
    override val url = "wss://api.openai.com/v1/realtime?model=$MODEL"
    override fun headers() = mapOf("Authorization" to "Bearer $key")
    private var responding = false
    private var talking = false
    /** Responses to ask for once nothing is being said, in order: a plain one for a result, one with exact words per [announce] (none overwrites another). */
    private val asks = ArrayDeque<String>()
    private var sentAsk: String? = null
    /** The provider's own answers to speech are off ([manual]). */
    private var manualOn = false
    override val confirmsPlayback get() = true
    /** After the owner's words the server starts its own response: ours waits for that one, but not for ever. */
    private var autoUntil = 0L
    private val due = mutableListOf<String>()

    override fun setup() = buildJsonObject {
        put("type", "session.update")
        putJsonObject("session") {
            put("type", "realtime"); put("instructions", instructions().replace(WAITS_OK, READ_EXACTLY))
            putJsonArray("output_modalities") { add("audio") }
            putJsonObject("audio") {
                putJsonObject("input") {
                    putJsonObject("format") { put("type", "audio/pcm"); put("rate", VOICE_RATE) }
                    // Close-talk headset, not a room microphone. Filtering runs before VAD as well as transcription.
                    putJsonObject("noise_reduction") { put("type", "near_field") }
                    putJsonObject("transcription") {
                        put("model", "gpt-4o-mini-transcribe")
                        put("prompt", "A conversation with a headset wearer outdoors, with traffic and wind in the background. The speaker may switch languages.")
                    }
                    // Keep default semantic eagerness: low extends the end-of-turn wait, not the noise threshold.
                    // No locale language lock: the phone's UI language need not be the language being spoken.
                    putJsonObject("turn_detection") { put("type", "semantic_vad"); put("interrupt_response", true); put("create_response", true) }
                }
                putJsonObject("output") { putJsonObject("format") { put("type", "audio/pcm"); put("rate", VOICE_RATE) }; put("voice", "cedar") }
            }
            putJsonArray("tools") { addJsonObject {
                put("type", "function"); put("name", DO_WORK); put("description", DO_WORK_IS)
                putJsonObject("parameters") { put("type", "object"); putJsonObject("properties") {} }
            } }
            put("tool_choice", "auto")
        }
    }.toString()

    override fun audio(pcm: ByteArray) = buildJsonObject { put("type", "input_audio_buffer.append"); put("audio", b64(pcm)) }.toString()

    /** The result goes into the conversation at once; asking for speech waits until nothing is being said. */
    override fun result(callId: String, text: String) = buildList {
        add(buildJsonObject {
            put("type", "conversation.item.create")
            putJsonObject("item") { put("type", "function_call_output"); put("call_id", callId); put("output", text) }
        }.toString())
        if (PLAIN !in asks) asks.addLast(PLAIN)
        speakIfFree()?.let { add(it) }
    }
    private fun speakIfFree(): String? = if (asks.isEmpty() || responding || talking || clock() < autoUntil) null else asks.removeFirst().also { responding = true; sentAsk = it }

    override fun announce(text: String) = buildList {
        asks.addLast(buildJsonObject { put("type", "response.create"); putJsonObject("response") {
            put("instructions", "Say exactly this, word for word, and nothing else: $text"); put("tool_choice", "none") } }.toString())
        speakIfFree()?.let { add(it) }
    }
    override fun manual(on: Boolean): List<String> { manualOn = on; if (on) autoUntil = 0
        return listOf(buildJsonObject { put("type", "session.update"); putJsonObject("session") { put("type", "realtime"); putJsonObject("audio") { putJsonObject("input") {
            putJsonObject("turn_detection") { put("type", "semantic_vad"); put("interrupt_response", true); put("create_response", !on) } } } } }.toString()) }
    override fun respond() = buildList { if (PLAIN !in asks) asks.addLast(PLAIN); speakIfFree()?.let { add(it) } }
    override fun clearInput() = listOf("""{"type":"input_audio_buffer.clear"}""")

    override fun interrupted(itemId: String, playedMs: Long) = listOf(buildJsonObject {
        put("type", "conversation.item.truncate"); put("item_id", itemId); put("content_index", 0); put("audio_end_ms", playedMs)
    }.toString())

    override fun due(): List<String> { speakIfFree()?.let { due += it }; return due.toList().also { due.clear() } }

    override fun parse(message: String) = readVoice(message) { m ->
        when (m.str("type")) {
            "session.updated" -> listOf(VoiceEvent.Ready)
            // Its item id: the desk takes only the first item begun after a cut as an answer (foundation step 3b).
            "input_audio_buffer.speech_started" -> { talking = true; listOf(VoiceEvent.SpeechStarted(m.str("item_id")), VoiceEvent.Interrupted) }
            "input_audio_buffer.cleared" -> listOf(VoiceEvent.Cleared())
            // The server makes its own response to what was just said: a waiting result is spoken after that one.
            "input_audio_buffer.speech_stopped" -> { talking = false; if (!manualOn) autoUntil = clock() + AUTO_MS; listOf(VoiceEvent.SpeechStopped) }
            // From here the item exists; its words come later, perhaps after the tool call.
            "input_audio_buffer.committed" -> listOfNotNull(m.str("item_id")?.let { VoiceEvent.Heard(it, "", false) })
            "conversation.item.input_audio_transcription.completed" -> listOfNotNull(m.str("item_id")?.let { VoiceEvent.Heard(it, m.str("transcript").orEmpty(), true) })
            "conversation.item.input_audio_transcription.failed" -> listOfNotNull(m.str("item_id")?.let { VoiceEvent.Heard(it, "", true) })
            "response.created" -> { responding = true; autoUntil = 0; sentAsk = null; emptyList() }
            // The voice's own words for one item, once complete (the transcript of what it generated, heard or not).
            "response.output_audio_transcript.done" -> listOfNotNull(m.str("item_id")?.let { id -> m.str("transcript")?.takeIf { it.isNotBlank() }?.let { VoiceEvent.Said(id, it) } })
            "response.output_audio.delta" -> listOfNotNull(m.str("delta")?.let { VoiceEvent.Audio(m.str("item_id").orEmpty(), unb64(it)) })
            "response.done" -> {
                responding = false; sentAsk = null
                val r = m.obj("response")
                val whole = r?.str("status") == "completed"
                val calls = if (!whole) emptyList() else r?.arr("output").orEmpty().mapNotNull { it as? JsonObject }
                    .filter { it.str("type") == "function_call" && it.str("name") == DO_WORK }.mapNotNull { it.str("call_id") }
                // A response cut short is not an answer to what the owner said last.
                // Its spoken items, only when it completed: the headset can then prove each played to its end.
                val items = if (!whole) emptyList() else r?.arr("output").orEmpty().mapNotNull { it as? JsonObject }.filter { it.str("type") == "message" }.mapNotNull { it.str("id") }
                calls.map { VoiceEvent.HandOver(it) } + items.map { VoiceEvent.ItemDone(it) } + listOfNotNull(VoiceEvent.SpeechDone.takeIf { whole })
            }
            "error" -> when (val code = m.obj("error")?.let { it.str("code") ?: it.str("type") }.orEmpty().filter { it.isLetterOrDigit() || it == '_' }.take(60)) {
                "conversation_already_has_active_response" -> { responding = true; asks.addFirst(sentAsk ?: PLAIN); sentAsk = null; emptyList() }
                // A response we asked for and the provider refused: free to ask again, and the desk hears of it (Codex review P2).
                else -> if (sentAsk != null) { responding = false; sentAsk = null; listOf(VoiceEvent.Failed(code), VoiceEvent.Refused) } else listOf(VoiceEvent.Failed(code))
            }
            else -> emptyList()
        }
    }

    override fun toString() = "OpenAiVoice"
    private companion object { const val MODEL = "gpt-realtime-2.1"; const val AUTO_MS = 4_000L; const val PLAIN = """{"type":"response.create"}""" }
}
