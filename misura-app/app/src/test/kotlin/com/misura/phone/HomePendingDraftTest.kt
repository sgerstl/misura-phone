package com.misura.phone

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.misura.core.agent.*
import com.misura.core.exec.Controller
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
    private fun waitFor(text: String) = rule.waitUntil(10_000) { runCatching { rule.onNodeWithText(text).assertExists() }.isSuccess }

    @Test fun laterAnswerLeavesMessageVisibleOnHomeAndSendCardInSession() = route(masked = false)
    @Test fun olderMaskedDraftIsStillVisibleWithoutAnotherModelTurn() = route(masked = true)

    private fun route(masked: Boolean) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(app, MisuraDb::class.java).build()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = StorageCipher({ key }, {})
        val tasks = RoomTaskStore(db, cipher); val sessions = RoomSessionStore(db, cipher = cipher)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = Controller(tasks, emptyList(), System::currentTimeMillis, scope)
        val drafter = ChatDrafter({ listOf(Chat("fixture-chat", "Recipient", "example.chat", 100)) }, { "Test chat" }, tasks,
            controller, System::currentTimeMillis, { listOf("example.chat") })
        val args = buildJsonObject { put("to", "Recipient"); put("text", "Test message") }
        var first = true
        val brain = object : Brain {
            override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
                if (!first) return BrainReply.Text(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject { put("text", "A later answer.") } } }, "A later answer.")
                first = false
                return BrainReply.Calls(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject {
                    putJsonObject("functionCall") { put("name", DRAFT_MESSAGE); put("args", args) }
                } } }, listOf(ToolCall(null, DRAFT_MESSAGE, args)))
            }
        }
        val agent = Agent(sessions, brain, emptyList(), System::currentTimeMillis, scope, drafter = drafter)
        try {
            val task = runBlocking {
                val id = agent.start("message Recipient", TurnOrigin.OWNER)
                withTimeout(10_000) { while (sessions.load(id)?.status != SessionStatus.IDLE) delay(10) }
                val task = (sessions.load(id)!!.say as Say.Approve).taskId
                agent.followUp(id, "a follow-up question").join()
                if (masked) sessions.save(sessions.load(id)!!.copy(say = Say.Answer("A later answer.")))
                task
            }
            rule.setContent { HomeScreen(agent, sessions, null, null, sends = Sends(tasks, controller, scope)) }
            waitFor("Message to Recipient")
            rule.onNodeWithText("Message to Recipient").performClick()
            waitFor("“Test message”")
            waitFor("Send")
            waitFor("A later answer.")
            assertEquals(TaskState.NEEDS_APPROVAL, runBlocking { tasks.load(task)!!.state })
            assertEquals(null, runBlocking { tasks.approvalFor(task) })
        } finally { scope.cancel(); db.close() }
    }
}
