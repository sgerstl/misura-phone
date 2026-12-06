package com.misura.phone

import android.app.Application
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assert
import androidx.compose.ui.geometry.Offset
import com.misura.core.agent.PlaceFact
import com.misura.core.agent.Step
import com.misura.core.agent.StepState
import com.misura.core.exec.Hand
import com.misura.core.exec.HandResult
import com.misura.phone.screen.PlaceDetail
import java.time.LocalDate
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.misura.core.agent.Agent
import com.misura.core.agent.Brain
import com.misura.core.agent.BrainReply
import com.misura.core.agent.Say
import com.misura.core.agent.Session
import com.misura.core.agent.SessionStatus
import com.misura.core.agent.SessionStore
import com.misura.core.agent.ToolSpec
import com.misura.core.agent.Turn
import com.misura.core.agent.TurnOrigin
import com.misura.core.exec.Controller
import com.misura.core.task.Payload
import com.misura.core.task.Task
import com.misura.core.task.TaskState
import com.misura.phone.screen.Atmosphere
import com.misura.phone.store.MisuraDb
import com.misura.phone.store.RoomSessionStore
import com.misura.phone.store.RoomTaskStore
import com.misura.phone.store.StorageCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

/**
 * Home reads the store when it changes, not on a timer (2 Dec). Real Room store, real Home composable; reads are counted at
 * the store Home is given (recent() = one Home read, load() = one open-task read), never by decrypts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HomeRefreshTest {
    // Outer rule: the store closes only after Home's composition is gone, so no read of Home's lands on a closed database.
    @get:Rule(order = 0) val closeLast = object : org.junit.rules.ExternalResource() { override fun after() { scope.cancel(); db.close() } }
    @get:Rule(order = 1) val rule = createComposeRule()

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = StorageCipher({ key }, { })
    private val db = Room.inMemoryDatabaseBuilder(ctx, MisuraDb::class.java).build()
    private val room = RoomSessionStore(db, cipher = cipher)
    private val tasks = RoomTaskStore(db, cipher)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val changes = db.invalidationTracker.createFlow("sessions", "turns", "tasks")

    /** The store Home sees: the real Room store, counted. The agent writes through [room] directly, so its own reads don't count. */
    private class Counting(val inner: SessionStore) : SessionStore by inner {
        val homeReads = AtomicInteger(); val openReads = AtomicInteger()
        val inFlight = AtomicInteger(); val maxInFlight = AtomicInteger()
        @Volatile var holdNextRecent: CompletableDeferred<Unit>? = null
        val heldRecent = CompletableDeferred<Unit>()
        val holdLoad = mutableMapOf<String, CompletableDeferred<Unit>>()
        private suspend fun <T> read(counter: AtomicInteger, f: suspend () -> T): T {
            counter.incrementAndGet()
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            try { return f() } finally { inFlight.decrementAndGet() }
        }
        // A held read takes its snapshot first, then waits: a write made while it waits is NOT in it (Codex P3), so only a later read shows it.
        override suspend fun recent(limit: Int) = read(homeReads) {
            val gate = holdNextRecent
            if (gate == null) inner.recent(limit) else { holdNextRecent = null; inner.recent(limit).also { heldRecent.complete(Unit); gate.await() } }
        }
        override suspend fun load(id: String) = read(openReads) { synchronized(holdLoad) { holdLoad[id] }?.await(); inner.load(id) }
    }
    private val store = Counting(room)

    /** Replies only when [release] is completed; counts the model calls. */
    private class Brainy : Brain {
        val calls = AtomicInteger()
        @Volatile var release: CompletableDeferred<Unit>? = null
        override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
            calls.incrementAndGet()
            release?.await()
            return BrainReply.Text(buildJsonObject { put("role", "model"); put("parts", JsonArray(listOf(buildJsonObject { put("text", "Done.") }))) }, "Done.")
        }
    }
    private val brain = Brainy()
    private val agent = Agent(room, brain, emptyList(), System::currentTimeMillis, scope)
    private val controller = Controller(tasks, emptyList(), System::currentTimeMillis, scope)

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }
    private val owner = Owner()
    private val openRequest = mutableStateOf<OpenRequest?>(null)

    private fun show(open: String? = null, ctl: Controller = controller) {
        openRequest.value = open?.let { OpenRequest(it, 1) }
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                HomeScreen(agent, store, null, openRequest.value, Sends(tasks, ctl, scope), changes = changes)
            }
        }
    }

    private fun now() = System.currentTimeMillis()
    private fun userTurn(text: String) = Turn("user", buildJsonObject { put("role", "user"); put("parts", JsonArray(listOf(buildJsonObject { put("text", text) }))) }, TurnOrigin.OWNER)
    private fun question(id: String, asked: String?, createdAt: Long = now()) = runBlocking {
        if (asked != null) room.append(id, userTurn(asked))
        room.save(Session(id, SessionStatus.IDLE, 1, createdAt, say = Say.Question("Which one?")))
    }
    private fun task(id: String, state: TaskState) = runBlocking {
        tasks.save(Task(id, "message", state, Payload(mapOf("content" to "See you there", "name" to "FriendC")), emptyList(), now(), null))
    }
    private fun shown(text: String) = runCatching { rule.onNodeWithText(text).assertExists() }.isSuccess
    private fun waitShown(text: String, ms: Long = 5_000) = rule.waitUntil(ms) { shown(text) }
    private fun waitGone(text: String, ms: Long = 5_000) = rule.waitUntil(ms) { !shown(text) }
    /** Lets [ms] of virtual time pass in small steps, giving real store threads a chance between steps (a timer would read here). */
    private fun idle(ms: Long) {
        repeat((ms / 250).toInt()) { rule.mainClock.advanceTimeBy(250); Thread.sleep(5); rule.waitForIdle() }
    }
    private fun atmosphere(): Atmosphere = rule.onNode(SemanticsMatcher.keyIsDefined(HomeAtmosphereKind)).fetchSemanticsNode().config[HomeAtmosphereKind]

    @Test fun initialLoadIsOneReadAndIdleHomeReadsNothing() {
        question("s1", "Plan the picnic")
        show()
        waitShown("Plan the picnic")
        idle(500)
        assertEquals("initial load", 1, store.homeReads.get())
        idle(20_000)
        assertEquals("an idle Home reads nothing", 1, store.homeReads.get())
    }

    @Test fun sessionTurnAndTaskWritesAfterTheInitialLoadEachRefreshHome() {
        question("q", null)
        runBlocking { room.save(Session("m", SessionStatus.IDLE, 1, now(), say = Say.Approve("t-m", "FriendC", "Testchat"))) }
        task("t-m", TaskState.NEEDS_APPROVAL)
        show()
        waitShown("Earlier task"); waitShown("Message to FriendC")
        idle(500)
        val base = store.homeReads.get()
        question("new", "Book the court")                      // session write
        waitShown("Book the court")
        runBlocking { room.append("q", userTurn("Pack the tent")) } // turn-only write
        waitShown("Pack the tent")
        task("t-m", TaskState.DONE)                             // task-only write: the sent message leaves Home
        waitGone("Message to FriendC")
        idle(500)
        assertTrue("one read per change, give or take a coalesced one: ${store.homeReads.get() - base}", store.homeReads.get() - base in 3..6)
    }

    @Test fun continuousWritesKeepOneSerialBoundedReaderAndDeliverTheLastState() {
        show()
        rule.waitUntil(5_000) { store.homeReads.get() >= 1 }
        idle(500)
        val base = store.homeReads.get()
        val writer = Thread { repeat(30) { i -> question("burst-$i", "Burst $i"); Thread.sleep(20) } }.apply { start() }
        while (writer.isAlive) { rule.mainClock.advanceTimeBy(50); Thread.sleep(10) }
        waitShown("Burst 29", 10_000)
        idle(1_000)
        val reads = store.homeReads.get() - base
        assertEquals("never two reads at once", 1, store.maxInFlight.get())
        assertTrue("30 writes coalesce into far fewer reads: $reads", reads in 1..15)
    }

    @Test fun aWriteDuringASuspendedReadIsStillDelivered() {
        show()
        rule.waitUntil(5_000) { store.homeReads.get() >= 1 }
        idle(500)
        val gate = CompletableDeferred<Unit>()
        store.holdNextRecent = gate
        question("first", "First errand")
        rule.waitUntil(5_000) { store.heldRecent.isCompleted }   // that write's read is in flight and suspended
        question("second", "Second errand")                      // written while it waits, after its snapshot
        val held = store.homeReads.get()
        gate.complete(Unit)
        waitShown("Second errand")
        assertTrue("the second write came from a read after the held one", store.homeReads.get() > held)
        waitShown("First errand")
    }

    @Test fun stoppedHomeReadsNothingAndAResumeReadsOnce() {
        show()
        rule.waitUntil(5_000) { store.homeReads.get() >= 1 }
        idle(500)
        rule.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        val stopped = store.homeReads.get()
        question("bg", "Written while away")
        idle(20_000)
        assertEquals("no reads while stopped", stopped, store.homeReads.get())
        rule.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        waitShown("Written while away")
        idle(500)
        assertEquals("one read on resume", stopped + 1, store.homeReads.get())
    }

    @Test fun pauseThenResumeReadsOnceAndNothingWhilePaused() {
        show()
        rule.waitUntil(5_000) { store.homeReads.get() >= 1 }
        idle(500)
        rule.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        val paused = store.homeReads.get()
        question("p", "Written while paused")
        idle(5_000)
        assertEquals("no reads while paused", paused, store.homeReads.get())
        rule.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        waitShown("Written while paused")
        idle(500)
        assertEquals(paused + 1, store.homeReads.get())
    }

    @Test fun navigationDuringASlowLoadNeverShowsTheTaskLeftBehind() {
        runBlocking {
            room.save(Session("a", SessionStatus.IDLE, 1, now(), say = Say.Answer("Answer from A")))
            room.save(Session("b", SessionStatus.IDLE, 1, now(), say = Say.Answer("Answer from B")))
        }
        val slow = CompletableDeferred<Unit>()
        synchronized(store.holdLoad) { store.holdLoad["a"] = slow }
        show(open = "a")
        rule.waitUntil(5_000) { store.openReads.get() >= 1 }
        rule.runOnIdle { openRequest.value = OpenRequest("b", 2) }
        waitShown("Answer from B")
        slow.complete(Unit)
        idle(2_000)
        assertTrue(shown("Answer from B"))
        assertTrue("the old task's late result is never shown", !shown("Answer from A"))
    }

    @Test fun aRowExpiresOnTheClockWithoutAWriteOrARead() {
        // A failed lookup stays on Home for an hour after it last moved; this one turns an hour old two seconds from now. Plain Home's
        // clock changes on the minute (3 Dec), so it goes at the next minute at the latest.
        runBlocking {
            room.append("f", userTurn("Find the receipt"))
            room.save(Session("f", SessionStatus.FAILED, 1, now() - 3_600_000L + 2_000, say = Say.Problem("Could not find it.")))
        }
        show()
        waitShown("Find the receipt")
        idle(500)
        val reads = store.homeReads.get()
        rule.waitUntil(75_000) { idle(250); !shown("Find the receipt") }
        assertEquals("expiry comes from the clock, not from reading again", reads, store.homeReads.get())
    }

    @Test fun anAnswerTurnsOldAfter30DaysWithoutAWriteOrARead() {
        runBlocking { room.save(Session("old", SessionStatus.IDLE, 1, now() - PLACES_MAX_AGE_MS + 2_000, say = Say.Answer("Open until eight."))) }
        show(open = "old")
        waitShown("Open until eight.")
        idle(500)
        val reads = store.openReads.get()
        rule.waitUntil(10_000) { idle(250); shown("Older answer. Ask again for current details.") }
        assertEquals("the 30-day limit comes from the clock, not from reading again", reads, store.openReads.get())
    }

    @Test fun atmosphereFollowsATaskStartingAndFinishingThroughTheStore() {
        runBlocking { room.save(Session("w", SessionStatus.IDLE, 1, now(), say = Say.Answer("First answer."))) }
        show(open = "w")
        waitShown("First answer.")
        assertEquals(Atmosphere.READING, atmosphere())
        val release = CompletableDeferred<Unit>()
        brain.release = release
        agent.followUp("w", "And the second?")                     // the agent writes THINKING through the real store
        rule.waitUntil(5_000) { atmosphere() == Atmosphere.WORKING }
        release.complete(Unit)                                       // its answer lands: done, back to reading
        rule.waitUntil(5_000) { atmosphere() == Atmosphere.READING && shown("Done.") }
    }

    @Test fun aRoutineStartedWhileHomeIsInFrontAppearsAndSettlesByItself() {
        show()
        rule.waitUntil(5_000) { store.homeReads.get() >= 1 }
        idle(500)
        val release = CompletableDeferred<Unit>()
        brain.release = release
        // What Routines.run does: start a task with the routine's saved words (TurnOrigin.ROUTINE). Nothing touches Home.
        scope.launch { agent.start("Morning summary", TurnOrigin.ROUTINE) }
        waitShown("Morning summary")                                 // running: on Home with the working dot
        release.complete(Unit)
        waitGone("Morning summary")                                   // answered: done, off Home (it stays in Earlier)
    }

    @Test fun aSentListContinuesFromHomeOnceEvenBehind50NewerTasksAndUnsentCardsNever() {
        fun card(id: String, taskId: String, state: TaskState, dismissed: Boolean = false, createdAt: Long) = runBlocking {
            task(taskId, state)
            room.save(Session(id, SessionStatus.IDLE, 1, createdAt, say = Say.Approve(taskId, "FriendC", "Testchat", more = true),
                dismissedAt = if (dismissed) createdAt else null))
        }
        val old = now() - 10 * 60_000L
        card("sent", "t-sent", TaskState.DONE, createdAt = old)
        card("partial", "t-partial", TaskState.PARTIAL, createdAt = old + 1)
        card("unknown", "t-unknown", TaskState.OUTCOME_UNKNOWN, createdAt = old + 2)
        card("dismissed", "t-dismissed", TaskState.DONE, dismissed = true, createdAt = old + 3)
        repeat(60) { i -> runBlocking { room.save(Session("newer-$i", SessionStatus.IDLE, 1, old + 100 + i, say = Say.Answer("ok"))) } }
        show()
        rule.waitUntil(5_000) { brain.calls.get() >= 1 }
        idle(2_000)
        question("later", "A later change")                           // another read: the list must not carry on twice
        waitShown("A later change")
        idle(1_000)
        assertEquals("only the sent list carries on, once", 1, brain.calls.get())
        assertTrue(runBlocking { room.turns("sent") }.any { t -> t.role == "user" && t.content.toString().contains("Sent.") })
    }

    /** Owner, 6 Dec: after unlocking, Home showed "What should we do?" and then jumped to the shortcuts. A rebuilt Home (Android
     *  relaunched it) shows its kept shortcuts on the first frame, not after the slow read of tasks. */
    @Test fun aRebuiltHomeShowsKeptShortcutsBeforeItsFirstTaskRead() {
        val shortcuts = com.misura.phone.shortcut.ShortcutStore(ctx)
        shortcuts.all().forEach { shortcuts.remove(it.id) }
        shortcuts.keep(com.misura.core.shortcut.Shortcut("sc-1", "Coffee run", "find a coffee nearby", null, createdAt = now()), null)
        try {
            val held = CompletableDeferred<Unit>(); store.holdNextRecent = held
            rule.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                HomeScreen(agent, store, null, null, Sends(tasks, controller, scope), changes = changes, shortcutStore = shortcuts) } }
            runBlocking { kotlinx.coroutines.withTimeout(5_000) { store.heldRecent.await() } }
            idle(500)
            assertTrue("the kept shortcut shows while the first read is still running", shown("Coffee run"))
            held.complete(Unit)
        } finally { shortcuts.all().forEach { shortcuts.remove(it.id) } }
    }

    @Test fun aChangeReadDuringASheetDragShowsWhenTheSheetRestsWithoutAnotherWrite() {
        show()
        rule.waitUntil(5_000) { store.homeReads.get() >= 1 }
        idle(500)
        // The field's prompt says whether Home has lines: "Type a request…" on an empty Home, "What should we do?" once a line shows.
        fun fieldSays(text: String) = runCatching { rule.onNode(hasSetTextAction()).assert(hasText(text)) }.isSuccess
        assertTrue(fieldSays("Type a request…"))
        // A finger pulls the app sheet down and holds it there.
        rule.onRoot().performTouchInput { down(center); moveBy(Offset(0f, 40f)); moveBy(Offset(0f, 120f)) }
        question("drag", null)                                   // one write, one invalidation
        idle(2_000)
        assertTrue("nothing reflows under a moving sheet", fieldSays("Type a request…") && !shown("Earlier task"))
        val reads = store.homeReads.get()
        assertTrue("the change was read during the drag", reads >= 2)
        // Back up, rest, let go: the sheet settles shut. (Here the pull leaves the field focused with no keyboard to show, so
        // Home's lines stay folded behind the field; its prompt still tells whether Home now has a line.)
        rule.onRoot().performTouchInput { moveBy(Offset(0f, -80f)); moveBy(Offset(0f, -80f)); advanceEventTime(300); up() }
        rule.waitUntil(10_000) { idle(250); fieldSays(ASK_FIELD) }
        assertEquals("what was read during the drag shows once the sheet rests; no further write or read needed", reads, store.homeReads.get())
    }

    @Test fun aChangeReadWhileAFingerHoldsTheTaskShowsOnReleaseWithoutAnotherWrite() {
        runBlocking { room.save(Session("h", SessionStatus.IDLE, 1, now(), say = Say.Answer("Before the hold."))) }
        show(open = "h")
        waitShown("Before the hold.")
        idle(500)
        rule.onNodeWithText("Before the hold.").performTouchInput { down(center) }
        runBlocking { room.save(Session("h", SessionStatus.IDLE, 2, now(), say = Say.Answer("Changed under the finger."))) }
        idle(2_000)
        assertTrue("frozen while a finger is on it", shown("Before the hold.") && !shown("Changed under the finger."))
        val reads = store.openReads.get()
        assertTrue("the change was read while held", reads >= 2)
        rule.onNodeWithText("Before the hold.").performTouchInput { up() }
        rule.waitUntil(5_000) { idle(250); shown("Changed under the finger.") }
        assertEquals("shown on release from what was already read", reads, store.openReads.get())
    }

    @Test fun aSendsCheckEndingWithoutAWriteStillShowsOnTheOpenTask() {
        val gate = CompletableDeferred<Unit>()
        val payload = Payload(mapOf("content" to "See you there", "name" to "FriendC", "channel" to "test"))
        val hand = object : Hand {
            override val id = "test-hand"; override val channel = "test"; override val lock: String? = null
            override suspend fun prepare(p: Payload) = HandResult.Prepared(p)
            override suspend fun commit(attemptId: String, p: Payload) = HandResult.Uncertain("not yet")
            override suspend fun check(attemptId: String, p: Payload, dispatchedAt: Long): HandResult { gate.await(); return HandResult.Uncertain("still not") }
            override suspend fun cancel(attemptId: String) = HandResult.Ok("cancelled")
        }
        val ctl = Controller(tasks, listOf(hand), System::currentTimeMillis, scope, reconcileDelays = listOf(0L))
        // Already reported as unknown once: when the check gives up, the controller has nothing new to write.
        runBlocking {
            tasks.save(Task("t-c", "message", TaskState.NEEDS_APPROVAL, payload, emptyList(), now(), null, reportedAs = TaskState.OUTCOME_UNKNOWN))
            room.save(Session("c", SessionStatus.IDLE, 1, now(), say = Say.Approve("t-c", "FriendC", "Testchat"),
                steps = listOf(Step("st", 0, "Send to FriendC", StepState.WILL, startedAt = now(), taskId = "t-c"))))
        }
        show(open = "c", ctl = ctl)
        rule.waitUntil(5_000) { store.openReads.get() >= 1 }
        runBlocking { ctl.approve("t-c", payload.digest()); ctl.execute("t-c") }
        assertEquals(TaskState.OUTCOME_UNKNOWN, runBlocking { tasks.load("t-c") }!!.state)
        rule.waitUntil(5_000) { idle(250); shown("Sending to FriendC") }   // the controller is checking it
        idle(500)
        val reads = store.openReads.get()
        gate.complete(Unit)                                                 // the check gives up: no store write
        rule.waitUntil(5_000) { idle(250); runCatching { rule.onNodeWithText("not confirmed", substring = true).assertExists() }.isSuccess }
        assertEquals("the controller's checking state is looked at, not read from the store", reads, store.openReads.get())
    }

    @Test fun aPlaceDetailShowsTheHoursOfTheDayItIsGiven() {
        val fact = PlaceFact("p", "Test Café", week = listOf("Monday: 9:00 – 17:00", "Tuesday: 10:00 – 14:00"))
        val day = mutableStateOf(LocalDate.of(2026, 12, 7)) // a Monday
        rule.setContent { PlaceDetail(fact, null, today = day.value) }
        rule.onNodeWithText("open today 9:00 – 17:00", substring = true).assertExists()
        rule.runOnIdle { day.value = day.value.plusDays(1) }              // midnight, nothing else changed
        rule.onNodeWithText("open today 10:00 – 14:00", substring = true).assertExists()
    }
}
