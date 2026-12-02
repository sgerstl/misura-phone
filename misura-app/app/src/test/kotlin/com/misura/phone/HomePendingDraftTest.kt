package com.misura.phone

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.misura.core.agent.*
import com.misura.core.exec.Controller
import com.misura.core.exec.Hand
import com.misura.core.exec.HandResult
import com.misura.core.task.Payload
import com.misura.core.task.TaskState
import com.misura.phone.hands.ChatDrafter
import com.misura.phone.notify.Chat
import com.misura.phone.store.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

/** Registered draft tool -> Controller/Room -> later answer -> real Home row -> real session approval card. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HomePendingDraftTest {
    @get:Rule val rule = createComposeRule()
    private fun waitFor(text: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test fun laterAnswerLeavesMessageVisibleOnHomeAndSendCardInSession() = route(masked = false)
    @Test fun olderMaskedDraftIsStillVisibleWithoutAnotherModelTurn() = route(masked = true)

    @Test fun recoveredCardSendTapUndismissesAndNotifiesAllSent() = route(masked = true, tap = true)
    @Test fun recoveredPartialGroupRetriesOnlyTheUnsentMessage() = route(masked = true, partial = true)
    @Test fun legacyDraftCannotReturnAfterItsReplacementIsSent() = route(masked = false, legacy = true)
    @Test fun failedFollowUpShowsBothProblemAndPendingCard() = route(masked = false, problem = true)
    @Test fun recoveredDraftFromFailedFollowUpCanNotifyAllSent() = route(masked = false, problem = true, tap = true)
    @Test fun questionChoiceBesidePendingCardUsesTheAgentQueue() = route(masked = false, question = true)
    @Test fun ownerDiscardRemovesHomeApprovalAndCannotBeApprovedAfterwards() = route(masked = false, discard = true)

    private fun route(masked: Boolean, tap: Boolean = false, partial: Boolean = false, legacy: Boolean = false, problem: Boolean = false, question: Boolean = false, discard: Boolean = false) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(app, MisuraDb::class.java).build()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = StorageCipher({ key }, {})
        val tasks = RoomTaskStore(db, cipher); val sessions = RoomSessionStore(db, cipher = cipher)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val commits = java.util.concurrent.CopyOnWriteArrayList<String>()
        val hand = object : Hand {
            override val id = "fixture"; override val channel = "reply"; override val lock: String? = null
            override suspend fun prepare(p: Payload) = HandResult.Prepared(p)
            override suspend fun commit(attemptId: String, p: Payload): HandResult { commits += p["content"]!!; return HandResult.Ok("fixture sent") }
            override suspend fun check(attemptId: String, p: Payload, dispatchedAt: Long) = HandResult.Ok("fixture confirmed")
            override suspend fun cancel(attemptId: String) = HandResult.Unavailable("fixture")
        }
        val controller = Controller(tasks, listOf(hand), System::currentTimeMillis, scope)
        val drafter = ChatDrafter({ listOf(Chat("fixture-chat", "Recipient", "example.chat", 100), Chat("fixture-other", "Other", "example.chat", 100)) }, { "Test chat" }, tasks,
            controller, System::currentTimeMillis, { listOf("example.chat") })
        val args = buildJsonObject { put("to", "Recipient"); put("text", "Test message") }
        var first = true
        var retry = false
        var replacing = false
        var retryAgain = false
        var discardCalled = false
        val brain = object : Brain {
            override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
                if (!first && discard) {
                    val name = if (tools.singleOrNull()?.name == OWNER_ASKED_TOOL) OWNER_ASKED_TOOL else if (!discardCalled) "discard_draft" else "answer"
                    val a = buildJsonObject { when (name) {
                        OWNER_ASKED_TOOL -> put("asked", true)
                        "answer" -> put("line", "Not sending it.")
                        else -> discardCalled = true
                    } }
                    return BrainReply.Calls(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject {
                        putJsonObject("functionCall") { put("name", name); put("args", a) }
                    } } }, listOf(ToolCall(null, name, a)))
                }
                if (!first && problem) throw BrainError("fixture", code = "400")
                if (!first && question && !turns.last().content.toString().contains("I picked Morning")) {
                    val ask = buildJsonObject { put("line", "Which time?"); putJsonArray("choices") { add("Morning"); add("Evening") } }
                    return BrainReply.Calls(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject {
                        putJsonObject("functionCall") { put("name", "ask"); put("args", ask) }
                    } } }, listOf(ToolCall(null, "ask", ask)))
                }
                if (retry) {
                    if (retryAgain) check(turns.last().content.toString().contains("That last message did not go out"))
                    else {
                        check(turns.last().content.toString().contains("number 1 went out"))
                        check(turns.last().content.toString().contains("number 2 did not"))
                    }
                    val again = buildJsonObject { put("to", "Other"); put("text", if (retryAgain) "Second retry" else "Retry message") }
                    return BrainReply.Calls(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject {
                        putJsonObject("functionCall") { put("name", DRAFT_MESSAGE); put("args", again) }
                    } } }, listOf(ToolCall(null, DRAFT_MESSAGE, again)))
                }
                if (!first && !replacing) return BrainReply.Text(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject { put("text", "A later answer.") } } }, "A later answer.")
                first = false
                val calls = listOf(ToolCall(null, DRAFT_MESSAGE, args)) + if (partial) listOf(ToolCall(null, DRAFT_MESSAGE,
                    buildJsonObject { put("to", "Other"); put("text", "Other message") })) else emptyList()
                return BrainReply.Calls(buildJsonObject { put("role", "model"); putJsonArray("parts") { calls.forEach { c -> addJsonObject {
                    putJsonObject("functionCall") { put("name", c.name); put("args", c.args) }
                } } } }, calls)
            }
        }
        val allSent = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun newAgent() = Agent(sessions, brain, emptyList(), System::currentTimeMillis, scope, drafter = drafter, onAllSent = { allSent += it.id })
        var agent = newAgent()
        controller.onSent = { t -> scope.launch { agent.taskSent(t.id) { tasks.load(it)?.state == TaskState.DONE } } }
        try {
            val task = runBlocking {
                val id = agent.start("message Recipient", TurnOrigin.OWNER)
                withTimeout(10_000) { while (sessions.load(id)?.status != SessionStatus.IDLE) delay(10) }
                val task = (sessions.load(id)!!.say as Say.Approve).taskId
                if (legacy) {
                    replacing = true
                    agent.followUp(id, "replace the message").join()
                    replacing = false
                    val b = (sessions.load(id)!!.say as Say.Approve).taskId
                    tasks.save(tasks.load(task)!!.copy(state = TaskState.NEEDS_APPROVAL))
                    controller.approve(b, tasks.load(b)!!.payload!!.digest())!!
                    controller.execute(b)
                    agent.followUp(id, "a later question").join()
                    assertEquals(Say.Answer("A later answer."), sessions.load(id)!!.say)
                    assertEquals(TaskState.CANCELLED, tasks.load(task)!!.state)
                    assertEquals(TaskState.DONE, tasks.load(b)!!.state)
                    assertEquals(listOf("Test message"), commits.toList())
                    return@runBlocking id to b
                }
                if (!discard) agent.followUp(id, "a follow-up question").join()
                if (partial) {
                    val card = sessions.load(id)!!.say as Say.Approve
                    tasks.save(tasks.load(card.taskId)!!.copy(state = TaskState.DONE))
                    tasks.save(tasks.load(card.also.single().taskId)!!.copy(state = TaskState.FAILED))
                }
                if (masked) sessions.save(sessions.load(id)!!.copy(say = Say.Answer("A later answer.")))
                id to task
            }
            if (legacy) return
            agent = newAgent() // A fresh process has no live session queues.
            runBlocking { agent.recover() } // Same startup route as MisuraApp, before Home reads saved state.
            rule.setContent { HomeScreen(agent, sessions, null, null, sends = Sends(tasks, controller, scope)) }
            val row = if (partial) "2 messages" else "Message to Recipient"
            waitFor(row)
            if (discard) {
                runBlocking { agent.followUp(task.first, "don't send it").join() }
                rule.waitUntil(10_000) { rule.onAllNodesWithText(row).fetchSemanticsNodes().isEmpty() }
                rule.onNodeWithText("Send").assertDoesNotExist()
                runBlocking {
                    val t = tasks.load(task.second)!!
                    assertEquals(TaskState.CANCELLED, t.state)
                    assertEquals(null, tasks.approvalFor(t.id))
                    assertEquals(null, controller.approve(t.id, t.payload!!.digest()))
                    assertEquals(Say.Answer("Not sending it."), sessions.load(task.first)!!.say)
                    newAgent().recover()
                    assertEquals(Say.Answer("Not sending it."), sessions.load(task.first)!!.say)
                }
                assertEquals(emptyList<String>(), commits.toList())
                return
            }
            rule.onNodeWithText(row).performClick()
            if (partial) {
                waitFor("Retry 1 unsent")
                retry = true
                rule.onNodeWithText("Retry 1 unsent").performClick()
                waitFor("“Retry message”")
                val stored = runBlocking { sessions.load(task.first)!! }
                val replacement = stored.say as Say.Approve
                assertEquals(1, replacement.all.size)
                assertEquals("Other", replacement.name)
                assertEquals(emptyList<String>(), commits.toList())
                // The next retry is after SENT_NOTE. Recover its failed card, then use Home's real Try again tap.
                runBlocking {
                    tasks.save(tasks.load(replacement.taskId)!!.copy(state = TaskState.FAILED))
                    sessions.save(stored.copy(say = Say.Answer("Older saved ending.")))
                    newAgent().recover()
                }
                waitFor("Try again")
                retryAgain = true
                rule.onNodeWithText("Try again").performClick()
                waitFor("“Second retry”")
                val retried = runBlocking { sessions.load(task.first)!!.say as Say.Approve }
                assertEquals("Other", retried.name)
                assertEquals(1, retried.all.size)
                assertEquals(emptyList<String>(), commits.toList())
                return
            }
            waitFor("“Test message”")
            waitFor("Send")
            when {
                problem -> waitFor("Misura can't reach the model (400).")
                question -> {
                    waitFor("Which time?")
                    rule.onNodeWithText("Morning").performClick()
                    waitFor("A later answer.")
                    assertEquals(task.second, runBlocking { (sessions.load(task.first)!!.say as Say.Approve).taskId })
                }
                else -> waitFor("A later answer.")
            }
            assertEquals(TaskState.NEEDS_APPROVAL, runBlocking { tasks.load(task.second)!!.state })
            assertEquals(null, runBlocking { tasks.approvalFor(task.second) })
            if (tap) {
                runBlocking { agent.dismiss(task.first).await() }
                rule.onNodeWithText("Send").performScrollTo().performClick()
                try { rule.waitUntil(10_000) { allSent.contains(task.first) } }
                catch (e: Throwable) { throw AssertionError(runBlocking { "callback missing: status=${sessions.load(task.first)?.status} dismissed=${sessions.load(task.first)?.dismissedAt} task=${tasks.load(task.second)?.state} commits=$commits" }, e) }
                assertEquals(listOf("Test message"), commits.toList())
                assertEquals(null, runBlocking { sessions.load(task.first)!!.dismissedAt })
                assertEquals(TaskState.DONE, runBlocking { tasks.load(task.second)!!.state })
            }
        } finally { scope.cancel(); db.close() }
    }
}
