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
import com.misura.core.voice.UNDO_MS
import com.misura.core.voice.VoiceDesk
import com.misura.phone.hands.ChatDrafter
import com.misura.phone.notify.Chat
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Test

/**
 * Foundation step 3: the voice only presents. Provider JSON → VoiceLink → VoiceWork → VoiceDesk → Agent (draft_message) → Controller
 * → a hand, the production route; only the socket, the headset and the hand's app are stand-ins.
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

    private val rigs = mutableListOf<Rig>()
    /** Every test ends its conversations, so no desk loop outlives it. */
    private fun go(body: suspend TestScope.() -> Unit): kotlinx.coroutines.test.TestResult = runTest { try { body() } finally { rigs.forEach { it.link.close() }; rigs.clear(); advanceUntilIdle() } }
    private inner class Rig(scope: TestScope, vararg replies: BrainReply, handMs: Long = 0) {
        init { rigs += this }
        val store = Mem(); val tasks = Tasks(); val hand = Hand1(handMs)
        val controller = Controller(tasks, listOf(hand), { scope.testScheduler.currentTime }, scope)
        val drafter = ChatDrafter({ listOf(Chat("k1", "FriendA", "com.misura.testapp", 100)) }, { "Test chat" }, tasks, controller, { scope.testScheduler.currentTime }, { emptyList() })
        private val queue = ArrayDeque(replies.toList()); var brainCalls = 0
        private val brain = object : Brain { override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply { brainCalls++; return queue.removeFirst() } }
        val agent = Agent(store, brain, emptyList(), { scope.testScheduler.currentTime }, scope, drafter = drafter)
        val work = VoiceWork(scope, { agent }, store::load, store::turns, { scope.testScheduler.currentTime },
            sends = { ControllerVoiceSends(tasks, controller, { scope.testScheduler.currentTime }) })
        val sent = mutableListOf<String>()
        /** Headset stand-in: an item plays out when its audio is over, unless it was cut. */
        val cut = mutableSetOf<String>()
        val link = VoiceLink(OpenAiVoice("k", { scope.testScheduler.currentTime }), object : VoiceOut {
            override fun play(itemId: String, pcm: ByteArray) {}
            override fun interrupt() = cut.associateWith { 0L }
            override fun ended(itemId: String, played: () -> Unit) { if (itemId !in cut) played() }
        }, { speaker -> work.open(speaker) }, {}, clock = { scope.testScheduler.currentTime }).also { it.opened(object : VoiceSocket { override fun send(text: String): Boolean { sent += text; return true }; override fun close() {} }) }
        init { link.message("""{"type":"session.updated"}""") }
        /** The owner speaks one item: start, stop, committed, transcript. */
        fun owner(item: String, words: String) { starts(item); ends(item, words) }
        /** The owner starts an item; [audioMs] = where in the sent audio (null: not said, as the fixtures without audio). */
        fun starts(item: String, audioMs: Long? = null) = link.message(buildJsonObject { put("type", "input_audio_buffer.speech_started"); put("item_id", item); audioMs?.let { put("audio_start_ms", it) } }.toString())
        fun ends(item: String, words: String) {
            link.message("""{"type":"input_audio_buffer.speech_stopped"}"""); link.message("""{"type":"input_audio_buffer.committed","item_id":"$item"}""")
            link.message(buildJsonObject { put("type", "conversation.item.input_audio_transcription.completed"); put("item_id", item); put("transcript", words) }.toString())
        }
        fun call(id: String) = link.message("""{"type":"response.done","response":{"status":"completed","output":[{"type":"function_call","name":"do_work","call_id":"$id","arguments":"{}"}]}}""")
        /** The voice says [words] as item [item]; [done] = its response completed (it can then play out). */
        fun voice(item: String, words: String, done: Boolean = true) {
            link.message(buildJsonObject { put("type", "response.output_audio_transcript.done"); put("item_id", item); put("transcript", words) }.toString())
            if (done) link.message("""{"type":"response.done","response":{"status":"completed","output":[{"type":"message","id":"$item"}]}}""")
        }
        fun results() = sent.filter { "function_call_output" in it }.map { Json.parseToJsonElement(it).jsonObject["item"]!!.jsonObject.let { i -> i["call_id"]!!.jsonPrimitive.content to i["output"]!!.jsonPrimitive.content } }
        fun announced() = sent.filter { "Say exactly this" in it }.map { Json.parseToJsonElement(it).jsonObject["response"]!!.jsonObject["instructions"]!!.jsonPrimitive.content.substringAfter("nothing else: ") }
        fun task() = tasks.tasks.values.single()
    }
    private val readback = "Message to FriendA on Test chat: \"Dinner at 8\". Send it?"

    /** Asks for the message and has the voice read it back; returns after the readback played out (armed). */
    private fun TestScope.offered(r: Rig, played: Boolean = true) {
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1"); advanceUntilIdle()
        r.results().single() shouldBe ("c1" to VoiceDesk.READ + readback)
        // The voice's own answers went off before the readback was handed to it.
        r.sent.indexOfFirst { "\"create_response\":false" in it } shouldBe r.sent.indexOfFirst { "function_call_output" in it } - 1
        r.voice("v1", readback, done = played); advanceUntilIdle()
    }

    @Test fun aYesAfterTheReadbackSendsOnceAfterUndoAndTheOutcomeIsSaidOnceFromTheTask() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        val calls = r.brainCalls
        r.owner("u2", "Yes."); advanceTimeBy(UNDO_MS - 100); r.hand.sent shouldBe emptyList() // Undo: nothing left yet
        advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.task().state shouldBe TaskState.DONE
        r.announced() shouldBe listOf("Sent.")
        r.link.message("""{"type":"response.done","response":{"status":"completed","output":[]}}""") // "Sent." was said
        r.owner("u3", "yes"); advanceUntilIdle() // the same yes again: the same outcome, nothing sent again
        r.hand.sent.size shouldBe 1; r.announced() shouldBe listOf("Sent.", "Sent.")
        r.brainCalls shouldBe calls // nothing thought again
        r.sent.last { "session.update" in it } shouldContain "\"create_response\":false" // its own answers stay off for what comes next
        r.owner("u4", "thanks"); advanceUntilIdle()
        r.sent.last { "session.update" in it } shouldContain "\"create_response\":true" // its own answers are back on
    }

    @Test fun aYesBeforeTheReadbackPlayedOutSendsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r, played = false)
        r.owner("u2", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    @Test fun aReadbackThatWasTalkedOverOrChangedArmsNothing() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r, played = false)
        r.cut += "v1"; r.owner("u2", "hmm") // talked over: the headset cut v1
        r.link.message("""{"type":"response.done","response":{"status":"completed","output":[{"type":"message","id":"v1"}]}}"""); advanceUntilIdle()
        r.owner("u3", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList()
        // Words the voice changed are no readback either.
        val r2 = Rig(this, draft("FriendA", "Dinner at 8"))
        r2.owner("u1", "tell FriendA dinner at 8"); r2.call("c1"); advanceUntilIdle()
        r2.voice("v1", "Sure! $readback"); r2.owner("u2", "yes"); advanceUntilIdle()
        r2.hand.sent shouldBe emptyList()
    }

    @Test fun aNoRetiresTheDraftAndSaysSo() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "No."); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.CANCELLED
        r.announced() shouldBe listOf("Not sent.")
    }

    @Test fun speechDuringUndoCallsTheSendOffUnlessItIsAYes() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "yes"); advanceTimeBy(1_000)
        r.starts("u3"); advanceTimeBy(UNDO_MS) // still talking past the window: held
        r.hand.sent shouldBe emptyList()
        r.link.message("""{"type":"input_audio_buffer.speech_stopped"}"""); r.link.message("""{"type":"input_audio_buffer.committed","item_id":"u3"}""")
        r.link.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u3","transcript":"wait, make it 9"}"""); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.announced() shouldBe listOf("Not sent.")
    }

    @Test fun aHomeTapDuringUndoAndTheVoiceYesMakeOneMessageAndOneSent() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.owner("u2", "yes"); advanceTimeBy(500)
        val t = r.task(); r.controller.approve(t.id, t.payload!!.digest())?.let { r.controller.execute(t.id) } // Home's Send, as HomeScreen calls it
        advanceUntilIdle()
        r.hand.sent shouldBe listOf("Dinner at 8"); r.announced() shouldBe listOf("Sent.")
    }

    @Test fun aLateCallForTheYesGetsTheOutcomeAndNothingReachesTheAgent() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        val calls = r.brainCalls
        r.owner("u2", "yes"); r.call("c2"); advanceUntilIdle()
        r.results().last() shouldBe ("c2" to "Sent."); r.announced() shouldBe emptyList()
        r.hand.sent.size shouldBe 1; r.brainCalls shouldBe calls
    }

    @Test fun aDraftChangedAfterTheReadbackIsNotSentOnTheOldYes() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        val t = r.task(); r.controller.prepare(t.id, Payload(t.payload!!.fields + ("content" to "Dinner at 9"))) // the stored words changed
        r.owner("u2", "yes"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.announced() shouldBe listOf("Not sent.")
    }

    /** Codex review P1: a yes begun while the readback still played (its transcript arriving after it ended) is no answer. */
    @Test fun aYesBegunDuringTheReadbackIsNoAnswerEvenIfItArrivesAfter() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), BrainReply.Text(buildJsonObject {}, "Okay."))
        r.link.mic(ByteArray(4_800)) // audio began now (t ≈ 0)
        r.owner("u1", "tell FriendA dinner at 8"); r.call("c1"); advanceUntilIdle()
        advanceTimeBy(10_000)
        r.voice("v1", readback); advanceUntilIdle() // played out at t ≈ 10 s
        r.starts("u2", audioMs = 9_500); r.ends("u2", "yes"); advanceUntilIdle() // began at t ≈ 9.5 s, inside the readback
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }

    /** Codex review P1: a correction that began before the yes was understood holds the send, and calls it off. */
    @Test fun aCorrectionBegunBeforeTheYesWasUnderstoodCallsItOff() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.starts("u2"); r.starts("u3") // yes, then at once "wait…", both still being transcribed
        r.ends("u2", "yes"); advanceTimeBy(UNDO_MS + 1_000)
        r.hand.sent shouldBe emptyList() // u3 not understood yet: nothing goes
        r.ends("u3", "wait, make it 9"); advanceUntilIdle()
        r.hand.sent shouldBe emptyList(); r.announced() shouldBe listOf("Not sent.")
    }

    /** Codex review P2: a yes again while it is being sent reaches nobody; one message, one "Sent.". */
    @Test fun aYesAgainWhileSendingIsTakenAsTheSameYes() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), handMs = 5_000); offered(r)
        val calls = r.brainCalls
        r.owner("u2", "yes"); advanceTimeBy(UNDO_MS + 1_000)
        r.owner("u3", "yes"); advanceUntilIdle()
        r.hand.sent.size shouldBe 1; r.announced() shouldBe listOf("Sent."); r.brainCalls shouldBe calls
    }

    /** Codex review P2: the voice opens a call before the yes's transcript arrives: that call gets the outcome, never "nothing understood". */
    @Test fun aCallOpenedBeforeTheYesTranscriptGetsTheOutcome() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8")); offered(r)
        r.starts("u2"); r.link.message("""{"type":"input_audio_buffer.speech_stopped"}"""); r.link.message("""{"type":"input_audio_buffer.committed","item_id":"u2"}""")
        r.call("c2"); advanceTimeBy(500)
        r.link.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u2","transcript":"yes"}"""); advanceUntilIdle()
        r.results().last() shouldBe ("c2" to "Sent."); r.results().none { it.second == VoiceDesk.NO_WORDS } shouldBe true
        r.announced() shouldBe emptyList(); r.hand.sent.size shouldBe 1
    }

    /** Codex review P2: while the message waits, an unrelated question gets its answer, not the readback again. */
    @Test fun anUnrelatedQuestionWhileTheMessageWaitsGetsItsAnswer() = go {
        val r = Rig(this, draft("FriendA", "Dinner at 8"), BrainReply.Text(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject { put("text", "It is noon.") } } }, "It is noon.")); offered(r)
        r.owner("u2", "what time is it"); r.call("c2"); advanceUntilIdle()
        r.results().last() shouldBe ("c2" to "It is noon.")
        r.hand.sent shouldBe emptyList(); r.task().state shouldBe TaskState.NEEDS_APPROVAL
    }
}
