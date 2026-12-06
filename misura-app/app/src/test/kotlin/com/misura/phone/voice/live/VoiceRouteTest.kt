package com.misura.phone.voice.live

import com.misura.core.agent.*
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Test

/** The whole road: a provider's messages, the link, the desk, the wiring MisuraGraph uses, a real Agent with a tool, and the message that goes back. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceRouteTest {
    private val RESUME_SOON = 2 * 60_000L
    private class Mem : SessionStore {
        val s = LinkedHashMap<String, Session>(); val t = HashMap<String, MutableList<Turn>>()
        override suspend fun load(id: String) = s[id]
        override suspend fun save(x: Session) { s[x.id] = x }
        override suspend fun turns(id: String) = t[id].orEmpty().toList()
        override suspend fun append(id: String, x: Turn) { t.getOrPut(id) { mutableListOf() } += x }
        override suspend fun delete(id: String) { s -= id }
        override suspend fun recent(limit: Int) = s.values.toList()
    }
    private fun part(p: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject(p) } }
    private fun says(t: String): BrainReply = BrainReply.Text(part { put("text", t) }, t)
    private fun calls(n: String): BrainReply = BrainReply.Calls(part { putJsonObject("functionCall") { put("name", n); putJsonObject("args") {} } }, listOf(ToolCall(null, n, JsonObject(emptyMap()))))

    private inner class Rig(scope: TestScope, vararg replies: BrainReply) {
        val store = Mem(); val sent = mutableListOf<String>(); val ends = mutableListOf<String>(); val others = mutableListOf<String>(); var ran = mutableListOf<String>(); var cuts = emptyMap<String, Long>()
        val played = mutableListOf<String>(); var offered = listOf<String>()
        private val queue = ArrayDeque(replies.toList())
        var seen = emptyList<Turn>()
        /** Set: the next model call waits for it (the turn is still running). */
        var hold: CompletableDeferred<Unit>? = null
        private val brain = object : Brain { override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply { hold?.let { hold = null; it.await() }; offered = tools.map { it.name }; seen = turns; return queue.removeFirst() } }
        private fun tool(n: String) = object : Tool { override val spec = ToolSpec(n, n, JsonObject(emptyMap())); override suspend fun run(args: JsonObject): JsonObject { ran += n; return JsonObject(emptyMap()) }
            override fun label(args: JsonObject) = n; override fun summary(result: JsonObject): String? = null }
        lateinit var agent: Agent
        var clock = 0L
        val work = VoiceWork(scope, { agent }, store::load, store::turns, { clock })
        init { agent = Agent(store, brain, listOf(tool("look"), tool("remember"), tool("routine"), tool("shortcut")), { 0 }, scope, onSettled = work.joined { others += it.id }) }
        /** A click: a new conversation on the same phone. */
        fun connect() = VoiceLink(OpenAiVoice("k"), object : VoiceOut { override fun play(itemId: String, pcm: ByteArray) { played += itemId }; override fun interrupt() = cuts }, { reply -> work.open(reply) }, { ends += it })
            .also { it.opened(object : VoiceSocket { override fun send(text: String): Boolean { sent += text; return true }; override fun close() { sent += "CLOSE" } }) }
        var link = connect()
        fun heard(t: String) { link.message("""{"type":"input_audio_buffer.committed","item_id":"$t"}"""); link.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"$t","transcript":"$t"}""") }
        fun said(item: String, t: String) = link.message("""{"type":"response.output_audio_transcript.done","item_id":"$item","transcript":"$t"}""")
        /** [thread] = the thread the voice said the words go on with; [words] = its part of one breath with several requests. */
        fun call(id: String, thread: Int? = null, words: String? = null) = link.message(buildJsonObject { put("type", "response.done"); putJsonObject("response") { put("status", "completed"); putJsonArray("output") { addJsonObject {
            put("type", "function_call"); put("name", "do_work"); put("call_id", id); put("arguments", buildJsonObject { thread?.let { put("thread", it) }; words?.let { put("words", it) } }.toString()) } } } }.toString())
        /** Results told with no call waiting (an earlier conversation's), apart from the silent notes naming threads. */
        fun told() = sent.filter { "\"role\":\"system\"" in it && com.misura.core.voice.VoiceDesk.EARLIER in it }
        fun results() = sent.filter { "function_call_output" in it }.map { Json.parseToJsonElement(it).jsonObject["item"]!!.jsonObject.let { i -> i["call_id"]!!.jsonPrimitive.content to untag(i["output"]!!.jsonPrimitive.content) } }
    }

    @Test fun ownWordsGoInAndTheResultComesBackOnce() = runTest {
        val r = Rig(this, calls("look"), says("Closes at seven."))
        r.heard("when does it close"); r.call("c1"); advanceUntilIdle()
        r.ran shouldBe listOf("look"); r.results() shouldBe listOf("c1" to "Closes at seven.")
        r.sent.last() shouldBe """{"type":"response.create"}"""
        val turn = r.store.t.values.single().first()
        turn.voice shouldBe true // a voice hand-over carries its modality; the note tool records "voice" from it
        turn.origin shouldBe TurnOrigin.OWNER; turn.content.toString() shouldContain "when does it close"; turn.content.toString() shouldNotContain "buy a car"
        r.others.size shouldBe 1 // alerts and routines still hear it
        r.link.close(); advanceUntilIdle()
    }
    /** The socket must receive headset noise filtering, before any microphone frames. */
    @Test fun headsetSessionFiltersNoiseWithoutForcingALanguageOrDisablingBargeIn() = runTest {
        val r = Rig(this)
        val input = Json.parseToJsonElement(r.sent.single()).jsonObject["session"]!!.jsonObject["audio"]!!.jsonObject["input"]!!.jsonObject
        input["noise_reduction"]?.jsonObject?.get("type")?.jsonPrimitive?.content shouldBe "near_field"
        val transcription = input["transcription"]!!.jsonObject
        transcription["prompt"]?.jsonPrimitive?.content?.isNotBlank() shouldBe true
        transcription.containsKey("language") shouldBe false
        transcription.containsKey("languages") shouldBe false
        input["turn_detection"]!!.jsonObject["interrupt_response"]!!.jsonPrimitive.boolean shouldBe true
        r.link.close(); advanceUntilIdle()
    }
    @Test fun geminiSocketNeedsClearerSpeechToStartAnInterruption() = runTest {
        val sent = mutableListOf<String>()
        val link = VoiceLink(GeminiVoice({ "fixture-token" }, "fixture-project"), object : VoiceOut {
            override fun play(itemId: String, pcm: ByteArray) = Unit
            override fun interrupt() = emptyMap<String, Long>()
        }, { reply -> VoiceWork(this, { error("no hand-over") }, { null }, { emptyList() }).open(reply) }, {})
        link.opened(object : VoiceSocket {
            override fun send(text: String): Boolean { sent += text; return true }
            override fun close() = Unit
        })
        val setup = Json.parseToJsonElement(sent.single()).jsonObject["setup"]!!.jsonObject
        setup["realtimeInputConfig"]?.jsonObject?.get("automaticActivityDetection")?.jsonObject
            ?.get("startOfSpeechSensitivity")?.jsonPrimitive?.content shouldBe "START_SENSITIVITY_LOW"
        link.close(); advanceUntilIdle()
    }
    @Test fun deniedToolsAreNeitherOfferedNorRunOnTheFirstOrALaterTurn() = runTest {
        val r = Rig(this, calls("remember"), says("no"), calls("shortcut"), says("no again"))
        r.heard("remember my pin"); r.call("c1"); advanceUntilIdle(); r.offered.none { it in VoiceWork.DENIED } shouldBe true
        r.heard("make a shortcut"); r.call("c2", thread = 1); advanceUntilIdle(); r.offered.none { it in VoiceWork.DENIED } shouldBe true
        r.ran.shouldBeEmpty(); r.store.s.size shouldBe 1 // the same session carries on
        r.link.close(); advanceUntilIdle()
    }
    @Test fun endingTheConversationLeavesTheSessionAndSaysNothing() = runTest {
        val r = Rig(this, calls("look"), says("Done."))
        r.heard("x"); r.call("c1"); r.link.failed("HEADSET LOST"); advanceUntilIdle()
        r.ends shouldBe listOf("HEADSET LOST"); r.results().shouldBeEmpty()
    }
    @Test fun aClickSoonAfterCarriesOnTheConversationALaterOneStartsAfresh() = runTest {
        // 2 Dec walk: music ended the conversation; the next click opened a new session that knew nothing of the route or the playlist.
        val r = Rig(this, calls("look"), says("Navigating."), says("Playing it again."), says("Hello."))
        r.heard("navigate me to the cafe"); r.call("c1"); advanceUntilIdle()
        r.link.failed("audio taken by another app"); r.clock += 2 * 60_000
        r.link = r.connect(); r.heard("play it again"); r.call("c2", thread = 1); advanceUntilIdle()
        r.store.s.size shouldBe 1 // the same session
        r.store.t.values.single().toString() shouldContain "navigate me to the cafe"
        r.results().last() shouldBe ("c2" to "Playing it again.")
        r.ran shouldBe listOf("look") // nothing done already runs again
        r.link.close(); r.clock += VoiceWork.RESUME_MS + 1
        r.link = r.connect(); r.heard("hi"); r.call("c3"); advanceUntilIdle()
        r.store.s.size shouldBe 2
        r.link.close(); advanceUntilIdle()
    }
    /** The voice's calls of one response (one breath): (call id, thread, words). */
    private fun Rig.calls(vararg cs: Triple<String, Int?, String?>) = link.message(buildJsonObject { put("type", "response.done"); putJsonObject("response") { put("status", "completed"); putJsonArray("output") {
        cs.forEach { (id, thread, words) -> addJsonObject { put("type", "function_call"); put("name", "do_work"); put("call_id", id)
            put("arguments", buildJsonObject { thread?.let { put("thread", it) }; words?.let { put("words", it) } }.toString()) } } } } }.toString())
    private fun Rig.ownerWords(session: String) = com.misura.core.agent.ownerUtterances(store.t[session].orEmpty())
    private fun Rig.raw(call: String) = sent.filter { "function_call_output" in it }.map { Json.parseToJsonElement(it).jsonObject["item"]!!.jsonObject }
        .single { it["call_id"]!!.jsonPrimitive.content == call }["output"]!!.jsonPrimitive.content

    /** 5 Dec walk: a place (thread 1), then a message (thread 2), then "Send it. Can you start the navigation?" went whole to the newest
     *  thread, the message, which searched the place again. Each part now goes to the thread the voice names. */
    @Test fun oneBreathWithTwoRequestsGoesToEachRequestsOwnThread() = runTest {
        val r = Rig(this, says("Found Aën."), says("Draft for your friend."), says("Done."), says("Done."))
        r.heard("find cafe aen"); r.call("c1"); advanceUntilIdle()
        r.heard("message my friend"); r.call("c2"); advanceUntilIdle()
        val (place, message) = r.store.s.keys.toList()
        r.raw("c1") shouldStartWith "[thread 1] "; r.raw("c2") shouldStartWith "[thread 2] "
        r.heard("send it can you start the navigation")
        r.calls(Triple("c3", 2, "send it"), Triple("c4", 1, "can you start the navigation")); advanceUntilIdle()
        r.ownerWords(place).last() shouldBe "can you start the navigation"
        r.ownerWords(message).last() shouldBe "send it"
        r.store.s.size shouldBe 2 // no third thread, no second search
        r.raw("c3") shouldStartWith "[thread 2] "; r.raw("c4") shouldStartWith "[thread 1] "
        r.link.close(); advanceUntilIdle()
    }
    /** Codex P2 (5 Dec): the transcript of a split breath came after the hold; the parts went over, the late words must not ride on the next request. */
    @Test fun aSplitBreathsLateTranscriptIsNotTheNextRequest() = runTest {
        val r = Rig(this, says("Found it."), says("Drafted."), says("It's three."))
        r.link.message("""{"type":"input_audio_buffer.committed","item_id":"u1"}""")
        r.calls(Triple("c1", null, "find cafe aen"), Triple("c2", null, "message my friend")); advanceTimeBy(3_001); advanceUntilIdle()
        r.store.s.size shouldBe 2
        r.link.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u1","transcript":"find cafe aen and message my friend"}"""); advanceUntilIdle()
        r.heard("what time is it"); r.call("c3"); advanceUntilIdle()
        r.ownerWords(r.store.s.keys.last()).single() shouldBe "what time is it"
        r.link.close(); advanceUntilIdle()
    }
    /** Codex re-check (5 Dec): the owner goes on talking during the split's hold; their new words are the next request, not spoken for. */
    @Test fun wordsBegunAfterASplitAreTheNextRequest() = runTest {
        val r = Rig(this, says("Found it."), says("Drafted."), says("Changed."))
        r.link.message("""{"type":"input_audio_buffer.committed","item_id":"u1"}""")
        r.calls(Triple("c1", null, "find cafe aen"), Triple("c2", null, "message my friend")); runCurrent()
        r.link.message("""{"type":"input_audio_buffer.committed","item_id":"u2"}"""); advanceTimeBy(3_001); advanceUntilIdle()
        r.link.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u1","transcript":"find cafe aen and message my friend"}""")
        r.link.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u2","transcript":"make that tomorrow"}"""); advanceUntilIdle()
        r.call("c3", thread = 2); advanceUntilIdle()
        r.ownerWords(r.store.s.keys.last()).last() shouldBe "make that tomorrow"
        r.link.close(); advanceUntilIdle()
    }
    /** Codex re-check 2: the newer words were complete before the hold ran out. */
    @Test fun wordsFinishedDuringASplitsHoldAreTheNextRequest() = runTest {
        val r = Rig(this, says("Found it."), says("Drafted."), says("Changed."))
        r.link.message("""{"type":"input_audio_buffer.committed","item_id":"u1"}""")
        r.calls(Triple("c1", null, "find cafe aen"), Triple("c2", null, "message my friend")); runCurrent()
        r.link.message("""{"type":"input_audio_buffer.committed","item_id":"u2"}""")
        r.link.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u2","transcript":"make that tomorrow"}"""); advanceTimeBy(3_001); advanceUntilIdle()
        r.call("c3", thread = 2); advanceUntilIdle()
        r.ownerWords(r.store.s.keys.last()).last() shouldBe "make that tomorrow"
        r.link.close(); advanceUntilIdle()
    }
    /** A thread still running is named by its number before any result, so an addition to it goes on there. */
    @Test fun aRunningThreadIsNamedAtOnceSoAnAdditionGoesOnInIt() = runTest {
        val r = Rig(this, says("Two cafés."), says("Both open late."))
        val gate = CompletableDeferred<Unit>().also { r.hold = it }
        r.heard("find a quiet cafe"); r.call("c1"); runCurrent()
        val note = r.sent.single { "\"role\":\"system\"" in it }
        note shouldContain "[thread 1]"; note shouldContain "find a quiet cafe"
        r.sent.last() shouldNotContain "response.create" // the note makes the voice say nothing
        r.heard("one that is open late"); r.call("c2", thread = 1); gate.complete(Unit); advanceUntilIdle()
        r.store.s.size shouldBe 1
        r.ownerWords(r.store.s.keys.single()).last() shouldBe "one that is open late"
        r.link.close(); advanceUntilIdle()
    }
    @Test fun aResultThatCameAfterTheConversationClosedIsSaidInTheNextOne() = runTest {
        // 4 Dec walk: the headset closed the conversation while directions ran; the click 4 s later never heard "Want me to start directions?".
        val r = Rig(this, says("Five minutes on foot. Want me to take you there?"))
        val gate = CompletableDeferred<Unit>().also { r.hold = it }
        // runCurrent, not advanceUntilIdle: the held model call must not run into the Agent's time limit.
        r.heard("navigate me to the castle"); r.call("c1"); runCurrent()
        r.link.failed("click or link closed"); r.clock += 4_000
        // The walk's order: the turn ended (19:04:06.9) while the new socket still connected; the voice was ready 2 s later (Codex P2).
        r.link = r.connect(); gate.complete(Unit); advanceUntilIdle()
        r.told().shouldBeEmpty()
        r.link.message("""{"type":"session.updated","session":{}}"""); advanceUntilIdle()
        val told = r.told()
        told.size shouldBe 1; told.single() shouldContain "Want me to take you there?"; told.single() shouldContain "[thread 1]"
        // The new socket learns the carried thread's number before anything is said about it.
        (r.sent.indexOfFirst { com.misura.core.voice.VoiceDesk.ROSTER in it } in 0 until r.sent.indexOf(told.single())) shouldBe true
        r.sent.last() shouldBe """{"type":"response.create"}"""
        r.results().shouldBeEmpty() // no call of the new conversation is answered with it
        r.link.close(); advanceUntilIdle()
    }
    @Test fun aResultDoneBeforeTheNextClickIsSaidWhenTheVoiceIsReady() = runTest {
        val r = Rig(this, says("Closes at two."))
        val gate = CompletableDeferred<Unit>().also { r.hold = it }
        r.heard("when does the castle close"); r.call("c1"); runCurrent()
        r.link.failed("click or link closed"); gate.complete(Unit); runCurrent() // done while no conversation is on
        r.clock += 30_000; r.link = r.connect(); runCurrent()
        r.sent.none { "Closes at two." in it } shouldBe true // not before the voice is ready
        r.link.message("""{"type":"session.updated","session":{}}"""); advanceUntilIdle()
        r.told().single() shouldContain "Closes at two."
        r.link.close(); advanceUntilIdle()
    }
    @Test fun anEarlierResultTheOwnerWentOnWithOnThePhoneIsNotSaid() = runTest {
        val r = Rig(this, says("Five minutes on foot."), says("Typed answer."))
        val gate = CompletableDeferred<Unit>().also { r.hold = it }
        r.heard("how far is the castle"); r.call("c1"); runCurrent()
        r.link.failed("click or link closed")
        val id = r.store.s.keys.single()
        r.agent.followUp(id, "never mind, show it on the map"); gate.complete(Unit); advanceUntilIdle()
        r.clock += 30_000; r.link = r.connect(); r.link.message("""{"type":"session.updated","session":{}}"""); advanceUntilIdle()
        r.told().shouldBeEmpty()
        r.link.close(); advanceUntilIdle()
    }
    /** Task 5: the two-sided transcript is kept with the carried-on session, so "make a note of that idea" after a click still sees the idea. */
    @Test fun transcriptSurvivesClickWithinResume() = runTest {
        val r = Rig(this, says("Navigating."), says("Noted."), says("Hello."))
        r.said("o1", "A rooftop garden could work."); r.heard("navigate me to the cafe"); r.call("c1"); advanceUntilIdle()
        r.link.failed("audio taken by another app"); r.clock += 2 * 60_000
        r.link = r.connect(); r.heard("make a note of that idea"); r.call("c2", thread = 1); advanceUntilIdle()
        val parts = r.seen.last { it.role == "user" }.content["parts"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content }
        parts.first() shouldBe "make a note of that idea"
        parts[1] shouldContain "Misura: A rooftop garden could work.\nOwner: navigate me to the cafe"
        parts[1] shouldContain "Owner: make a note of that idea"
        ownerUtterances(r.store.t.values.single()) shouldBe listOf("navigate me to the cafe", "make a note of that idea")
        r.link.close(); r.clock += VoiceWork.RESUME_MS + 1
        r.link = r.connect(); r.heard("hi"); r.call("c3"); advanceUntilIdle()
        r.seen.last { it.role == "user" }.content.toString() shouldNotContain "rooftop" // a later click starts afresh, transcript and all
        r.link.close(); advanceUntilIdle()
    }
    /** Codex P2: a brainstorm with no hand-over (no session yet) still carries to the next click within RESUME_MS of its last line. */
    @Test fun aBrainstormWithoutAHandOverCarriesToTheNextClick() = runTest {
        val r = Rig(this, says("Noted."), says("Hello."))
        r.said("o1", "A rooftop garden could work."); r.heard("tell me more about that"); r.said("o2", "Plants on the roof, a bench."); r.clock += 14 * 60_000 // the brainstorm began over 15 minutes before the click; its last line did not
        r.said("o3", "And shade sails."); advanceUntilIdle()
        r.link.failed("audio taken by another app"); r.clock += RESUME_SOON
        r.link = r.connect(); r.heard("note that idea"); r.call("c1"); advanceUntilIdle()
        r.seen.last { it.role == "user" }.content.toString() shouldContain "Misura: A rooftop garden could work."
        r.store.s.size shouldBe 1
        r.link.close(); advanceUntilIdle()
        r.clock += VoiceWork.RESUME_MS + 1
        r.link = r.connect(); r.heard("hi"); r.call("c2"); advanceUntilIdle()
        r.seen.last { it.role == "user" }.content.toString() shouldNotContain "rooftop"
        r.link.close(); advanceUntilIdle()
    }
    @Test fun aCarriedOnSessionDeletedMeanwhileStartsAfresh() = runTest {
        // Codex review (2 Dec): the owner cleared it on the phone; the next click must not follow it into nothing.
        val r = Rig(this, says("Navigating."), says("Hello again."))
        r.heard("navigate me to the cafe"); r.call("c1"); advanceUntilIdle()
        r.store.s.clear(); r.link.close(); r.clock += 60_000
        r.link = r.connect(); r.heard("hi"); r.call("c2"); advanceUntilIdle()
        r.store.s.size shouldBe 1
        r.results().last() shouldBe ("c2" to "Hello again.")
        r.link.close(); advanceUntilIdle()
    }
    @Test fun audioBeforeReadyIsHeldAndSentInOrder() = runTest {
        val r = Rig(this); r.link.mic(byteArrayOf(1)); r.link.mic(byteArrayOf(2)); r.sent.size shouldBe 1 // only the setup
        r.link.message("""{"type":"session.updated"}"""); r.sent.drop(1).map { Json.parseToJsonElement(it).jsonObject["audio"]!!.jsonPrimitive.content } shouldBe listOf("AQ==", "Ag==")
        r.link.close(); advanceUntilIdle()
    }
    @Test fun talkingOverStopsSpeechAndTellsWhatWasHeard() = runTest {
        val r = Rig(this); r.cuts = mapOf("o1" to 900L); r.link.message("""{"type":"input_audio_buffer.speech_started"}""")
        r.sent.last() shouldContain "\"audio_end_ms\":900"; r.link.close(); advanceUntilIdle()
    }
    /** The microphone's frames are the clock: what became due is sent with the next one. */
    @Test fun whatIsDueGoesOutWithTheNextFrame() = runTest {
        val sent = mutableListOf<String>(); var due = listOf("LATER")
        val codec = object : VoiceCodec by OpenAiVoice("k") { override fun due() = due.also { due = emptyList() } }
        val link = VoiceLink(codec, object : VoiceOut { override fun play(itemId: String, pcm: ByteArray) = Unit; override fun interrupt() = emptyMap<String, Long>() },
            { reply -> VoiceWork(this, { error("no agent") }, { null }, { emptyList() }).open(reply) }, {})
        link.opened(object : VoiceSocket { override fun send(text: String): Boolean { sent += text; return true }; override fun close() = Unit })
        due = emptyList(); link.message("""{"type":"session.updated"}"""); due = listOf("LATER"); link.mic(byteArrayOf(1)); sent.last() shouldBe "LATER"
        link.close(); advanceUntilIdle()
    }
    @Test fun onlyServiceFailuresEndIt() = runTest {
        val r = Rig(this); r.link.message("{"); r.link.message("""{"type":"error","error":{"code":"something_small"}}"""); r.ends.shouldBeEmpty()
        r.link.message("""{"type":"error","error":{"code":"insufficient_quota"}}"""); r.ends shouldBe listOf("service insufficient_quota"); r.sent.last() shouldBe "CLOSE"
        r.link.message("""{"type":"session.updated"}"""); r.link.mic(byteArrayOf(1)); r.sent.last() shouldBe "CLOSE"; advanceUntilIdle()
    }
}

