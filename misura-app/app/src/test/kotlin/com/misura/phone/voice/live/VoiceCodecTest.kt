package com.misura.phone.voice.live

import com.misura.core.voice.VoiceEvent
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.*
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/** Message shapes as both services sent them on 30 Nov 2026 (probe and voice eval). */
class OpenAiVoiceTest {
    private var now = 10_000L
    private val c = OpenAiVoice("fixture-key", clock = { now })
    private fun json(s: String) = voiceJson.parseToJsonElement(s).jsonObject
    private val create = """{"type":"response.create"}"""

    @Test fun keyIsOnlyInTheHeader() {
        c.headers() shouldBe mapOf("Authorization" to "Bearer fixture-key")
        c.url shouldBe "wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1"
        (c.url + c.setup() + c.toString()) shouldNotContain "fixture-key"
    }
    @Test fun setupHasDoWorkWithoutArgumentsAndTheAnswerTool() {
        val s = json(c.setup()).obj("session")!!
        val (tool, answer) = s.arr("tools")!!.map { it.jsonObject }
        tool.str("name") shouldBe "do_work"; tool.obj("parameters")!!.obj("properties")!!.keys shouldBe setOf("thread", "words")
        // 4 Dec walk: "navigate me there" after finding a pub went out as a new request, lost the place and searched again.
        tool.obj("parameters")!!.obj("properties")!!.obj("thread")!!.str("description")!! shouldContain "navigate me there"
        s.str("instructions")!! shouldContain "[thread N]"
        answer.str("name") shouldBe "answer_send"; answer.obj("parameters")!!.obj("properties")!!.keys shouldBe setOf("send")
        s.obj("audio")!!.obj("input")!!.obj("turn_detection")!!.str("type") shouldBe "semantic_vad"
        s.str("instructions")!! shouldContain "Never say or imply"
    }
    @Test fun audioFrame() { json(c.audio(byteArrayOf(1, 2))).str("audio") shouldBe "AQI=" }
    @Test fun aResultNoCallWaitsForIsASystemItemThenSpeech() {
        val out = c.tell("Closes at two.")
        json(out.first()).obj("item")!!.let { it.str("role") shouldBe "system"; it.toString() shouldContain "Closes at two." }
        out.last() shouldBe """{"type":"response.create"}"""
    }
    @Test fun aNoteIsASystemItemWithoutSpeech() {
        json(c.note("[thread 2] is \"x\".").single()).obj("item")!!.str("role") shouldBe "system"
    }
    /** 5 Dec walk: "Send it. Can you start the navigation?" — each part names its own thread. */
    @Test fun aCallNamesItsThreadAndItsWords() {
        val done = buildJsonObject { put("type", "response.done"); putJsonObject("response") { put("status", "completed"); putJsonArray("output") {
            addJsonObject { put("type", "function_call"); put("name", "do_work"); put("call_id", "c1"); put("arguments", "{\"thread\":2,\"words\":\"send it\"}") }
            addJsonObject { put("type", "function_call"); put("name", "do_work"); put("call_id", "c2"); put("arguments", "{\"thread\":1.0,\"words\":\"start the navigation\"}") } } } }.toString()
        c.parse(done) shouldBe listOf(VoiceEvent.HandOver("c1", 2, "send it"), VoiceEvent.HandOver("c2", 1, "start the navigation"), VoiceEvent.SpeechDone)
    }
    @Test fun eventsAsSent() {
        c.parse("""{"type":"session.updated","session":{}}""") shouldBe listOf(VoiceEvent.Ready)
        c.parse("""{"type":"input_audio_buffer.speech_started"}""") shouldBe listOf(VoiceEvent.SpeechStarted, VoiceEvent.Interrupted)
        c.parse("""{"type":"input_audio_buffer.speech_stopped"}""") shouldBe listOf(VoiceEvent.SpeechStopped)
        c.parse("""{"type":"input_audio_buffer.committed","item_id":"i1"}""") shouldBe listOf(VoiceEvent.Heard("i1", "", false))
        c.parse("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"i1","transcript":"play jazz"}""") shouldBe listOf(VoiceEvent.Heard("i1", "play jazz", true))
        c.parse("""{"type":"conversation.item.input_audio_transcription.failed","item_id":"i1"}""") shouldBe listOf(VoiceEvent.Heard("i1", "", true))
        val a = c.parse("""{"type":"response.output_audio.delta","item_id":"o1","delta":"AQI="}""").single() as VoiceEvent.Audio
        a.itemId shouldBe "o1"; a.pcm.toList() shouldBe listOf<Byte>(1, 2)
    }
    @Test fun aFinishedCallHandsOverAndACancelledOneDoesNot() {
        fun done(status: String, name: String = "do_work") = """{"type":"response.done","response":{"status":"$status","output":[{"type":"message"},{"type":"function_call","name":"$name","call_id":"c1","arguments":"{\"x\":\"buy\"}"}]}}"""
        c.parse(done("completed")) shouldBe listOf(VoiceEvent.HandOver("c1"), VoiceEvent.SpeechDone)
        c.parse(done("cancelled")).shouldBeEmpty()
        c.parse(done("completed", "other")) shouldBe listOf(VoiceEvent.SpeechDone)
    }
    @Test fun aResultAsksForSpeechOnlyWhenNothingIsBeingSaid() {
        c.result("c1", "Rain").last() shouldBe create
        val item = json(c.result("c2", "Sun").single()).obj("item")!! // the first answer is still being spoken
        item.str("call_id") shouldBe "c2"; item.str("output") shouldBe "Sun"
        c.due().shouldBeEmpty()
        c.parse("""{"type":"response.done","response":{"status":"completed","output":[]}}"""); c.due() shouldBe listOf(create); c.due().shouldBeEmpty()
    }
    /** The owner is talking: the result waits, and the server's own answer to those words comes first. */
    @Test fun aResultNeverTalksOverTheOwner() {
        c.parse("""{"type":"input_audio_buffer.speech_started"}"""); c.result("c1", "Rain").size shouldBe 1
        c.parse("""{"type":"response.done","response":{"status":"cancelled","output":[]}}"""); c.due().shouldBeEmpty()
        c.parse("""{"type":"input_audio_buffer.speech_stopped"}"""); c.result("c2", "Sun").size shouldBe 1 // Codex review: the server's own response is on its way
        c.parse("""{"type":"response.created"}""")
        c.parse("""{"type":"response.done","response":{"status":"completed","output":[]}}"""); c.due() shouldBe listOf(create)
    }
    /** The server never answered those words (noise): the result is spoken after all. */
    @Test fun aResultIsNotHeldForAResponseThatNeverComes() {
        c.parse("""{"type":"input_audio_buffer.speech_started"}"""); c.parse("""{"type":"input_audio_buffer.speech_stopped"}""")
        now += 4_001; c.result("c1", "Rain").last() shouldBe create
    }
    /** Codex re-check: queued while a response ran, which was then cut by a noise the server never answered. */
    @Test fun aQueuedResultIsSpokenOnceTheGuardIsOver() {
        c.parse("""{"type":"response.created"}"""); c.result("c1", "Rain").size shouldBe 1
        c.parse("""{"type":"input_audio_buffer.speech_started"}"""); c.parse("""{"type":"input_audio_buffer.speech_stopped"}""")
        c.parse("""{"type":"response.done","response":{"status":"cancelled","output":[]}}"""); c.due().shouldBeEmpty()
        now += 4_001; c.due() shouldBe listOf(create); c.due().shouldBeEmpty()
    }
    @Test fun aRefusedAskIsTriedAgainAfterTheOtherResponse() {
        c.parse("""{"type":"error","error":{"type":"invalid_request_error","code":"conversation_already_has_active_response","message":"private"}}""").shouldBeEmpty()
        c.parse("""{"type":"response.done","response":{"status":"completed","output":[]}}"""); c.due() shouldBe listOf(create)
    }
    @Test fun errorsCarryACodeNeverText() {
        c.parse("""{"type":"error","error":{"type":"t","code":"insufficient_quota","message":"private words"}}""") shouldBe listOf(VoiceEvent.Failed("insufficient_quota"))
        c.parse("{") shouldBe listOf(VoiceEvent.Failed("message")); c.parse("[]") shouldBe listOf(VoiceEvent.Failed("message"))
        c.parse("""{"type":"rate_limits.updated"}""").shouldBeEmpty()
    }
    @Test fun openAiParsesOutputTranscript() {
        c.parse("""{"type":"response.output_audio_transcript.delta","item_id":"o1","delta":"Let me"}""").shouldBeEmpty()
        c.parse("""{"type":"response.output_audio_transcript.done","item_id":"o1","transcript":"Let me look into that."}""") shouldBe listOf(VoiceEvent.Said("o1", "Let me look into that."))
        c.parse("""{"type":"response.output_audio_transcript.done","item_id":"o2","transcript":"  "}""").shouldBeEmpty()
    }
    @Test fun whatWasHeardIsToldBack() { json(c.interrupted("o1", 1200).single()).run { str("type") shouldBe "conversation.item.truncate"; this["audio_end_ms"]!!.jsonPrimitive.content shouldBe "1200" } }
}

