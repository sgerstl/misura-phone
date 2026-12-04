package com.misura.phone.hidden

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import com.misura.core.agent.Agent
import com.misura.core.agent.TurnOrigin
import com.misura.core.agent.Brain
import com.misura.core.agent.BrainReply
import com.misura.core.agent.Say
import com.misura.core.agent.SessionStatus
import com.misura.core.agent.ToolCall
import com.misura.core.agent.ToolSpec
import com.misura.core.agent.Turn
import com.misura.core.exec.Controller
import com.misura.core.task.TaskState
import com.misura.phone.ASK_FIELD
import com.misura.phone.HomeScreen
import com.misura.phone.Sends
import com.misura.phone.hands.AppSendHand
import com.misura.phone.hands.ChatDrafter
import com.misura.phone.hands.UseApp
import com.misura.phone.store.MisuraDb
import com.misura.phone.store.RoomSessionStore
import com.misura.phone.store.RoomTaskStore
import com.misura.phone.voice.live.OpenAiVoice
import com.misura.phone.voice.live.VoiceLink
import com.misura.phone.voice.live.VoiceOut
import com.misura.phone.voice.live.VoiceSocket
import com.misura.phone.voice.live.VoiceWork
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.concurrent.thread

/**
 * Foundation steps 1–2: a message typed in an app and stopped before Send is a controller task. Its card lives on its own (an
 * unrelated question does not take it away) and Send presses the prepared control: no model turn, no hand round, one message.
 * Production wiring end to end: Home (typed) or VoiceLink → VoiceWork → Agent → real UseApp on the testapp fixture → Controller →
 * AppSendHand. Needs Shizuku running with Misura granted (like [HiddenChatTest]).
 */
class PreparedSendTest {
    @get:Rule val rule = createComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dbName = "prepared-send-test.db"
    private lateinit var db: MisuraDb
    private lateinit var screen: ShizukuHiddenScreen
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val hands = mutableListOf<UseApp>()

    private fun shell(cmd: String): String {
        val pfd = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(cmd)
        var out = ""
        val reader = thread(isDaemon = true) { out = runCatching { ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText() }.getOrDefault("") }
        reader.join(20_000)
        check(!reader.isAlive) { runCatching { pfd.close() }; "shell timed out: $cmd" }
        return out
    }

    @Before fun setUp() {
        HiddenSize.pin(1080, 2400, 480)
        repeat(50) { if (ShizukuBridge.ready()) return@repeat; Thread.sleep(100) }
        check(ShizukuBridge.ready()) { "Shizuku not running or Misura not granted" }
        if (!ScreenReader.connected()) {
            shell("settings put secure enabled_accessibility_services null"); Thread.sleep(300)
            shell("settings put secure enabled_accessibility_services $A11Y"); shell("settings put secure accessibility_enabled 1")
        }
        repeat(50) { if (ScreenReader.connected()) return@repeat; Thread.sleep(100) }
        check(ScreenReader.connected()) { "accessibility service not connected" }
        // The fake chat knows FriendB, so its start page lists the chat.
        shell("am force-stop $TEST_PKG") // no HOME key: Misura is the launcher, and its real Home would take the typed words
        shell("am broadcast --include-stopped-packages -a com.misura.testapp.POST -p $TEST_PKG --es conv FriendB --es sender FriendB --es text hi")
        Thread.sleep(1_500)
        screen = ShizukuHiddenScreen(ctx)
        ctx.deleteDatabase(dbName); db = MisuraDb.open(ctx, dbName)
    }

    @After fun tearDown(): Unit = runBlocking { hands.forEach { runCatching { it.releaseParked() } }; db.close(); ctx.deleteDatabase(dbName) }

