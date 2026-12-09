package com.misura.phone.voice.live

import com.misura.core.agent.*
import com.misura.core.approval.Approval
import com.misura.core.approval.covers
import com.misura.core.exec.Attempt
import com.misura.core.exec.Controller
import com.misura.core.exec.Hand
import com.misura.core.exec.HandResult
import com.misura.core.exec.OPEN_ATTEMPT
import com.misura.core.exec.TaskStore
import com.misura.core.exec.claimTransition
import com.misura.core.task.Payload
import com.misura.core.task.Task
import com.misura.core.task.TaskState
import com.misura.core.voice.ControllerVoiceSends
import com.misura.core.voice.VoiceDesk
import com.misura.phone.hands.ChatDrafter
import com.misura.phone.notify.Chat
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.*
import org.junit.Test

/**
 * Step 3 (owner, 4 Dec): the voice reads a waiting message back and the owner's yes sends it, whenever it comes. Provider JSON → VoiceLink → VoiceWork →
 * VoiceDesk → Agent (draft_message, declineDraft) → Controller → a hand: the production route; only the socket, the headset and the
 * hand's app are stand-ins.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceGoRouteTest {
    private class Mem : SessionStore {
        val s = LinkedHashMap<String, Session>(); val t = HashMap<String, MutableList<Turn>>()
        override suspend fun load(id: String) = s[id]
        override suspend fun save(x: Session) { s[x.id] = x }
        override suspend fun turns(id: String) = t[id].orEmpty().toList()
        override suspend fun append(id: String, x: Turn) { t.getOrPut(id) { mutableListOf() } += x }
        override suspend fun delete(id: String) { s -= id }
        override suspend fun recent(limit: Int) = s.values.toList()
    }
    private class Tasks : TaskStore {
        val tasks = HashMap<String, Task>(); val approvals = HashMap<String, Approval>(); val attempts = HashMap<String, Attempt>()
        override suspend fun load(id: String) = tasks[id]
        override suspend fun save(t: Task) { tasks[t.id] = t }
        override suspend fun unfinished() = tasks.values.toList()
        override suspend fun unreportedProblems() = emptyList<Task>()
        override suspend fun saveApproval(a: Approval) { approvals[a.taskId] = a }
        override suspend fun approvalFor(taskId: String) = approvals[taskId]
        override suspend fun claimAttempt(taskId: String, attempt: Attempt, now: Long): Attempt? {
            val t = tasks[taskId] ?: return null; val a = approvals[taskId] ?: return null; val p = t.payload ?: return null
            if (t.state != TaskState.NEEDS_APPROVAL || !a.covers(taskId, p, now)) return null
            approvals[taskId] = a.copy(consumedByAttempt = attempt.id); attempts[attempt.id] = attempt; tasks[taskId] = claimTransition(t, attempt, now); return attempt
        }
        override suspend fun updateAttempt(a: Attempt) { attempts[a.id] = a }
        override suspend fun openAttempts() = attempts.values.filter { it.status in OPEN_ATTEMPT }
        override suspend fun attemptsFor(taskId: String) = attempts.values.filter { it.taskId == taskId }
    }
    /** The chat app's hand: counts what went out. */
    private class Hand1(val takesMs: Long = 0) : Hand {
        override val id = "test"; override val channel = "testchat"; override val lock: String? = null
        val sent = mutableListOf<String>()
        override suspend fun prepare(p: Payload) = HandResult.Prepared(p)
        override suspend fun commit(attemptId: String, p: Payload): HandResult { kotlinx.coroutines.delay(takesMs); sent += p["content"]!!; return HandResult.Ok("sent") }
        override suspend fun check(attemptId: String, p: Payload, dispatchedAt: Long) = HandResult.Ok("seen")
        override suspend fun cancel(attemptId: String) = HandResult.Unavailable("no")
    }
    private fun model(p: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject(p) } }
    private fun draft(to: String, text: String): BrainReply { val a = buildJsonObject { put("to", to); put("text", text) }
        return BrainReply.Calls(model { putJsonObject("functionCall") { put("name", DRAFT_MESSAGE); put("args", a) } }, listOf(ToolCall(null, DRAFT_MESSAGE, a))) }
    private fun says(t: String) = BrainReply.Text(model { put("text", t) }, t)

    private val rigs = mutableListOf<Rig>()
    /** Every test ends its conversations, so no desk loop outlives it. */
    private fun go(body: suspend TestScope.() -> Unit): kotlinx.coroutines.test.TestResult = runTest { try { body() } finally { rigs.forEach { it.link.close() }; rigs.clear(); advanceUntilIdle() } }
    private inner class Rig(scope: TestScope, vararg replies: BrainReply, handMs: Long = 0, codec: VoiceCodec = OpenAiVoice("k", { scope.testScheduler.currentTime })) {
        init { rigs += this }
        val store = Mem(); val tasks = Tasks(); val hand = Hand1(handMs)
        val controller = Controller(tasks, listOf(hand), { scope.testScheduler.currentTime }, scope)
        val drafter = ChatDrafter({ listOf(Chat("k1", "FriendA", "com.misura.testapp", 100)) }, { "Test chat" }, tasks, controller, { scope.testScheduler.currentTime }, { emptyList() })
        private val queue = ArrayDeque(replies.toList()); var brainCalls = 0
        /** What the Agent was told, owner words only. */
        val told = mutableListOf<String>()
        /** Each model call's last turn as sent (the owner's words with the call's background). */
        val asks = mutableListOf<String>()
        private val brain = object : Brain { override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
            brainCalls++; told += ownerUtterances(turns).lastOrNull().orEmpty(); asks += turns.last().content.toString(); return queue.removeFirst() } }
        lateinit var agent: Agent
        val work = VoiceWork(scope, { agent }, store::load, store::turns, { scope.testScheduler.currentTime },
            sends = { ControllerVoiceSends(tasks, controller, { scope.testScheduler.currentTime }) })
        init { agent = Agent(store, brain, emptyList(), { scope.testScheduler.currentTime }, scope, drafter = drafter, onSettled = work.joined {}) }
        val sent = mutableListOf<String>()
        val link = VoiceLink(codec, object : VoiceOut {
            override fun play(itemId: String, pcm: ByteArray) {}
            override fun interrupt() = emptyMap<String, Long>()
        }, { speaker -> work.open(speaker) }, {}).also { it.opened(object : VoiceSocket { override fun send(text: String): Boolean { sent += text; return true }; override fun close() {} }) }
        init { if (codec is OpenAiVoice) link.message("""{"type":"session.updated"}""") }
        /** The owner speaks one item: start, stop, committed, transcript. */
        fun owner(item: String, words: String) { starts(item); ends(item, words) }
        fun starts(item: String) = link.message("""{"type":"input_audio_buffer.speech_started","item_id":"$item"}""")
        fun ends(item: String, words: String) {
            link.message("""{"type":"input_audio_buffer.speech_stopped"}"""); link.message("""{"type":"input_audio_buffer.committed","item_id":"$item"}""")
            link.message(buildJsonObject { put("type", "conversation.item.input_audio_transcription.completed"); put("item_id", item); put("transcript", words) }.toString())
        }
        fun call(id: String, thread: Int? = null, words: String? = null) = link.message(buildJsonObject { put("type", "response.done"); putJsonObject("response") { put("status", "completed"); putJsonArray("output") { addJsonObject {
            put("type", "function_call"); put("name", "do_work"); put("call_id", id); put("arguments", buildJsonObject { thread?.let { put("thread", it) }; words?.let { put("words", it) } }.toString()) } } } }.toString())
        /** The voice heard an answer to the readback and called answer_send. */
        fun answers(id: String, send: Boolean) = link.message(buildJsonObject { put("type", "response.done"); putJsonObject("response") { put("status", "completed"); putJsonArray("output") { addJsonObject {
            put("type", "function_call"); put("name", "answer_send"); put("call_id", id); put("arguments", "{\"send\":$send}") } } } }.toString())
        fun results() = sent.filter { "function_call_output" in it }.map { Json.parseToJsonElement(it).jsonObject["item"]!!.jsonObject.let { i -> i["call_id"]!!.jsonPrimitive.content to untag(i["output"]!!.jsonPrimitive.content) } }
        fun task() = tasks.tasks.values.single()
    }
    private val readback = "Message to FriendA on Test chat: \"Dinner at 8\". Send it?"

    /** Asks for the message: the voice is handed the readback, in code's words. */
    private fun TestScope.offered(r: Rig) {
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1"); advanceUntilIdle()
        r.results().single() shouldBe ("c1" to VoiceDesk.READ + readback)
    }

    /** The phone, 4 Dec: the owner said "send" over the end of "Send it?". Talking over the question is an answer like any other. */
    @Test fun aYesSaidOverTheEndOfTheQuestionSendsOnce() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        val calls = r.brainCalls
        r.starts("u2") // while the readback still plays
        r.answers("a1", true); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.task().state shouldBe TaskState.DONE
        r.results().last() shouldBe ("a1" to "Sent.")
        r.brainCalls shouldBe calls // nothing prepared again
    }

    /** Codex P2 (5 Dec): "Send it, and what time is it?" split by the voice into two parts: the "send it" part answers the readback. */
    @Test fun aYesInOneBreathWithAnotherRequestStillAnswersTheReadback() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("It's three.")); offered(r)
        r.owner("u2", "send it and what time is it")
        r.link.message(buildJsonObject { put("type", "response.done"); putJsonObject("response") { put("status", "completed"); putJsonArray("output") {
            listOf(Triple("c2", 1, "send it"), Triple("c3", null, "what time is it")).forEach { (id, thread, words) -> addJsonObject { put("type", "function_call"); put("name", "do_work"); put("call_id", id)
                put("arguments", buildJsonObject { thread?.let { put("thread", it) }; put("words", words) }.toString()) } } } } }.toString()); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.task().state shouldBe TaskState.DONE
        r.results().toMap()["c2"] shouldBe "Sent."
    }

    /** The phone, 4 Dec: a "send" handed over as a request made Misura prepare the message again, three times. It answers the readback instead. */
    @Test fun aYesHandedOverAsARequestSendsAndIsNeverANewRequest() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        val calls = r.brainCalls
        r.owner("u2", "Send."); r.call("c2"); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.results().last() shouldBe ("c2" to "Sent.")
        r.brainCalls shouldBe calls
    }

    /** Codex review 4 Dec: a correction with "send" in it is a request, never a yes. */
    @Test fun aCorrectionWithSendInItReachesMisuraAndSendsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("Okay.")); offered(r)
        r.owner("u2", "send it to FriendB instead"); r.call("c2"); advanceUntilIdle()
        r.told.last() shouldBe "send it to FriendB instead"
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    @Test fun aNoLeavesItAndSaysSo() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "no"); r.answers("a1", false); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.CANCELLED
        r.results().last() shouldBe ("a1" to LEFT_IT)
    }

    /** A yes belongs to the readback: one the voice made up before the owner spoke gets the readback again; a second yes sends nothing. */
    @Test fun aMadeUpYesIsReadBackAgainAndASecondYesSendsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.answers("a1", true); advanceUntilIdle() // the owner said nothing
        r.hand.sent shouldBe emptyList(); r.results().last() shouldBe ("a1" to VoiceDesk.READ + readback)
        r.owner("u2", "yes"); r.answers("a2", true); advanceUntilIdle()
        r.owner("u3", "yes"); r.answers("a3", true); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8") // once
        r.results().last() shouldBe ("a3" to VoiceDesk.NOTHING_ASKED)
    }

    /** Codex review 4 Dec: small talk the voice answers itself comes between: a later yes gets the readback again, not a send. */
    @Test fun aYesAfterSmallTalkIsReadBackAgainFirst() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "what's your favourite colour") // the voice answers it itself, no tool
        r.owner("u3", "yes"); r.answers("a1", true); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.results().last() shouldBe ("a1" to VoiceDesk.READ + readback)
        r.owner("u4", "yes"); r.answers("a2", true); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8")
    }

    /** Codex re-check 4 Dec: after the readback came again, a "Send." handed over still answers it, though small talk came before. */
    @Test fun aSendHandedOverAfterSmallTalkAndASecondReadbackSends() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        val calls = r.brainCalls
        r.owner("u2", "what is your favourite colour")
        r.owner("u3", "yes"); r.answers("a1", true); advanceUntilIdle()
        r.results().last() shouldBe ("a1" to VoiceDesk.READ + readback)
        r.owner("u4", "Send."); r.call("c2"); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.brainCalls shouldBe calls
    }

    @Test fun aQuestionAfterTheReadbackEndsItAndALaterYesSendsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("It is noon.")); offered(r)
        r.owner("u2", "what time is it"); r.call("c2"); advanceUntilIdle()
        r.results().last() shouldBe ("c2" to "It is noon.")
        r.answers("a1", true); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    /** The phone, 4 Dec: café search, Spotify and a message in one conversation all went into one thread and cut each other off.
     *  Each new request is now its own session; every call gets its own result. */
    @Test fun threeRequestsInOneConversationAreThreeThreadsEachAnswered() = go {
        val r = Rig(this, says("Found 3 cafés."), says("Playing."), says("It is noon."))
        r.owner("u1", "find cafés nearby"); r.call("c1")
        r.owner("u2", "play jazz on spotify"); r.call("c2")
        r.owner("u3", "what time is it"); r.call("c3"); advanceUntilIdle()
        r.store.s.size shouldBe 3
        r.results().toMap() shouldBe mapOf("c1" to "Found 3 cafés.", "c2" to "Playing.", "c3" to "It is noon.")
    }

    @Test fun aFollowUpGoesOnInTheSameThread() = go {
        val r = Rig(this, says("Found 3 cafés."), says("The second one is quiet."))
        r.owner("u1", "find cafés nearby"); r.call("c1"); advanceUntilIdle()
        r.owner("u2", "which one is quiet"); r.call("c2", thread = 1); advanceUntilIdle()
        r.store.s.size shouldBe 1; r.results().last() shouldBe ("c2" to "The second one is quiet.")
    }

    /** Codex audit: another thread's result never lands between a readback and its yes, so the yes sends the message read out. */
    @Test fun aReadbackYesIsNotTakenByAnotherThreadsResult() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("It is noon."))
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1")
        r.owner("u2", "what time is it"); r.call("c2"); advanceUntilIdle()
        r.results() shouldBe listOf("c1" to VoiceDesk.READ + readback) // the time waits for the answer
        r.owner("u3", "yes"); r.answers("a1", true); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8")
        r.results().map { it.first } shouldBe listOf("c1", "a1", "c2")
    }

    /** Codex review: a result ending in a question is still being said when a message's readback is ready: the readback waits for it,
     *  so a yes to that question never sends the message unheard. */
    @Test fun aReadbackWaitsUntilTheVoiceHasSaidTheResultBeforeIt() = go {
        val r = Rig(this, says("Found 3 cafés. Want directions?"), draft("FriendA", "Dinner at 8"))
        r.owner("u1", "find cafés"); r.call("c1")
        r.owner("u2", "tell FriendA dinner at 8"); r.call("c2"); advanceUntilIdle()
        r.results() shouldBe listOf("c1" to "Found 3 cafés. Want directions?") // still being said
        r.owner("u3", "yes"); r.answers("a1", true); advanceUntilIdle() // to the directions
        r.hand.sent shouldBe emptyList()
        r.results().last { it.first == "c2" }.second shouldBe VoiceDesk.READ + readback // read out afterwards
    }

    /** Codex review: Don't on Home while a readback waits frees the conversation; the next result is said. */
    @Test fun aReadbackHandledOnHomeNoLongerHoldsOtherResults() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("It is noon."))
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1")
        r.owner("u2", "what time is it"); r.call("c2"); advanceTimeBy(8_000)
        r.results().map { it.first } shouldBe listOf("c1")
        val sid = r.store.s.values.first { (it.say as? Say.Approve) != null }.id
        val w = ControllerVoiceSends(r.tasks, r.controller).waiting(listOf(r.task().id)).single()
        r.agent.declineDraft(sid, listOf(w.taskId to w.digest)).await() shouldBe true; advanceTimeBy(4_000) // a few seconds later
        r.results().last() shouldBe ("c2" to "It is noon.")
        r.hand.sent shouldBe emptyList()
    }

    /** The phone, 4 Dec: "message Instinct" then "find cafés": the café thread drafted the message too and asked "which app?" again.
     *  A new thread's background leaves out what was said for other requests. */
    @Test fun aNewThreadDoesNotSeeAnotherRequestsWords() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("Found 3 cafés."))
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1"); advanceUntilIdle()
        r.owner("u2", "find cafés nearby"); r.call("c2"); advanceUntilIdle()
        val cafe = r.asks.single { "find cafés nearby" in it }
        ("FriendA" in cafe) shouldBe false
    }

    /** Gemini has no answer tool: the old way, the message waits for the OK on the phone. */
    @Test fun geminiKeepsTheOldWaitingLine() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), codec = GeminiVoice({ "fixture-token" }, "fixture-project"))
        r.link.message("""{"setupComplete":{}}""")
        r.link.message("""{"serverContent":{"inputTranscription":{"text":"tell FriendA dinner at 8"}}}"""); r.link.message("""{"serverContent":{"turnComplete":true}}""")
        r.link.message("""{"toolCall":{"functionCalls":[{"id":"c1","name":"do_work"}]}}"""); advanceUntilIdle()
        r.sent.last { "toolResponse" in it } shouldContain VoiceDesk.NEEDS_OK
        r.sent.none { VoiceDesk.READ in it } shouldBe true
        r.sent.first() shouldContain WAITS_OK.trim()
    }

    /** OpenAI's prompt and tools: the answer tool, and no "waits for an OK". */
    @Test fun openAiHasTheAnswerTool() = go {
        val r = Rig(this)
        val session = Json.parseToJsonElement(r.sent.first()).jsonObject["session"]!!.jsonObject
        session["instructions"]!!.jsonPrimitive.content.let { it shouldContain ANSWERS.trim(); (WAITS_OK.trim() in it) shouldBe false }
        session["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content } shouldBe listOf(DO_WORK, ANSWER)
    }
}

/** The thread number every result starts with; its own cases check it. */
private fun untag(t: String) = t.replace(Regex("^\\[thread \\d+\\] "), "")
