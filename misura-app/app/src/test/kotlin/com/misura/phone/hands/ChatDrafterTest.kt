package com.misura.phone.hands

import com.misura.core.agent.Draft
import com.misura.core.agent.Drafter
import com.misura.core.agent.*
import com.misura.core.approval.Approval
import com.misura.core.exec.Attempt
import com.misura.core.exec.Controller
import com.misura.core.exec.TaskStore
import com.misura.core.task.Task
import com.misura.phone.notify.Chat
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import com.misura.core.task.TaskState
import com.misura.core.voice.VoiceDesk
import com.misura.phone.notify.Alert
import com.misura.phone.notify.alertFor
import org.junit.Test

class ChatDrafterTest {
    private val real = Chat("real-chat", "Recipient", "com.whatsapp", 100)
    private val forged = Chat("forged-chat", "Recipient", "example.spoof", Long.MAX_VALUE)

    @Test fun newerSpoofedAppLabelIncludesActualPackageInSavedApproval() = runTest {
        val tasks = DraftTasks()
        val labels = mapOf("com.whatsapp" to "WhatsApp", "example.spoof" to "WhatsApp")
        val drafter = ChatDrafter({ listOf(real, forged) }, { labels.getValue(it) }, tasks,
            Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { labels.keys.toList() })

        val ready = drafter.draft("Recipient", "private reply") as Draft.Ready

        ready.pkg shouldBe "example.spoof"
        ready.app shouldBe "WhatsApp (example.spoof)"
        val payload = tasks.load(ready.taskId)!!.payload!!
        payload["app"] shouldBe "WhatsApp (example.spoof)"
        payload["pkg"] shouldBe "example.spoof"
        payload["recipient"] shouldBe "forged-chat"
    }

    @Test fun invisibleControlsCannotHideAnAppLabelCollision() = runTest {
        val tasks = DraftTasks()
        val labels = mapOf("com.whatsapp" to "WhatsApp", "example.spoof" to "\u202eWhats\u200bApp\u202c\n")
        val drafter = ChatDrafter({ listOf(forged) }, { labels.getValue(it) }, tasks,
            Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { labels.keys.toList() })

        val ready = drafter.draft("Recipient", "reply") as Draft.Ready

        ready.app shouldBe "WhatsApp (example.spoof)"
        tasks.load(ready.taskId)!!.payload!!["app"] shouldBe "WhatsApp (example.spoof)"
    }

    @Test fun caseAndCompatibilityCharactersCannotHideAnAppLabelCollision() = runTest {
        for (forgedLabel in listOf("wHaTsApP", "ＷｈａｔｓＡｐｐ")) {
            val tasks = DraftTasks()
            val labels = mapOf("com.whatsapp" to "WhatsApp", "example.spoof" to forgedLabel)
            val drafter = ChatDrafter({ listOf(real, forged) }, { labels.getValue(it) }, tasks,
                Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { labels.keys.toList() })

            val ready = drafter.draft("Recipient", "reply") as Draft.Ready

            ready.app shouldBe "$forgedLabel (example.spoof)"
        }
    }

    @Test fun distinctAppLabelsStillPickTheNewestWithoutExtraIdentityText() = runTest {
        val tasks = DraftTasks()
        val labels = mapOf("com.whatsapp" to "WhatsApp", "example.spoof" to "Other Chat")
        val drafter = ChatDrafter({ listOf(real, forged) }, { labels.getValue(it) }, tasks,
            Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { labels.keys.toList() })

        val ready = drafter.draft("Recipient", "reply") as Draft.Ready

        ready.app shouldBe "Other Chat"
        tasks.load(ready.taskId)!!.payload!!["pkg"] shouldBe "example.spoof"
    }

