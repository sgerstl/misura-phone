package com.misura.phone

import android.app.Application
import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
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

/** The message card's Don't (button, swipe, TalkBack action): registered draft → Controller/Room → real Home → Agent.declineDraft → Controller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HomeDontTest {
    @get:Rule val rule = createComposeRule()
    private fun waitFor(text: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test fun dontLeavesTheMessageUnsentAndSaysLeftIt() = route { rule.onNodeWithText("Don't").performScrollTo().performClick() }
    @Test fun aSwipeLeftOnTheWaitingCardIsDont() = route {
        rule.onNode(hasDont).performTouchInput { swipeLeft(startX = width * .8f, endX = width * .1f, durationMillis = 300) }
    }
    @Test fun talkBackOffersDontOnTheCard() = route {
        val node = rule.onNode(hasDont).fetchSemanticsNode()
        rule.runOnIdle { node.config[SemanticsActions.CustomActions].first { it.label == "Don't" }.action() }
    }

    /** A spoken go arms the card: Undo takes Don't's place, and the card can't be swiped away while it counts down. */
    @Test fun anArmedCardShowsUndoAndCannotBeSwiped() = route(go = true) {
        rule.onNodeWithContentDescription("Hold to talk").performTouchInput { down(center); advanceEventTime(300); up() }
        waitFor("Undo")
        rule.onNodeWithText("Don't").assertDoesNotExist()
        rule.onNode(hasDont).assertDoesNotExist()
        rule.onNodeWithText("Undo").performClick()
        waitFor("Don't")
    }

    private val hasDont = SemanticsMatcher("has a Don't action") { n -> n.config.getOrNull(SemanticsActions.CustomActions)?.any { a -> a.label == "Don't" } == true }

    private class SaysOnRelease(val said: String) : com.misura.phone.voice.Voice {
        private var done: ((String?) -> Unit)? = null
        override fun start(onPartial: (String) -> Unit, onFinal: (String?) -> Unit): Boolean { done = onFinal; return true }
        override fun stop() { done?.invoke(said); done = null }
    }

    private fun route(go: Boolean = false, act: () -> Unit) {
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
        val drafter = ChatDrafter({ listOf(Chat("fixture-chat", "Recipient", "example.chat", 100)) }, { "Test chat" }, tasks, controller, System::currentTimeMillis, { listOf("example.chat") })
        val args = buildJsonObject { put("to", "Recipient"); put("text", "Test message") }
        var calls = 0
        val brain = object : Brain {
            override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply { calls++
                return BrainReply.Calls(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject { putJsonObject("functionCall") { put("name", DRAFT_MESSAGE); put("args", args) } } } },
                    listOf(ToolCall(null, DRAFT_MESSAGE, args))) }
        }
        val agent = Agent(sessions, brain, emptyList(), System::currentTimeMillis, scope, drafter = drafter)
        try {
            val id = runBlocking { agent.start("message Recipient", TurnOrigin.OWNER).also { id -> withTimeout(10_000) { while (sessions.load(id)?.status != SessionStatus.IDLE) delay(10) } } }
            val task = runBlocking { (sessions.load(id)!!.say as Say.Approve).taskId }
            rule.setContent { HomeScreen(agent, sessions, null, OpenRequest(id, 1), sends = Sends(tasks, controller, scope), voice = if (go) SaysOnRelease("go") else null) }
            waitFor("“Test message”"); waitFor("Send")
            rule.onNodeWithText("Edit").assertDoesNotExist() // Edit is gone: Send and Don't
            act()
            if (go) { assertEquals(TaskState.NEEDS_APPROVAL, runBlocking { tasks.load(task)!!.state }); return }
            waitFor(LEFT_IT)
            rule.onNodeWithText("Send").assertDoesNotExist()
            rule.onNodeWithText("Try again").assertDoesNotExist() // a declined card is no problem to retry
            runBlocking {
                val t = tasks.load(task)!!
                assertEquals(TaskState.CANCELLED, t.state)
                assertEquals(null, controller.approve(t.id, t.payload!!.digest()))
                assertEquals(Say.Answer(LEFT_IT), sessions.load(id)!!.say)
            }
            assertEquals(1, calls) // no model turn for Don't
            assertEquals(emptyList<String>(), commits.toList())
        } finally { scope.cancel(); db.close() }
    }
}