    // ---- scripted models ----
    private fun model(p: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject { put("role", "model"); put("parts", buildJsonArray { add(buildJsonObject(p)) }) }
    private fun useAppCall(goal: String): () -> BrainReply = {
        val a = buildJsonObject { put("app", TEST_PKG); put("goal", goal) }
        BrainReply.Calls(model { put("functionCall", buildJsonObject { put("name", "use_app"); put("args", a) }) }, listOf(ToolCall(null, "use_app", a)))
    }
    private fun says(t: String): () -> BrainReply = { BrainReply.Text(model { put("text", t) }, t) }
    private class Script(vararg replies: () -> BrainReply) : Brain {
        private val q = ArrayDeque(replies.toList()); var calls = 0
        /** Per call: the system prompt and the newest turn as the model got them (the tool result it answers). */
        val saw = mutableListOf<Pair<String, String>>()
        override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply { calls++; saw += system to turns.last().content.toString(); return q.removeFirst()() }
    }
    /** The hand model: open FriendB's chat, type the words, tap Send naming the chat. Counts its rounds. */
    private inner class Hand(val text: String, val types: Boolean = true, val title: String = "FriendB") : Brain {
        var rounds = 0
        /** On the screen shown last (the turn can also carry earlier screens). */
        private fun at(t: String, words: String) = Regex("""\[(\d+)] \w+ \\"${Regex.escape(words)}\\"""").findAll(t).last().groupValues[1].toInt()
        override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
            val t = turns.last().content.toString()
            // Without typing, the Send tap comes straight after opening the chat.
            val (name, args) = when (rounds++.let { if (!types && it >= 1) it + 1 else it }) {
                0 -> "tap" to buildJsonObject { put("i", at(t, title)) }
                1 -> "type" to buildJsonObject { put("i", Regex("""\[(\d+)] field""").find(t)!!.groupValues[1].toInt()); put("text", text) }
                2 -> "tap" to buildJsonObject { put("i", at(t, "Send")); put("to", at(t, title)) }
                else -> "done" to buildJsonObject { put("result", "ok") }
            }
            return BrainReply.Calls(buildJsonObject {}, listOf(ToolCall(null, name, args)))
        }
    }

    /** The production wiring of MisuraGraph for this route: UseApp's stopped message → ChatDrafter.prepared → Controller → AppSendHand. */
    private inner class Rig(val main: Script, val hand: Hand, tap: (suspend (DisplaySession, Int, Int) -> Boolean?)? = null, val hints: com.misura.phone.hands.RouteHints? = null, parkMs: Long = 5 * 60_000) {
        val store = RoomSessionStore(db); val tasks = RoomTaskStore(db)
        val useApp = UseApp(screen, hand, maxActions = 6, scope = scope, parkMs = parkMs, log = { android.util.Log.i("MisuraAgent", it) }).also { hands += it }
        val sendHand = if (tap == null) AppSendHand(useApp) else AppSendHand(useApp, tap = tap)
        val controller = Controller(tasks, listOf(sendHand), System::currentTimeMillis, scope, reconcileDelays = listOf(300L, 300L))
        val drafter = ChatDrafter({ emptyList() }, { "Testchat" }, tasks, controller, System::currentTimeMillis, { emptyList() }, hints = hints)
        init {
            useApp.prepareSend = drafter::prepared
            // As MisuraGraph: a confirmed send teaches the route (step 4).
            hints?.let { h -> val learning = com.misura.phone.hands.RouteLearning(store::sessionForTask, store::turns, tasks, h); controller.onSent = { t -> scope.launch { learning.sent(t) } } }
        }
        val agent = Agent(store, main, listOf(useApp), System::currentTimeMillis, scope, turnTimeoutMs = 300_000, drafter = drafter)
        fun home(voice: com.misura.phone.voice.Voice? = null) = rule.setContent { HomeScreen(agent, store, photos = null, openRequest = null, sends = Sends(tasks, controller, scope), voice = voice) }
        /** The message task behind the latest session's card (the card is drawn from it). */
        fun message() = runBlocking { (store.recent(5).firstOrNull()?.say as? Say.Approve)?.let { tasks.load(it.taskId) } }
    }

    private fun waitText(t: String, ms: Long = 30_000) = rule.waitUntil(ms) { rule.onAllNodes(hasText(t, substring = true)).fetchSemanticsNodes().isNotEmpty() }
    private fun ask(text: String) {
        rule.onNodeWithContentDescription(ASK_FIELD).performTextInput(text)
        rule.onNodeWithText("Ask").performClick()
        // Like a person, the next action comes after the keyboard has closed (as HomeFlowTest waits).
        val a = (rule as androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>).activity
        rule.waitUntil(5_000) { var open = true
            rule.runOnUiThread { open = (androidx.core.view.ViewCompat.getRootWindowInsets(a.window.decorView)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0) > 0 }
            !open }
    }

    /** Opens the chat on a fresh hidden screen and counts our bubbles with exactly [text], and what the field holds. */
    private fun chatNow(text: String, who: String = "FriendB"): Pair<Int, String?> = runBlocking {
        val s = screen.open(720, 1600, 320)
        try {
            check(TestChatScript(screen, ScreenReader).openChat(s, who))
            var tree = ScreenReader.read(s); repeat(20) { if (tree != null) return@repeat; delay(100); tree = ScreenReader.read(s) }
            val t = tree!!
            // The field as the hand reads it: a hint alone ("Message") is no text.
            t.count { it.text == text && it.viewId != ENTRY } to com.misura.phone.hands.flatten(t, UseApp.W, UseApp.H, max = Int.MAX_VALUE).firstOrNull { it.editable }?.text
        } finally { screen.close(s) }
    }

    @Test fun typedOnHomeTheCardOutlivesAnUnrelatedQuestionAndSendPressesThePreparedControlOnce() {
        val hand = Hand("hello there")
        val r = Rig(Script(useAppCall("send hello there to FriendB"), says("It is noon.")), hand)
        r.home()
        ask("tell FriendB hello there")
        rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }; waitText("Send")
        r.message()!!.state shouldBe TaskState.NEEDS_APPROVAL // a task of its own, waiting for the go
        val handRounds = hand.rounds
        ask("what time is it"); waitText("It is noon.")
        // The answer did not take the message away: the card still shows it, the task still waits.
        rule.onNodeWithText("Send", substring = true).assertExists(); rule.onNodeWithText("“hello there”", substring = true).assertExists()
        r.message()!!.state shouldBe TaskState.NEEDS_APPROVAL
        val mainCalls = r.main.calls
        rule.onNodeWithText("Send", substring = true).performClick()
        rule.waitUntil(15_000) { r.message()?.state == TaskState.DONE }
        // Nothing thought again: no main-model turn, no hand round. The prepared control was pressed, once.
        r.main.calls shouldBe mainCalls; hand.rounds shouldBe handRounds
        chatNow("hello there") shouldBe (1 to "")
    }