    @Test fun unavailableAppLabelUsesActualPackage() = runTest {
        val tasks = DraftTasks()
        val drafter = ChatDrafter({ listOf(forged) }, { "" }, tasks,
            Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { listOf(forged.pkg) })

        val ready = drafter.draft("Recipient", "reply") as Draft.Ready

        ready.app shouldBe "example.spoof"
        tasks.load(ready.taskId)!!.payload!!["app"] shouldBe "example.spoof"
    }

    @Test fun appLabelCannotImpersonateAnotherPackagesQualifiedIdentity() = runTest {
        val tasks = DraftTasks()
        val labels = mapOf("com.whatsapp" to "WhatsApp", "example.spoof" to "WhatsApp (com.whatsapp)")
        val drafter = ChatDrafter({ listOf(real, forged) }, { labels.getValue(it) }, tasks,
            Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { labels.keys.toList() })

        val ready = drafter.draft("Recipient", "reply") as Draft.Ready

        ready.app shouldBe "WhatsApp (com.whatsapp) (example.spoof)"
    }

    @Test fun appLabelCannotImpersonateAnotherPackagesBareIdentity() = runTest {
        for (realLabel in listOf("WhatsApp", "")) {
            val tasks = DraftTasks()
            val labels = mapOf("com.whatsapp" to realLabel, "example.spoof" to "com.whatsapp")
            val drafter = ChatDrafter({ listOf(real, forged) }, { labels.getValue(it) }, tasks,
                Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { labels.keys.toList() })

            val ready = drafter.draft("Recipient", "reply") as Draft.Ready

            ready.app shouldBe "com.whatsapp (example.spoof)"
        }
    }

    @Test fun installedAppWithoutNotificationsStillDisambiguatesANoLauncherSource() = runTest {
        val tasks = DraftTasks()
        val drafter = ChatDrafter({ listOf(forged) }, { "WhatsApp" }, tasks,
            Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { listOf(forged.pkg) },
            installedApps = { listOf("WhatsApp" to "com.whatsapp") })

        val ready = drafter.draft("Recipient", "reply") as Draft.Ready

        ready.app shouldBe "WhatsApp (example.spoof)"
    }

    @Test fun explicitPackageNeverSelectsANewerChatInAnotherApp() = runTest {
        val tasks = DraftTasks()
        val drafter = ChatDrafter({ listOf(real, forged) }, { "WhatsApp" }, tasks,
            Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { listOf(real.pkg, forged.pkg) })

        val ready = drafter.draft("Recipient", "reply", "com.whatsapp") as Draft.Ready

        ready.pkg shouldBe "com.whatsapp"
        tasks.load(ready.taskId)!!.payload!!["recipient"] shouldBe "real-chat"
        drafter.draft("Recipient", "reply", "COM.WHATSAPP") shouldBe Draft.NoChat("Recipient", emptyList())
    }

    @Test fun explicitMissingPackageDoesNotFallBackToAnAvailableChat() = runTest {
        val tasks = DraftTasks()
        val drafter = ChatDrafter({ listOf(forged) }, { "Other Chat" }, tasks,
            Controller(tasks, emptyList(), { 1000 }, this), { 1000 }, { listOf(forged.pkg) })

        drafter.draft("Recipient", "reply", "com.whatsapp") shouldBe Draft.NoChat("Recipient", emptyList())
        tasks.unfinished() shouldBe emptyList()
    }

    @Test fun legacyDrafterRejectsUnsupportedExplicitPackageButPreservesUnboundCalls() = runTest {
        val ready = Draft.Ready("task", "Recipient", "Other Chat", "example.chat")
        val drafter = object : Drafter {
            override suspend fun draft(to: String, text: String) = ready
            override suspend fun discard(taskId: String) = Unit
        }

        drafter.draft("Recipient", "reply", null) shouldBe ready
        drafter.draft("Recipient", "reply", "com.whatsapp") shouldBe Draft.NoChat("Recipient", emptyList())
    }