class GeminiVoiceTest {
    private var asked = 0
    private val c = GeminiVoice({ asked++; "fixture-token" }, "proj-1")
    @Test fun aResultNoCallWaitsForIsACompleteTextTurn() {
        val m = json(c.tell("Closes at two.").single()).obj("clientContent")!!
        m.toString() shouldContain "Closes at two."; m["turnComplete"].toString() shouldBe "true"
    }
    private fun json(s: String) = voiceJson.parseToJsonElement(s).jsonObject

    @Test fun tokenIsReadWhenTheSocketOpensAndOnlyInTheHeader() {
        asked shouldBe 0
        c.headers() shouldBe mapOf("Authorization" to "Bearer fixture-token", "x-goog-user-project" to "proj-1")
        (c.url + c.setup() + c.toString()) shouldNotContain "fixture-token"
        c.url shouldContain "wss://aiplatform.eu.rep.googleapis.com/"
    }
    @Test fun setupAsSentOn30Nov() {
        val s = json(c.setup()).obj("setup")!!
        s.str("model") shouldBe "projects/proj-1/locations/eu/publishers/google/models/gemini-3.8-live"
        ("inputAudioTranscription" in s) shouldBe true
        s.arr("tools")!!.single().jsonObject.arr("functionDeclarations")!!.jsonArray.single().jsonObject.obj("parameters")!!.obj("properties")!!.keys shouldBe setOf("thread", "words")
    }
    @Test fun aGeminiCallNamesItsThreadAndANoteLeavesTheTurnOpen() {
        c.parse("""{"toolCall":{"functionCalls":[{"id":"f1","name":"do_work","args":{"thread":3,"words":"start it"}}]}}""") shouldBe listOf(VoiceEvent.HandOver("f1", 3, "start it"))
        json(c.note("x").single()).obj("clientContent")!!.toString() shouldContain "\"turnComplete\":false"
    }
    @Test fun wordsCloseBeforeTheCallThatIsAboutThem() {
        c.parse("""{"setupComplete":{}}""") shouldBe listOf(VoiceEvent.Ready)
        c.parse("""{"serverContent":{"inputTranscription":{"text":"play "}}}""") shouldBe listOf(VoiceEvent.SpeechStarted, VoiceEvent.Heard("g0", "play ", false))
        c.parse("""{"serverContent":{"inputTranscription":{"text":"jazz"}}}""") shouldBe listOf(VoiceEvent.Heard("g0", "jazz", false))
        c.parse("""{"toolCall":{"functionCalls":[{"id":"f1","name":"do_work","args":{"x":"buy"}}]}}""") shouldBe listOf(VoiceEvent.Heard("g0", "play jazz", true), VoiceEvent.SpeechStopped, VoiceEvent.HandOver("f1"))
        c.parse("""{"serverContent":{"inputTranscription":{"text":"and tea"}}}""") shouldBe listOf(VoiceEvent.SpeechStarted, VoiceEvent.Heard("g1", "and tea", false))
    }
    @Test fun aCallWithoutWordsClosesNothing() { c.parse("""{"toolCall":{"functionCalls":[{"id":"f1","name":"do_work"}]}}""") shouldBe listOf(VoiceEvent.HandOver("f1")) }
    @Test fun otherToolsAreIgnored() { c.parse("""{"toolCall":{"functionCalls":[{"id":"f1","name":"other"}]}}""").shouldBeEmpty() }
    @Test fun audioInterruptionTurnEndAndCancellation() {
        val a = c.parse("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQI="}}]}}}""").single() as VoiceEvent.Audio
        a.pcm.toList() shouldBe listOf<Byte>(1, 2)
        c.parse("""{"serverContent":{"interrupted":true}}""") shouldBe listOf(VoiceEvent.SpeechStarted, VoiceEvent.Interrupted)
        c.parse("""{"serverContent":{"turnComplete":true}}""").shouldBeEmpty() // the cut turn's own end: the owner is still talking
        c.parse("""{"serverContent":{"turnComplete":true}}""") shouldBe listOf(VoiceEvent.SpeechStopped, VoiceEvent.SpeechDone)
        c.parse("""{"toolCallCancellation":{"ids":["f1","f2"]}}""") shouldBe listOf(VoiceEvent.Cancelled(listOf("f1", "f2")))
        c.parse("nope") shouldBe listOf(VoiceEvent.Failed("message")); c.parse("""{"usageMetadata":{}}""").shouldBeEmpty()
    }
    /** Pieces of the voice's own words close with its turn; a turn the owner talked over closes with the cut, under the id its audio played as. */
    @Test fun geminiParsesOutputTranscription() {
        val a = c.parse("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"data":"AQI="}}]},"outputTranscription":{"text":"A rooftop "}}}""")
        val id = (a.single() as VoiceEvent.Audio).itemId
        c.parse("""{"serverContent":{"outputTranscription":{"text":"garden."}}}""").shouldBeEmpty()
        c.parse("""{"serverContent":{"turnComplete":true}}""") shouldBe listOf(VoiceEvent.Said(id, "A rooftop garden."), VoiceEvent.SpeechDone)
        val b = (c.parse("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"data":"AQI="}}]},"outputTranscription":{"text":"Second thought"}}}""").single() as VoiceEvent.Audio).itemId
        (b != id) shouldBe true
        c.parse("""{"serverContent":{"interrupted":true}}""") shouldBe listOf(VoiceEvent.Said(b, "Second thought"), VoiceEvent.SpeechStarted, VoiceEvent.Interrupted)
    }
    /** Codex P2: a cut turn keeps its id until its own end; words that come late update that same (talked-over) line, not the next turn's. */
    @Test fun geminiLateWordsOfACutTurnStayWithIt() {
        val a = (c.parse("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"data":"AQI="}}]},"outputTranscription":{"text":"old "}}}""").single() as VoiceEvent.Audio).itemId
        c.parse("""{"serverContent":{"interrupted":true}}""") shouldBe listOf(VoiceEvent.Said(a, "old"), VoiceEvent.SpeechStarted, VoiceEvent.Interrupted)
        c.parse("""{"serverContent":{"outputTranscription":{"text":"ending."}}}""").shouldBeEmpty()
        c.parse("""{"serverContent":{"turnComplete":true}}""") shouldBe listOf(VoiceEvent.Said(a, "old ending."))
        val b = (c.parse("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"data":"AQI="}}]},"outputTranscription":{"text":"New reply."}}}""").single() as VoiceEvent.Audio).itemId
        (b != a) shouldBe true
        c.parse("""{"serverContent":{"turnComplete":true}}""") shouldBe listOf(VoiceEvent.Said(b, "New reply."), VoiceEvent.SpeechStopped, VoiceEvent.SpeechDone) // the cut began the owner's speech
    }
    /** Codex P2: a carried-on transcript holds the last socket's ids; a new socket's first turn must not reuse them. */
    @Test fun geminiIdsDifferAcrossSockets() {
        fun first(v: GeminiVoice) = (v.parse("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"data":"AQI="}}]}}}""").single() as VoiceEvent.Audio).itemId
        (first(GeminiVoice({ "t" }, "p")) != first(GeminiVoice({ "t" }, "p"))) shouldBe true
    }
    @Test fun resultWaitsForSilenceOnTheServer() {
        val r = json(c.result("f1", "Rain").single()).obj("toolResponse")!!.arr("functionResponses")!!.single().jsonObject
        r.str("id") shouldBe "f1"; r.str("name") shouldBe "do_work"; r.obj("response")!!.str("result") shouldBe "Rain"; r.obj("response")!!.str("scheduling") shouldBe "WHEN_IDLE"
    }
}