/**
 * Task 5, the production route (Codex audit: the skipped path): provider JSON -> codec -> VoiceLink -> VoiceWork -> Agent -> real NoteTool ->
 * the encrypted notebook -> the spoken result. The idea is only in the voice's own words; the owner says "make a note of that idea".
 */
@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class VoiceNoteRouteTest {
    private class Mem : SessionStore {
        val s = LinkedHashMap<String, Session>(); val t = HashMap<String, MutableList<Turn>>()
        override suspend fun load(id: String) = s[id]
        override suspend fun save(x: Session) { s[x.id] = x }
        override suspend fun turns(id: String) = t[id].orEmpty().toList()
        override suspend fun append(id: String, x: Turn) { t.getOrPut(id) { mutableListOf() } += x }
        override suspend fun delete(id: String) { s -= id }
        override suspend fun recent(limit: Int) = s.values.toList()
    }
    private fun model(p: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject(p) } }
    private fun calls(n: String, args: JsonObject): BrainReply = BrainReply.Calls(model { putJsonObject("functionCall") { put("name", n); put("args", args) } }, listOf(ToolCall(null, n, args)))

    private class Route(val notebook: com.misura.phone.brain.Notebook, val sent: List<String>, val asked: List<Turn>) {
        val spoken get() = sent.filter { "function_call_output" in it }.map { Json.parseToJsonElement(it).jsonObject["item"]!!.jsonObject["output"]!!.jsonPrimitive.content.let(::untag) }
    }
    private fun notebook(broken: Boolean = false): com.misura.phone.brain.Notebook {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val prefs = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().getSharedPreferences("voice-note-${System.nanoTime()}", android.content.Context.MODE_PRIVATE)
        return com.misura.phone.brain.Notebook(prefs, { 1_000_000L }, com.misura.phone.store.StorageCipher({ if (broken) throw IllegalStateException() else key }, { }))
    }
    /** One call: the voice brainstorms, the owner says "make a note of that idea", and the model claims "Noted" whatever happened. */
    private val noted: BrainReply = BrainReply.Text(model { put("text", "Noted: A rooftop garden for the office.") }, "Noted: A rooftop garden for the office.")
    private fun ending(name: String, args: JsonObject) = calls(name, args)
    /** A tool that finds one item, so the model can show a card. */
    private val look = object : Tool { override val spec = ToolSpec("look", "look", JsonObject(emptyMap()))
        override suspend fun run(args: JsonObject) = buildJsonObject { putJsonArray("items") { addJsonObject { put("id", "b1"); put("title", "Garden bench") } } }
        override fun label(args: JsonObject) = "Looking"; override fun summary(result: JsonObject): String? = null }
    private suspend fun kotlinx.coroutines.test.TestScope.route(notebook: com.misura.phone.brain.Notebook, ownerAsked: Boolean = true, end: BrainReply = noted): Route {
        val store = Mem(); val sent = mutableListOf<String>(); var asked = emptyList<Turn>()
        val brain = object : Brain {
            override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
                // The isolated owner-ask check sees only the owner's words: never the transcript.
                if (tools.singleOrNull()?.name == OWNER_ASKED_TOOL) { asked = turns; return calls(OWNER_ASKED_TOOL, buildJsonObject { put("asked", ownerAsked) }) }
                val last = turns.last().content["parts"]!!.jsonArray
                if (last.any { it.jsonObject.containsKey("functionResponse") }) return end
                // The model takes the idea from the voice's own line in the background part.
                val background = last.getOrNull(1)?.jsonObject?.get("text")?.jsonPrimitive?.content.orEmpty()
                check("Misura: A rooftop garden for the office" in background) { "no transcript" }
                val add = buildJsonObject { put("action", "add"); put("text", "A rooftop garden for the office.") }
                return BrainReply.Calls(buildJsonObject { put("role", "model"); putJsonArray("parts") {
                    addJsonObject { putJsonObject("functionCall") { put("name", "note"); put("args", add) } }
                    addJsonObject { putJsonObject("functionCall") { put("name", "look"); putJsonObject("args") {} } } } }, listOf(ToolCall(null, "note", add), ToolCall(null, "look", JsonObject(emptyMap()))))
            }
        }
        lateinit var agent: Agent
        val work = VoiceWork(this, { agent }, store::load, store::turns, { 0L }, about = { "Works on a garden app." }, index = { "MEMORY head" })
        agent = Agent(store, brain, listOf(com.misura.phone.brain.NoteTool(notebook), look), { 0 }, this, onSettled = work.joined { })
        // As MisuraGraph builds it: the codec reads the instructions VoiceWork made when the conversation opened.
        val link = VoiceLink(OpenAiVoice("k", instructions = { work.instructions }), object : VoiceOut { override fun play(itemId: String, pcm: ByteArray) = Unit; override fun interrupt() = emptyMap<String, Long>() }, { reply -> work.open(reply) }, { })
        link.opened(object : VoiceSocket { override fun send(text: String): Boolean { sent += text; return true }; override fun close() = Unit })
        link.message("""{"type":"response.output_audio_transcript.done","item_id":"o1","transcript":"A rooftop garden for the office could calm things down."}""")
        link.message("""{"type":"input_audio_buffer.committed","item_id":"i1"}""")
        link.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"i1","transcript":"make a note of that idea"}""")
        link.message("""{"type":"response.done","response":{"status":"completed","output":[{"type":"function_call","name":"do_work","call_id":"c1","arguments":"{}"}]}}""")
        advanceUntilIdle()
        link.close(); advanceUntilIdle()
        return Route(notebook, sent, asked)
    }

    @Test fun aNoteOfTheVoicesIdeaIsSavedAsVoiceAndSpoken() = runTest {
        val r = route(notebook())
        r.sent.first() shouldContain "Works on a garden app."; r.sent.first() shouldContain "MEMORY head"
        val note = r.notebook.all()!!.single()
        note.text shouldBe "A rooftop garden for the office."; note.origin shouldBe "voice"
        r.asked.toString() shouldNotContain "rooftop"
        r.spoken shouldBe listOf("Noted: A rooftop garden for the office.")
    }
    /** Codex P1: the outcome decides what is said, not the model's words. A save that could not be sealed is never spoken as "Noted". */
    @Test fun aFailedSaveIsSpokenAsNotSaved() = runTest {
        val r = route(notebook(broken = true))
        r.notebook.all()!!.isEmpty() shouldBe true
        r.spoken.single().startsWith("Not saved") shouldBe true; r.spoken.single() shouldNotContain "Noted"
    }
    @Test fun aSaveRefusedByTheOwnerCheckIsSpokenAsNotSaved() = runTest {
        val r = route(notebook(), ownerAsked = false)
        r.notebook.all()!!.isEmpty() shouldBe true
        r.spoken.single().startsWith("Not saved") shouldBe true; r.spoken.single() shouldNotContain "Noted"
    }
    /** Codex re-check P1: every ending's line, not only the final text. A question claiming the save is not spoken as one. */
    @Test fun aFailedSaveEndingOnAQuestionIsSpokenAsNotSaved() = runTest {
        val r = route(notebook(broken = true), end = ending("ask", buildJsonObject { put("line", "Noted. Anything else?") }))
        r.spoken.single().startsWith("Not saved") shouldBe true; r.spoken.single() shouldNotContain "Noted"
    }
    @Test fun aFailedSaveEndingOnACardIsSpokenAsNotSaved() = runTest {
        val r = route(notebook(broken = true), end = ending("show_items", buildJsonObject { putJsonArray("itemIds") { add("b1") }; put("line", "Noted. Here is the bench.") }))
        r.spoken.single().startsWith("Not saved") shouldBe true; r.spoken.single() shouldNotContain "Noted"
    }
}

/** The thread number every result starts with; its own cases check it. */
private fun untag(t: String) = t.replace(Regex("^\\[thread \\d+\\] "), "")