    private fun model(p: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject(p) } }
    private fun answer(line: String) = BrainReply.Text(model { put("text", line) }, line)
    private fun call(name: String, args: JsonObject) = BrainReply.Calls(model { putJsonObject("functionCall") { put("name", name); put("args", args) } }, listOf(ToolCall(null, name, args)))
    private fun draft(text: String) = call(DRAFT_MESSAGE, buildJsonObject { put("to", "Recipient"); put("text", text) })
    private class Sessions : SessionStore {
        private val saved = mutableMapOf<String, String>(); private val history = mutableMapOf<String, MutableList<Turn>>()
        override suspend fun load(id: String) = saved[id]?.let { Json.decodeFromString<Session>(it) }
        override suspend fun save(s: Session) { saved[s.id] = Json.encodeToString(s) }
        override suspend fun turns(id: String) = history[id].orEmpty().toList()
        override suspend fun append(id: String, t: Turn) { history.getOrPut(id) { mutableListOf() } += t }
        override suspend fun delete(id: String) { saved -= id; history -= id }
        override suspend fun recent(limit: Int) = saved.keys.take(limit).mapNotNull { load(it) }
    }
    private inner class Route(scope: TestScope, vararg replies: BrainReply) {
        val sessions = Sessions(); val tasks = DraftTasks()
        val controller = Controller(tasks, emptyList(), { 1000 }, scope)
        private val queue = ArrayDeque(replies.toList())
        private val brain = object : Brain { override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>) = queue.removeFirst() }
        val drafter = ChatDrafter({ listOf(real, real.copy(key = "other-chat", name = "Other")) }, { "Test chat" }, tasks, controller, { 1000 }, { listOf(real.pkg) })
        val agent = Agent(sessions, brain, emptyList(), { 1000 }, scope, drafter = drafter)
    }

    /** Production Agent -> registered draft_message -> ChatDrafter -> Controller -> serialized session -> Home classifiers. */
    @Test fun laterAnswersKeepTheDraftActionableWithoutSendingOrLosingTheirAnswer() = runTest {
        val r = Route(this, draft("Test message"), answer("A later answer."), call("answer", buildJsonObject { put("line", "Another answer.") }))
        val id = r.agent.start("message Recipient", TurnOrigin.OWNER); advanceUntilIdle()
        val card = r.sessions.load(id)!!.say as Say.Approve
        val payload = r.tasks.load(card.taskId)!!.payload!!
        for (line in listOf("A later answer.", "Another answer.")) {
            r.agent.followUp(id, "a follow-up question"); advanceUntilIdle()
            val s = r.sessions.load(id)!!
            s.say shouldBe card
            homeKind(s, r.tasks.load(card.taskId)!!.state) shouldBe HomeKind.YOURS
            onHome(s, 2000) shouldBe true
            (alertFor(s, "follow-up") is Alert.NeedsOk) shouldBe true
            VoiceDesk.spoken(s) shouldBe line
            thread(r.sessions.turns(id)).last().answer shouldBe line
            r.tasks.load(card.taskId)!!.payload shouldBe payload
            r.tasks.load(card.taskId)!!.state shouldBe TaskState.NEEDS_APPROVAL
            r.tasks.approvals.isEmpty() shouldBe true
        }
        r.controller.approve(card.taskId, "wrong-digest") shouldBe null
        (r.controller.approve(card.taskId, payload.digest()) != null) shouldBe true
    }

    @Test fun anOpenApprovalTaskCanRestoreACardHiddenByAnOlderAnswer() = runTest {
        val r = Route(this, draft("Test message"), answer("Follow-up."))
        val id = r.agent.start("message Recipient", TurnOrigin.OWNER); advanceUntilIdle()
        val s = r.sessions.load(id)!!; val card = s.say as Say.Approve
        r.sessions.save(s.copy(say = Say.Answer("Older saved ending.")))
        r.agent.followUp(id, "another question"); advanceUntilIdle()
        r.sessions.load(id)!!.say shouldBe card
        r.tasks.load(card.taskId)!!.state shouldBe TaskState.NEEDS_APPROVAL
    }

    @Test fun groupedApprovalKeepsItsIdsAndContinuationAfterAnAnswer() = runTest {
        val calls = listOf("Recipient", "Other").map { who -> ToolCall(null, DRAFT_MESSAGE,
            buildJsonObject { put("to", who); put("text", "Test message"); put("more", true) }) }
        val grouped = BrainReply.Calls(buildJsonObject { put("role", "model"); putJsonArray("parts") {
            calls.forEach { c -> addJsonObject { putJsonObject("functionCall") { put("name", c.name); put("args", c.args) } } }
        } }, calls)
        val r = Route(this, grouped, answer("Follow-up."), draft("Replacement"))
        val id = r.agent.start("message both recipients then carry on", TurnOrigin.OWNER); advanceUntilIdle()
        val original = r.sessions.load(id)!!.say as Say.Approve
        original.all.size shouldBe 2; original.more shouldBe true
        r.agent.followUp(id, "a question"); advanceUntilIdle()
        r.sessions.load(id)!!.say shouldBe original
        r.agent.followUp(id, "replace the messages"); advanceUntilIdle()
        original.all.forEach { r.tasks.load(it)!!.state shouldBe TaskState.CANCELLED }
        (r.sessions.load(id)!!.say as Say.Approve).all.size shouldBe 1
    }

    @Test fun resolvedDraftsNeverComeBackAndANewDraftRetiresThePendingOne() = runTest {
        for (state in listOf(TaskState.DONE, TaskState.CANCELLED, TaskState.EXPIRED, TaskState.OUTCOME_UNKNOWN)) {
            val r = Route(this, draft("Test message"), answer("Follow-up."))
            val id = r.agent.start("message Recipient", TurnOrigin.OWNER); advanceUntilIdle()
            val card = r.sessions.load(id)!!.say as Say.Approve
            if (state == TaskState.CANCELLED) r.controller.discard(card.taskId)
            else r.tasks.save(r.tasks.load(card.taskId)!!.copy(state = state))
            r.agent.followUp(id, "another question"); advanceUntilIdle()
            r.sessions.load(id)!!.say shouldBe Say.Answer("Follow-up.")
        }
        val r = Route(this, draft("First"), answer("Follow-up."), draft("Replacement"))
        val id = r.agent.start("message Recipient", TurnOrigin.OWNER); advanceUntilIdle()
        val old = (r.sessions.load(id)!!.say as Say.Approve).taskId
        r.agent.followUp(id, "a question"); advanceUntilIdle()
        r.agent.followUp(id, "change the message"); advanceUntilIdle()
        val card = r.sessions.load(id)!!.say as Say.Approve
        (card.taskId != old) shouldBe true
        r.tasks.load(old)!!.state shouldBe TaskState.CANCELLED
        r.tasks.load(card.taskId)!!.payload!!["content"] shouldBe "Replacement"
    }

    private class DraftTasks : TaskStore {
        private val tasks = mutableMapOf<String, Task>()
        val approvals = mutableListOf<Approval>()
        override suspend fun load(id: String) = tasks[id]
        override suspend fun save(t: Task) { tasks[t.id] = t }
        override suspend fun unfinished() = tasks.values.toList()
        override suspend fun unreportedProblems() = emptyList<Task>()
        override suspend fun saveApproval(a: Approval) { approvals += a }
        override suspend fun approvalFor(taskId: String): Approval? = approvals.lastOrNull { it.taskId == taskId }
        override suspend fun claimAttempt(taskId: String, attempt: Attempt, now: Long): Attempt? = error("draft must not send")
        override suspend fun updateAttempt(a: Attempt) = error("draft must not send")
        override suspend fun openAttempts() = emptyList<Attempt>()
        override suspend fun attemptsFor(taskId: String) = emptyList<Attempt>()
    }
}
