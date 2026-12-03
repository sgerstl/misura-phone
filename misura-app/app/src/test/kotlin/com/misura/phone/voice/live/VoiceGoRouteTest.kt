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
import com.misura.core.voice.LEFT_UNSENT
import com.misura.core.voice.UNDO_MS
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
 * Foundation step 3b: the voice reads a waiting message back and one clean yes sends it. Provider JSON → VoiceLink → VoiceWork →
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
    private inner class Rig(scope: TestScope, vararg replies: BrainReply, handMs: Long = 0, codec: VoiceCodec = OpenAiVoice("k", { scope.testScheduler.currentTime }),
        holdDrain: Boolean = false) {
        /** The capture's drains the test holds, oldest first: running one = that backlog is gone. */
        val drains = ArrayDeque<() -> Unit>()
        fun drainNext() = drains.removeFirst()()
        init { rigs += this }
        val store = Mem(); val tasks = Tasks(); val hand = Hand1(handMs)
        val controller = Controller(tasks, listOf(hand), { scope.testScheduler.currentTime }, scope)
        val drafter = ChatDrafter({ listOf(Chat("k1", "FriendA", "com.misura.testapp", 100)) }, { "Test chat" }, tasks, controller, { scope.testScheduler.currentTime }, { emptyList() })
        private val queue = ArrayDeque(replies.toList()); var brainCalls = 0
        /** What the Agent was told, owner words only. */
        val told = mutableListOf<String>()
        private val brain = object : Brain { override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
            brainCalls++; told += ownerUtterances(turns).lastOrNull().orEmpty(); return queue.removeFirst() } }
        lateinit var agent: Agent
        val work = VoiceWork(scope, { agent }, store::load, store::turns, { scope.testScheduler.currentTime },
            sends = { ControllerVoiceSends(tasks, controller, { scope.testScheduler.currentTime }) })
        init { agent = Agent(store, brain, emptyList(), { scope.testScheduler.currentTime }, scope, drafter = drafter, onSettled = work.joined {}) }
        val sent = mutableListOf<String>()
        /** Headset stand-in: an item plays out when its audio is over, unless it was cut. */
        val cut = mutableSetOf<String>()
        val link = VoiceLink(codec, object : VoiceOut {
            override fun play(itemId: String, pcm: ByteArray) {}
            override fun interrupt() = cut.associateWith { 0L }
            override fun ended(itemId: String, played: () -> Unit) { if (itemId !in cut) played() }
        }, { speaker -> work.open(speaker) }, {}, drain = { done -> if (holdDrain) drains.addLast(done) else done() }).also { it.opened(object : VoiceSocket { override fun send(text: String): Boolean { sent += text; return true }; override fun close() {} }) }
        init { if (codec is OpenAiVoice) link.message("""{"type":"session.updated"}""") }
        /** The owner speaks one item: start, stop, committed, transcript. */
        fun owner(item: String, words: String) { starts(item); ends(item, words) }
        fun starts(item: String) = link.message("""{"type":"input_audio_buffer.speech_started","item_id":"$item"}""")
        fun ends(item: String, words: String) {
            link.message("""{"type":"input_audio_buffer.speech_stopped"}"""); link.message("""{"type":"input_audio_buffer.committed","item_id":"$item"}""")
            final(item, words)
        }
        fun final(item: String, words: String) = link.message(buildJsonObject { put("type", "conversation.item.input_audio_transcription.completed"); put("item_id", item); put("transcript", words) }.toString())
        fun call(id: String) = link.message("""{"type":"response.done","response":{"status":"completed","output":[{"type":"function_call","name":"do_work","call_id":"$id","arguments":"{}"}]}}""")
        /** The voice says [words] as item [item]; [done] = its response completed (it can then play out). */
        fun voice(item: String, words: String, done: Boolean = true) {
            link.message(buildJsonObject { put("type", "response.output_audio_transcript.done"); put("item_id", item); put("transcript", words) }.toString())
            if (done) link.message("""{"type":"response.done","response":{"status":"completed","output":[{"type":"message","id":"$item"}]}}""")
        }
        /** The provider acknowledges the cut the desk asked for. */
        fun cleared() = link.message("""{"type":"input_audio_buffer.cleared"}""")
        fun results() = sent.filter { "function_call_output" in it }.map { Json.parseToJsonElement(it).jsonObject["item"]!!.jsonObject.let { i -> i["call_id"]!!.jsonPrimitive.content to i["output"]!!.jsonPrimitive.content } }
        fun announced() = sent.filter { "Say exactly this" in it }.map { Json.parseToJsonElement(it).jsonObject["response"]!!.jsonObject["instructions"]!!.jsonPrimitive.content.substringAfter("nothing else: ") }
        fun task() = tasks.tasks.values.single()
    }
    private val readback = "Message to FriendA on Test chat: \"Dinner at 8\". Send it?"
    private val reask = "Send it to FriendA? Yes or no."

    /** Asks for the message and has the voice read it back; [played] = it played out; [ack] = the cut was acknowledged (armed). */
    private fun TestScope.offered(r: Rig, played: Boolean = true, ack: Boolean = true) {
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1"); advanceUntilIdle()
        r.results().single() shouldBe ("c1" to VoiceDesk.READ + readback)
        // The voice's own answers went off before the readback was handed to it.
        r.sent.indexOfFirst { "\"create_response\":false" in it } shouldBe r.sent.indexOfFirst { "function_call_output" in it } - 1
        r.voice("v1", readback, done = played); runCurrent()
        if (played) r.sent.last() shouldBe """{"type":"input_audio_buffer.clear"}"""
        if (ack) { r.cleared(); runCurrent() }
    }

    // 1
    @Test fun aYesAfterTheReadbackSendsOnceAfterUndoAndTheOutcomeIsSaidOnce() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        val calls = r.brainCalls
        r.owner("u2", "Yes."); advanceTimeBy(UNDO_MS - 100); r.hand.sent shouldBe emptyList() // Undo: nothing left yet
        advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.task().state shouldBe TaskState.DONE
        r.announced() shouldBe listOf("Sent.")
        r.brainCalls shouldBe calls // nothing thought again
    }

    // 2
    @Test fun aNearYesIsAskedOnceAndAWholeYesThenSends() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "yeah send it"); advanceUntilIdle()
        r.announced() shouldBe listOf(reask); r.hand.sent shouldBe emptyList()
        r.voice("v2", reask); runCurrent(); r.cleared()
        r.owner("u3", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.announced() shouldBe listOf(reask, "Sent.")
    }

    // 3
    @Test fun unclearTwiceLeavesItUnsentOnceWithNoReadbackLoop() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("Okay."), says("Okay.")); offered(r)
        r.owner("u2", "yeah send it"); advanceUntilIdle()
        r.voice("v2", reask); runCurrent(); r.cleared()
        r.owner("u3", "uh yes I think so"); advanceUntilIdle()
        r.announced() shouldBe listOf(reask, LEFT_UNSENT)
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
        // Two more exchanges: Misura's answer once, then no readback of the same message again.
        r.owner("u4", "and what else"); r.call("c2"); advanceUntilIdle()
        r.owner("u5", "and now"); r.call("c3"); advanceUntilIdle()
        r.results().drop(1).none { VoiceDesk.READ in it.second } shouldBe true
        r.announced() shouldBe listOf(reask, LEFT_UNSENT)
    }

    // 4
    @Test fun aCorrectionWhileArmedReachesMisuraAndSendsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("Okay.")); offered(r)
        r.owner("u2", "make it 8:30 instead"); advanceUntilIdle()
        r.sent.last() shouldBe """{"type":"response.create"}""" // the voice is asked to answer it (its own answers were off)
        r.call("c2"); advanceUntilIdle()
        r.told.last() shouldBe "make it 8:30 instead"
        advanceTimeBy(UNDO_MS * 2); r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    // 5 + audit P2-6 (void then aside): old P1 #1
    @Test fun aQuestionWhileArmedGetsItsAnswerAloneAndAYesAfterItSendsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("It is noon.")); offered(r)
        r.owner("u2", "what time is it"); r.call("c2"); advanceUntilIdle()
        r.results().last() shouldBe ("c2" to "It is noon.")
        r.owner("u3", "yes"); advanceUntilIdle(); advanceTimeBy(UNDO_MS * 2)
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    // 6
    @Test fun aYesBeforeTheReadbackPlayedOutGoesToMisura() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("Okay.")); offered(r, played = false, ack = false)
        r.owner("u2", "yes"); r.call("c2"); advanceUntilIdle(); advanceTimeBy(UNDO_MS * 2)
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
        r.told.last() shouldBe "yes"
    }
    @Test fun aReadbackThatWasTalkedOverOrChangedArmsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r, played = false, ack = false)
        r.cut += "v1"; r.owner("u2", "hmm") // talked over: the headset cut v1
        r.link.message("""{"type":"response.done","response":{"status":"completed","output":[{"type":"message","id":"v1"}]}}"""); r.cleared(); advanceUntilIdle()
        r.owner("u3", "yes"); advanceUntilIdle(); advanceTimeBy(UNDO_MS * 2)
        r.hand.sent shouldBe emptyList()
        // Words the voice changed are no readback either.
        val r2 = Rig(this, draft("FriendA", "Dinner at 8"))
        r2.owner("u1", "tell FriendA dinner at 8"); r2.call("c1"); advanceUntilIdle()
        r2.voice("v1", "Sure! $readback"); r2.cleared(); r2.owner("u2", "yes"); advanceUntilIdle(); advanceTimeBy(UNDO_MS * 2)
        r2.hand.sent shouldBe emptyList()
    }

    // 7
    @Test fun ownerTalkingWhenTheReadbackEndsVoidsIt() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r, played = false, ack = false)
        r.starts("u2") // still talking when the readback is heard out
        r.link.message("""{"type":"response.done","response":{"status":"completed","output":[{"type":"message","id":"v1"}]}}"""); advanceUntilIdle()
        r.sent.none { "input_audio_buffer.clear" in it } shouldBe true
        r.ends("u2", "yes"); r.cleared(); r.owner("u3", "yes"); advanceUntilIdle(); advanceTimeBy(UNDO_MS * 2)
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    /** Codex audit P1-1: a yes begun before the cut (its start, commit or words arriving after the readback played) never answers. */
    @Test fun aYesFromBeforeTheCutNeverSends() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r, ack = false)
        r.starts("u2"); r.ends("u2", "yes"); r.cleared(); advanceUntilIdle() // all of it before the ack
        advanceTimeBy(UNDO_MS * 2); r.hand.sent shouldBe emptyList()
        val r2 = Rig(this, draft("FriendA", "Dinner at 8")); offered(r2, ack = false)
        r2.starts("u2"); r2.cleared(); r2.ends("u2", "yes"); advanceUntilIdle() // begun before, words after
        advanceTimeBy(UNDO_MS * 2); r2.hand.sent shouldBe emptyList(); r2.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    /** No acknowledgement of the cut within 5 s: the offer is void; a late one arms nothing. */
    @Test fun aCutNeverAcknowledgedArmsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r, ack = false)
        advanceTimeBy(6_000); r.cleared(); r.owner("u2", "yes"); advanceUntilIdle(); advanceTimeBy(UNDO_MS * 2)
        r.hand.sent shouldBe emptyList()
    }

    // 8
    @Test fun aNoLeavesItAndSaysSo() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "No."); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.CANCELLED
        r.announced() shouldBe listOf(LEFT_IT); r.store.s.values.single().say shouldBe Say.Answer(LEFT_IT)
    }
    @Test fun aNoInsideUndoCallsItOffAndLeavesIt() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "yes"); advanceTimeBy(1_000)
        r.owner("u3", "no"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.CANCELLED; r.announced() shouldBe listOf(LEFT_IT)
    }

    // 9
    @Test fun speechInUndoHoldsTheSendUntilItIsUnderstood() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "yes"); advanceTimeBy(1_000)
        r.starts("u3"); advanceTimeBy(UNDO_MS + 1_000) // still talking past the window: held
        r.hand.sent shouldBe emptyList()
        r.ends("u3", "yes"); advanceTimeBy(UNDO_MS - 100); r.hand.sent shouldBe emptyList() // the window starts again
        advanceUntilIdle(); r.hand.sent shouldBe listOf("Dinner at 8"); r.announced() shouldBe listOf("Sent.")
    }

    /** Codex audit P1-3: a correction begun in Undo holds the send even when a later yes is understood first, then calls it off. */
    @Test fun overlappingItemsInUndoNeverReleaseBeforeEachIsUnderstood() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "yes"); advanceTimeBy(500)
        r.starts("u3"); r.starts("u4")
        r.ends("u4", "yes"); advanceTimeBy(UNDO_MS + 1_000)
        r.hand.sent shouldBe emptyList() // u3 not understood yet
        r.final("u3", "wait, make it 9"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    // 10
    @Test fun aYesTwiceSendsOnceWithOneOutcome() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "yes"); advanceTimeBy(1_000); r.owner("u3", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.announced() shouldBe listOf("Sent.")
    }
    @Test fun aHomeTapDuringUndoAndTheVoiceYesMakeOneMessageAndOneSent() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "yes"); advanceTimeBy(500)
        val t = r.task(); r.controller.approve(t.id, t.payload!!.digest())?.let { r.controller.execute(t.id) } // Home's Send, as HomeScreen calls it
        advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.announced() shouldBe listOf("Sent.")
    }

    /** Codex audit P1-4: Home's Send won before the spoken no: the voice says what really happened and the card is not hidden. */
    @Test fun aNoAfterHomeSentTellsTheTruth() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), handMs = 2_000); offered(r)
        val t = r.task(); r.controller.approve(t.id, t.payload!!.digest())
        launchExecute(r, t.id); advanceTimeBy(100)
        r.owner("u2", "no"); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.announced() shouldBe listOf("Sent.")
        (r.store.s.values.single().say is Say.Approve) shouldBe true
    }
    private fun TestScope.launchExecute(r: Rig, id: String) { backgroundScope.launch { r.controller.execute(id) } }

    // 11
    @Test fun aDraftChangedAfterTheReadbackIsNotSentOnTheOldYes() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        val t = r.task(); r.controller.prepare(t.id, Payload(t.payload!!.fields + ("content" to "Dinner at 9"))) // the stored words changed
        r.owner("u2", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    // 12
    @Test fun geminiKeepsTheOldWaitingLine() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), codec = GeminiVoice({ "fixture-token" }, "fixture-project"))
        r.link.message("""{"setupComplete":{}}""")
        r.link.message("""{"serverContent":{"inputTranscription":{"text":"tell FriendA dinner at 8"}}}"""); r.link.message("""{"serverContent":{"turnComplete":true}}""")
        r.link.message("""{"toolCall":{"functionCalls":[{"id":"c1","name":"do_work"}]}}"""); advanceUntilIdle()
        r.sent.last { "toolResponse" in it } shouldContain VoiceDesk.NEEDS_OK
        r.sent.none { VoiceDesk.READ in it } shouldBe true
        r.sent.first() shouldContain WAITS_OK.trim()
    }

    /** The prompt change is OpenAI's only: its setup reads back word for word and never says "waits for an OK". */
    @Test fun openAiPromptReadsBackWordForWord() = go {
        val r = Rig(this)
        val prompt = Json.parseToJsonElement(r.sent.first()).jsonObject["session"]!!.jsonObject["instructions"]!!.jsonPrimitive.content
        prompt shouldContain READ_EXACTLY.trim(); (WAITS_OK.trim() in prompt) shouldBe false
    }

    /** Codex review P1-1: talk from before the cut that the voice answers itself (no do_work) still ends the offer. */
    @Test fun preCutTalkTheVoiceAnswersVoidsTheOffer() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r, ack = false)
        r.starts("u2"); r.cleared(); r.ends("u2", "what time is it"); advanceUntilIdle()
        r.voice("v2", "It is around noon."); runCurrent()
        r.owner("u3", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    /** Codex review P1-2: audio the capture still held when the cut came never reaches the provider after it. */
    @Test fun staleCapturedAudioNeverReachesTheProviderAfterTheCut() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), holdDrain = true)
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1"); advanceUntilIdle()
        r.voice("v1", readback); runCurrent() // heard to its end: the cut starts
        val before = r.sent.size
        repeat(3) { r.link.mic(ByteArray(4_800)) } // chunks captured before the cut, handed over late
        r.sent.drop(before).none { "input_audio_buffer.append" in it } shouldBe true
        r.sent.none { "input_audio_buffer.clear\"" in it } shouldBe true // the provider is cleared only once the capture drained
        r.drainNext(); r.sent.last() shouldBe """{"type":"input_audio_buffer.clear"}"""
        r.link.mic(ByteArray(4_800)); r.sent.last() shouldContain "input_audio_buffer.append" // after both cuts, audio flows again
    }

    /** Codex review P2-5: a response the provider refused frees the voice to answer again, and the offer is void. */
    @Test fun aRefusedResponseFreesTheVoiceAndVoidsTheOffer() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"))
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1"); advanceUntilIdle()
        r.sent.last() shouldBe """{"type":"response.create"}""" // the readback's response, asked for
        r.link.message("""{"type":"error","error":{"type":"invalid_request_error","code":"fixture_refused"}}"""); advanceUntilIdle()
        val n = r.sent.count { it == """{"type":"response.create"}""" }
        r.owner("u2", "hello"); advanceUntilIdle()
        r.sent.count { it == """{"type":"response.create"}""" } shouldBe n + 1 // the next answer goes out
        r.voice("v1", readback); runCurrent()
        r.sent.none { "input_audio_buffer.clear\"" in it } shouldBe true // the refused readback arms nothing
    }

    /** Codex review P2-6: the same question twice while the card waits: both answers are said. */
    @Test fun theSameAnswerTwiceIsSaidTwice() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), says("It is noon."), says("It is noon.")); offered(r)
        r.owner("u2", "what time is it"); r.call("c2"); advanceUntilIdle()
        r.owner("u3", "what time is it"); r.call("c3"); advanceUntilIdle()
        r.results().drop(1) shouldBe listOf("c2" to "It is noon.", "c3" to "It is noon.")
    }

    /** Codex re-check: a cut asked for while one is still draining is never lost; the offer arms on the ack of its own clear, and later offers still arm. */
    @Test fun aCutAskedWhileOneDrainsArmsOnItsOwnAckAndLaterOffersStillArm() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), draft("FriendA", "Dinner at 8"), draft("FriendA", "Dinner at 9"), holdDrain = true)
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1"); advanceUntilIdle()
        r.voice("v1", readback); runCurrent() // cut 1 starts; the capture is slow to drain
        r.owner("u2", "write it again"); r.call("c2"); advanceUntilIdle() // talk voids offer 1; Misura drafts again: a new readback
        r.results().last().second shouldBe VoiceDesk.READ + readback
        r.voice("v2", readback); runCurrent() // cut 2 asked for while cut 1 still drains
        r.drainNext(); runCurrent(); r.cleared(); runCurrent() // cut 1 done and acknowledged: not yet the cut after readback 2
        r.drainNext(); runCurrent(); r.cleared(); runCurrent() // cut 2 done and acknowledged: armed
        r.owner("u4", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8")
        // A later offer still arms: no debt left from the overlap.
        r.owner("u5", "tell FriendA dinner at 9"); r.call("c3"); advanceUntilIdle()
        val nine = "Message to FriendA on Test chat: \"Dinner at 9\". Send it?"
        r.results().last().second shouldBe VoiceDesk.READ + nine
        r.voice("v3", nine); runCurrent(); r.drainNext(); runCurrent(); r.cleared(); runCurrent()
        r.owner("u6", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8", "Dinner at 9")
    }

    /** Starts a readback with the capture's drain held, drains it and sends the clear: offer 1 waits for its ack. */
    private fun TestScope.cutSentNoAck(r: Rig) {
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1"); advanceUntilIdle()
        r.voice("v1", readback); runCurrent(); r.drainNext(); runCurrent()
        r.sent.last() shouldBe """{"type":"input_audio_buffer.clear"}"""
    }

    /** Codex re-check 2: the ack of cut 1 handled while the second readback's playout is still queued never arms offer 2. */
    @Test fun anOldAckQueuedBehindTheNextPlayoutArmsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), draft("FriendA", "Dinner at 8"), holdDrain = true); cutSentNoAck(r)
        r.owner("u2", "write it again"); r.call("c2"); advanceUntilIdle() // offer 1 void; a new readback
        r.voice("v2", readback); r.cleared(); runCurrent() // playout 2 and ack 1 arrive together; drain 2 still held
        r.owner("u3", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.tasks.tasks.values.none { it.state == TaskState.DONE } shouldBe true
    }

    /** Codex re-check 2: an ack that comes very late (after the next clear went) is that old clear's, never the new one's. */
    @Test fun aVeryLateOldAckArmsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), draft("FriendA", "Dinner at 8"), holdDrain = true); cutSentNoAck(r)
        advanceTimeBy(7_000) // no ack: offer 1 is void
        r.owner("u2", "write it again"); r.call("c2"); advanceUntilIdle()
        r.voice("v2", readback); runCurrent(); r.drainNext(); runCurrent() // clear 2 sent
        r.cleared(); runCurrent() // ack 1, late
        r.owner("u3", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList()
    }

    /** A lost ack leaves the cuts behind for good: later offers never arm (fail safe), nothing is sent. */
    @Test fun aLostAckMakesLaterOffersFailSafe() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), draft("FriendA", "Dinner at 8"), holdDrain = true); cutSentNoAck(r)
        advanceTimeBy(7_000) // ack 1 never comes
        r.owner("u2", "write it again"); r.call("c2"); advanceUntilIdle()
        r.voice("v2", readback); runCurrent(); r.drainNext(); runCurrent(); r.cleared(); runCurrent() // one ack: it answers clear 1
        r.owner("u3", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList()
    }
}