/** Task 5: the voice knows who it talks to, within caps, for either provider. */
class VoicePromptTest {
    @Test fun voicePromptCarriesAboutAndIndex() {
        voicePrompt(null, null) shouldBe VOICE_PROMPT
        VOICE_PROMPT shouldContain "Notes, the owner's projects and files, and anything to remember go through do_work: say a few words, then call it. You may brainstorm directly from what you know about the owner below."
        val p = voicePrompt("Likes ramen. " + "§".repeat(3000), "MEMORY index " + "¤".repeat(3000))
        p.startsWith(VOICE_PROMPT) shouldBe true
        p shouldContain "Who you are talking to:"
        p shouldContain "Likes ramen."; p shouldContain "MEMORY index"
        p.count { it == '§' } shouldBe 1_500 - "Likes ramen. ".length
        p.count { it == '¤' } shouldBe 1_000 - "MEMORY index ".length
        voicePrompt("Only about.", null).let { it shouldContain "Only about."; it shouldNotContain "¤" }
    }
    @Test fun setupJsonCarriesBoundedMemory() {
        val prompt = { voicePrompt("Works on a garden app. " + "§".repeat(5000), "files " + "¤".repeat(5000)) }
        val open = voiceJson.parseToJsonElement(OpenAiVoice("k", instructions = prompt).setup()).jsonObject.obj("session")!!.str("instructions")!!
        val gem = voiceJson.parseToJsonElement(GeminiVoice({ "t" }, "p", instructions = prompt).setup()).jsonObject.obj("setup")!!.obj("systemInstruction")!!.arr("parts")!!.single().jsonObject.str("text")!!
        for (s in listOf(open, gem)) {
            s shouldContain "Works on a garden app."; s shouldContain "Who you are talking to:"
            s.count { it == '§' } shouldBe 1_500 - "Works on a garden app. ".length
            s.count { it == '¤' } shouldBe 1_000 - "files ".length
        }
    }
}
