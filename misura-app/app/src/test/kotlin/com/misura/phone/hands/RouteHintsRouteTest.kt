package com.misura.phone.hands

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import com.misura.phone.store.StorageCipher
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

/**
 * Foundation step 4: apps a person was reached in, learned from confirmed sends only, and named on the next quick-reply miss.
 * Route: Agent → draft_message → ChatDrafter (no live chat) → use_app (prepares the message as a task) → Home's approve + execute →
 * Controller → hand → onSent → RouteLearning → RouteHints; a restart is a new store over the same preferences.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RouteHintsRouteTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("route-hints-${System.nanoTime()}", Context.MODE_PRIVATE)
    private fun hints() = RouteHints(prefs, StorageCipher({ key }, { }))

    private class Mem : SessionStore {
        val s = LinkedHashMap<String, Session>(); val t = HashMap<String, MutableList<Turn>>()
        override suspend fun load(id: String) = s[id]
        override suspend fun save(x: Session) { s[x.id] = x }
        override suspend fun turns(id: String) = t[id].orEmpty().toList()
        override suspend fun append(id: String, x: Turn) { t.getOrPut(id) { mutableListOf() } += x }
        override suspend fun delete(id: String) { s -= id }
        override suspend fun recent(limit: Int) = s.values.toList()
        fun forTask(id: String) = s.values.firstOrNull { x -> x.steps.any { it.taskId == id } || id in (x.say as? Say.Approve)?.all.orEmpty() }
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
    /** The in-app send: confirmed, or (seen = false) never seen, so it stays unknown. */
    private class AppHand(val seen: Boolean) : Hand {
        override val id = "app"; override val channel = "app_send"; override val lock: String? = null
        override suspend fun prepare(p: Payload) = HandResult.Prepared(p)
        override suspend fun commit(attemptId: String, p: Payload) = if (seen) HandResult.Ok("shown") else HandResult.Uncertain("not seen")
        override suspend fun check(attemptId: String, p: Payload, dispatchedAt: Long) = if (seen) HandResult.Ok("shown") else HandResult.Uncertain("not seen")
        override suspend fun cancel(attemptId: String) = HandResult.Unavailable("no")
    }
    private fun model(p: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject(p) } }
    private fun call(name: String, a: JsonObject) = BrainReply.Calls(model { putJsonObject("functionCall") { put("name", name); put("args", a) } }, listOf(ToolCall(null, name, a)))
    private fun draft(to: String, text: String) = call(DRAFT_MESSAGE, buildJsonObject { put("to", to); put("text", text) })
    private fun useApp(goal: String) = call("use_app", buildJsonObject { put("app", "com.whatsapp"); put("goal", goal) })

    private inner class Rig(scope: TestScope, seen: Boolean, vararg replies: BrainReply) {
        val store = Mem(); val tasks = Tasks(); val hints = hints(); val saw = mutableListOf<String>()
        val controller = Controller(tasks, listOf(AppHand(seen)), { 1000 }, scope, reconcileDelays = emptyList())
        val drafter = ChatDrafter({ emptyList() }, { if (it == "com.whatsapp") "WhatsApp" else it }, tasks, controller, { 1000 }, { listOf("com.whatsapp") }, hints = hints)
        val learning = RouteLearning({ store.forTask(it) }, store::turns, tasks, hints)
        private val queue = ArrayDeque(replies.toList())
        private val brain = object : Brain { override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply { saw += turns.last().content.toString(); return queue.removeFirst() } }
        /** use_app as UseApp's preparation leaves it: the typed message is a task; only its id comes back. */
        private val app = object : Tool {
            override val spec = ToolSpec("use_app", "test", buildJsonObject {})
            override suspend fun run(args: JsonObject): JsonObject {
                val id = drafter.prepared(Payload(mapOf("channel" to "app_send", "recipient" to "com.whatsapp:Bob Smith", "name" to "Bob Smith", "content" to "hi", "pkg" to "com.whatsapp", "app" to "WhatsApp")))
                return buildJsonObject { putJsonObject("prepared") { put("taskId", id) } }
            }
            override fun label(args: JsonObject) = "WhatsApp"; override fun summary(result: JsonObject): String? = null
        }
        val agent = Agent(store, brain, listOf(app), { 1000 }, scope, drafter = drafter)
        init { controller.onSent = { t -> scope.launch { learning.sent(t) } } } // as MisuraGraph wires it
        /** Home's Send on the card in front. */
        suspend fun send(id: String) { val a = store.load(id)!!.say as Say.Approve; val t = tasks.load(a.taskId)!!; controller.approve(t.id, t.payload!!.digest())?.let { controller.execute(t.id) } }
    }

    @Test fun aConfirmedSendTeachesTheAppAndTheNextMissNamesIt() = runTest {
        val r = Rig(this, seen = true, draft("Bob", "hi"), useApp("send hi to Bob"))
        val id = r.agent.start("tell Bob hi", TurnOrigin.OWNER); advanceUntilIdle()
        r.send(id); advanceUntilIdle()
        r.hints.of("bob").map { it.pkg to it.count } shouldBe listOf("com.whatsapp" to 1)
        // A restart: a new store over the same preferences, a new request.
        val r2 = Rig(this, seen = true, draft("Bob", "see you"), BrainReply.Text(model { put("text", "ok") }, "ok"))
        r2.agent.start("tell Bob see you", TurnOrigin.OWNER); advanceUntilIdle()
        r2.saw[1] shouldContain "Earlier confirmed messages to \\\"Bob\\\" went through WhatsApp = com.whatsapp (once). Use use_app with that app, without searching other apps"
    }

    @Test fun nothingIsLearnedFromAnUnconfirmedSendOrANameTheOwnerDidNotSay() = runTest {
        val unknown = Rig(this, seen = false, draft("Bob", "hi"), useApp("send hi to Bob"))
        val id = unknown.agent.start("tell Bob hi", TurnOrigin.OWNER); advanceUntilIdle()
        unknown.send(id); advanceUntilIdle()
        unknown.hints.of("bob") shouldBe emptyList()
        val unsaid = Rig(this, seen = true, draft("Bob", "hi"), useApp("send hi to Bob"))
        val id2 = unsaid.agent.start("message him hi", TurnOrigin.OWNER); advanceUntilIdle() // the model chose "Bob"; the owner never said it
        unsaid.send(id2); advanceUntilIdle()
        unsaid.hints.of("bob") shouldBe emptyList()
    }

    @Test fun anExplicitOtherAppIsNotSteeredToTheLearnedOne() = runTest {
        hints().record("Bob", "com.whatsapp", "a1")
        val r = Rig(this, seen = true, call(DRAFT_MESSAGE, buildJsonObject { put("to", "Bob"); put("text", "hi"); put("app", "org.telegram.messenger") }), BrainReply.Text(model { put("text", "ok") }, "ok"))
        r.agent.start("tell Bob hi on Telegram", TurnOrigin.OWNER); advanceUntilIdle()
        r.saw[1] shouldNotContain "Earlier confirmed"
    }
}