    /** Stands in for speech: whatever is held, [said] is heard on release. */
    private class SaysOnRelease(val said: String) : com.misura.phone.voice.Voice {
        private var done: ((String?) -> Unit)? = null
        override fun start(onPartial: (String) -> Unit, onFinal: (String?) -> Unit): Boolean { done = onFinal; return true }
        override fun stop() { done?.invoke(said); done = null }
        override val level = 0f
    }

    /** A spoken "go" on Home arms the prepared message like a tap: Undo for 3 s, then one message, still no model turn. */
    @Test fun aSpokenGoOnHomeSendsThePreparedMessageAfterTheUndoWindow() {
        val hand = Hand("on my way")
        val r = Rig(Script(useAppCall("send on my way to FriendB")), hand)
        r.home(SaysOnRelease("go"))
        ask("tell FriendB on my way"); rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }; waitText("Send")
        val mainCalls = r.main.calls; val handRounds = hand.rounds
        rule.onNodeWithContentDescription("Hold to talk").performTouchInput { down(center); advanceEventTime(300); up() }
        waitText("Undo"); r.message()!!.state shouldBe TaskState.NEEDS_APPROVAL // armed, nothing sent yet
        rule.waitUntil(15_000) { r.message()?.state == TaskState.DONE }
        r.main.calls shouldBe mainCalls; hand.rounds shouldBe handRounds
        chatNow("on my way") shouldBe (1 to "")
    }

    /** The phone, 4 Dec: over the voice the phone went dark while the message waited, and every yes failed "another app is on the screen".
     *  The yes goes the voice's way (ControllerVoiceSends) with the screen asleep: Send lights the parked screen again and posts once. */
    @Test fun aVoiceYesAfterTheScreenWentDarkSendsOnce() {
        val was = ScreenHold.wanted
        val ui = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(c: String) { ui.executeShellCommand(c).close() }
        try {
            val r = Rig(Script(useAppCall("send see you soon to FriendB")), Hand("see you soon"))
            runBlocking { r.agent.start("tell FriendB see you soon", TurnOrigin.OWNER, voice = true) } // as the voice hands it over
            rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }
            ScreenHold.wanted = { true } // a voice conversation is on
            shell("input keyevent KEYCODE_SLEEP"); Thread.sleep(3_000)
            val sends = com.misura.core.voice.ControllerVoiceSends(r.tasks, r.controller)
            runBlocking { val w = sends.waiting(listOf(r.message()!!.id)); w.size shouldBe 1; sends.send(w); sends.outcome(w) shouldBe "Sent." }
            r.message()!!.state shouldBe TaskState.DONE
        } finally {
            ScreenHold.wanted = was
            shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard"); Thread.sleep(1_000)
        }
        chatNow("see you soon") shouldBe (1 to "")
    }

    @Test fun aSendWhoseMessageIsNotSeenIsUnknownAndNeverTriedAgain() {
        var taps = 0
        val r = Rig(Script(useAppCall("send quiet words to FriendB")), Hand("quiet words"), tap = { _, _, _ -> taps++; true }) // "tapped", nothing posted
        r.home()
        ask("tell FriendB quiet words"); rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }; waitText("Send")
        rule.onNodeWithText("Send", substring = true).performClick()
        rule.waitUntil(15_000) { r.message()?.state == TaskState.OUTCOME_UNKNOWN }
        Thread.sleep(2_000) // the controller's bounded re-checks ran: they only look
        taps shouldBe 1
        r.message()!!.state shouldBe TaskState.OUTCOME_UNKNOWN
        chatNow("quiet words").first shouldBe 0
    }

    @Test fun overVoiceTheCardOutlivesASecondRequestAndHomeSendPostsOnce() {
        val hand = Hand("see you soon")
        val r = Rig(Script(useAppCall("send see you soon to FriendB"), says("It is noon.")), hand)
        val work = VoiceWork(scope, { r.agent }, r.store::load, r.store::turns)
        val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
        val link = VoiceLink(OpenAiVoice("k"), object : VoiceOut { override fun play(itemId: String, pcm: ByteArray) {}; override fun interrupt() = emptyMap<String, Long>() }, { reply -> work.open(reply) }, {})
            .also { it.opened(object : VoiceSocket { override fun send(text: String): Boolean { sent += text; return true }; override fun close() {} }) }
        fun say(item: String, words: String, call: String) {
            link.message("""{"type":"input_audio_buffer.committed","item_id":"$item"}""")
            link.message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"$item","transcript":"$words"}""")
            link.message("""{"type":"response.done","response":{"status":"completed","output":[{"type":"function_call","name":"do_work","call_id":"$call","arguments":"{\"request\":\"x\"}"}]}}""")
        }
        fun answered(call: String) = sent.any { "function_call_output" in it && "\"$call\"" in it }
        say("i1", "tell FriendB see you soon", "c1")
        runBlocking { repeat(300) { if (answered("c1")) return@repeat; delay(100) } }
        val id = r.store.let { s -> runBlocking { s.recent(5).first().id } }
        (runBlocking { r.store.load(id) }!!.say is Say.Approve) shouldBe true
        say("i2", "what time is it", "c2")
        runBlocking { repeat(300) { if (answered("c2")) return@repeat; delay(100) } }
        val s = runBlocking { r.store.load(id) }!!
        s.status shouldBe SessionStatus.IDLE
        (s.say is Say.Approve) shouldBe true // still the message's card
        r.message()!!.state shouldBe TaskState.NEEDS_APPROVAL
        val handRounds = hand.rounds; val mainCalls = r.main.calls
        // The go from Home: open the conversation's line, tap Send.
        r.home()
        waitText("Message to FriendB"); rule.onNodeWithText("Message to FriendB").performClick()
        waitText("Send"); rule.onNodeWithText("Send", substring = true).performClick()
        rule.waitUntil(15_000) { r.message()?.state == TaskState.DONE }
        r.main.calls shouldBe mainCalls; hand.rounds shouldBe handRounds
        chatNow("see you soon") shouldBe (1 to "")
        link.close()
    }

    /**
     * Walk 3 Dec (night): the status line under the chat's name went away after the message was prepared, the title re-centred in its
     * bar (moved down, same left and right), and Send refused with "the chat changed". Same chat, same name: the message goes, once.
     */
    @Test fun aChatTitleThatReCentresAfterPreparationStillSendsOnce() {
        val r = Rig(Script(useAppCall("send title moved to FriendB")), Hand("title moved"))
        prepareThenMoveTitle(r, "title moved")
        rule.onNodeWithText("Send", substring = true).performClick()
        rule.waitUntil(15_000) { r.message()?.state.let { it == TaskState.DONE || it == TaskState.FAILED } }
        r.message()!!.let { t -> io.kotest.assertions.withClue(t.history.joinToString()) { t.state shouldBe TaskState.DONE } }
        chatNow("title moved") shouldBe (1 to "")
    }

    /** The same moved title when the message runs out instead: the words Misura typed are still taken out of the field. */
    @Test fun aMessageWhoseChatTitleReCentredAndThatRunsOutLeavesNothingTyped() {
        val r = Rig(Script(useAppCall("send moved left to FriendB")), Hand("moved left"), parkMs = 6_000)
        prepareThenMoveTitle(r, "moved left")
        Thread.sleep(8_000) // the screen ran out and closed
        chatNow("moved left") shouldBe (0 to "")
    }

    /** A status line under FriendB's name, the message prepared, then the line goes: waits until the title really stood lower on the waiting screen. */
    private fun prepareThenMoveTitle(r: Rig, text: String) {
        shell("am broadcast --include-stopped-packages -a com.misura.testapp.POST -p $TEST_PKG --es conv FriendB --es sender FriendB --es text hi --es status online")
        r.home()
        ask("tell FriendB $text"); rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }; waitText("Send")
        val s = r.useApp.prepared.screenOf(r.message()!!.payload!!["park"]!!)!!
        fun title() = ScreenReader.read(s)?.let { com.misura.phone.hands.flatten(it, UseApp.W, UseApp.H, max = Int.MAX_VALUE) }
            ?.firstOrNull { !it.editable && it.words == "FriendB" }?.bounds?.toList()
        val before = title()!!
        before.joinToString(",") shouldBe r.message()!!.payload!!["whoAt"] // prepared where it stands now
        shell("am broadcast -a com.misura.testapp.FLIP -p $TEST_PKG --ez hush true")
        rule.waitUntil(5_000) { title()?.let { it[1] > before[1] } == true }
        val after = title()!!
        listOf(after[0], after[2], after[3] - after[1]) shouldBe listOf(before[0], before[2], before[3] - before[1]) // moved down only
    }

    /** Walk 3 Dec: a prepared message that ran out left its words typed in the app's field (the app keeps drafts), ready to go out by accident. */
    @Test fun aPreparedMessageThatRunsOutLeavesNothingTypedInTheApp() {
        val r = Rig(Script(useAppCall("send left words to FriendB")), Hand("left words"), parkMs = 4_000)
        r.home()
        ask("tell FriendB left words"); rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }; waitText("Send")
        Thread.sleep(7_000) // the screen ran out and closed
        chatNow("left words") shouldBe (0 to "")
    }

    /** The owner opens the app (production: ScreenReader.userOpened → appOpened): the waiting words are taken out, and the old card's Send sends nothing. */
    @Test fun aPreparedMessageVoidedByTheAppOpeningLeavesNothingTypedAndItsSendSendsNothing() {
        val r = Rig(Script(useAppCall("send voided words to FriendB")), Hand("voided words"))
        r.home()
        ask("tell FriendB voided words"); rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }; waitText("Send")
        r.useApp.appOpened(TEST_PKG)
        Thread.sleep(2_000)
        rule.onNodeWithText("Send", substring = true).performClick()
        rule.waitUntil(15_000) { r.message()?.state == TaskState.FAILED }
        chatNow("voided words") shouldBe (0 to "")
    }

    /** Words already in the app's field are the owner's: a message prepared from them runs out and leaves them there. */
    @Test fun aDraftTheOwnerLeftInTheAppIsNeverTakenOut() {
        runBlocking { val s = screen.open(720, 1600, 320)
            try { check(TestChatScript(screen, ScreenReader).openChat(s, "FriendB")); check(com.misura.phone.hidden.HiddenInput.setText(s, ENTRY, "my own words")) } finally { screen.close(s) } }
        val r = Rig(Script(useAppCall("send what is typed to FriendB")), Hand("unused", types = false), parkMs = 4_000)
        r.home()
        ask("send FriendB what is typed"); rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }; waitText("Send")
        Thread.sleep(7_000)
        chatNow("my own words") shouldBe (0 to "my own words")
    }

    /**
     * First contact (TRIAGE 3 Dec): nobody of that name is reachable by quick reply, no hint, no notification chat; the chat's title
     * carries an emoji after the name. The miss reply must send the model straight to one use_app run that finds, opens, types and stops
     * before Send (main sent it to a read-only "find the chat" run first, then a second run to type). One run, the card shows the title
     * as the app shows it, nothing goes out before the go, one message after it, no model call after it.
     */
    @Test fun aFirstMessageToAChatWithADecoratedTitleIsPreparedInOneRun() {
        ctx.sendBroadcast(android.content.Intent("com.misura.testapp.POST").setPackage(TEST_PKG).addFlags(android.content.Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            .putExtra("conv", "FriendB").putExtra("sender", TITLE).putExtra("text", "hi"))
        Thread.sleep(1_500)
        val draft: () -> BrainReply = { val a = buildJsonObject { put("to", "FriendB"); put("text", "first words") }
            BrainReply.Calls(model { put("functionCall", buildJsonObject { put("name", "draft_message"); put("args", a) }) }, listOf(ToolCall(null, "draft_message", a))) }
        val hand = Hand("first words", title = TITLE)
        val r = Rig(Script(draft, useAppCall("send exactly \"first words\" to FriendB")), hand) // no notification chats, no hints
        r.home()
        ask("tell FriendB first words"); rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }; waitText("Send")
        // What the model was told before it called use_app: one combined run, no read-only discovery first.
        val (system, miss) = r.main.saw[1]
        miss shouldContain "can't be reached by a quick reply"
        miss shouldContain "send exactly \\\"first words\\\" to FriendB"
        miss shouldContain "finds the chat, opens it, types the words"
        miss shouldContain "exactly one candidate that is a person's chat" // a decorated title is a candidate, never identity
        miss shouldNotContain "read-only"; system shouldNotContain "read-only"
        r.main.calls shouldBe 2 // draft_message, then one use_app
        val m = r.message()!!
        m.payload!!["name"] shouldBe TITLE; m.payload!!["pkg"] shouldBe TEST_PKG; m.payload!!["content"] shouldBe "first words"
        val handRounds = hand.rounds
        rule.onNodeWithText("Send", substring = true).performClick()
        rule.waitUntil(15_000) { r.message()?.state == TaskState.DONE }
        r.main.calls shouldBe 2; hand.rounds shouldBe handRounds
        chatNow("first words", TITLE) shouldBe (1 to "")
    }

    /** Step 4 on the real route: a quick-reply miss, the message prepared in the app, a confirmed Send: the app is learned for that name. */
    @Test fun aConfirmedInAppSendTeachesTheAppForTheNameTheOwnerSaid() {
        val prefs = ctx.getSharedPreferences("route-hints-test", android.content.Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        fun hints() = com.misura.phone.hands.RouteHints(prefs, com.misura.phone.store.StorageCipher({ key }, { }))
        val missFirst: () -> BrainReply = { val a = buildJsonObject { put("to", "FriendB"); put("text", "learned route") }
            BrainReply.Calls(model { put("functionCall", buildJsonObject { put("name", "draft_message"); put("args", a) }) }, listOf(ToolCall(null, "draft_message", a))) }
        val hand = Hand("learned route")
        val r = Rig(Script(missFirst, useAppCall("send learned route to FriendB")), hand, hints = hints())
        r.home()
        ask("tell FriendB learned route"); rule.waitUntil(30_000) { r.message()?.state == TaskState.NEEDS_APPROVAL }; waitText("Send")
        rule.onNodeWithText("Send", substring = true).performClick()
        rule.waitUntil(15_000) { r.message()?.state == TaskState.DONE }
        rule.waitUntil(5_000) { hints().of("FriendB").isNotEmpty() } // read back through a new store: what a restart sees
        hints().of("friendb").map { it.pkg to it.count } shouldBe listOf(TEST_PKG to 1)
        chatNow("learned route") shouldBe (1 to "")
        prefs.edit().clear().commit()
    }

    companion object {
        const val TEST_PKG = "com.misura.testapp"
        const val A11Y = "com.misura.phone/com.misura.phone.hidden.MisuraAccessibility"
        const val ENTRY = "$TEST_PKG:id/entry"
        /** A chat title with decoration after the name, as people name chats. */
        const val TITLE = "FriendB \uD83D\uDC31"
    }
}
