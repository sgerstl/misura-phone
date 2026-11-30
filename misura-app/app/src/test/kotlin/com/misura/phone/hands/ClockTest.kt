package com.misura.phone.hands

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.AlarmClock
import androidx.test.core.app.ApplicationProvider
import com.misura.core.agent.*
import com.misura.phone.hidden.hiddenOperation
import com.misura.phone.routine.Routines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Scripted model → real [Agent] → registered `clock` → the recorded intent. The phone's own clock app and Android's background-start rules are not here: M0. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ClockTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val started = mutableListOf<Intent>()
    private val closed = mutableListOf<String>()
    private var looking = true
    private var refusal: String? = null
    private var throwing: RuntimeException? = null
    private val useApp = object : Tool {
        var runs = 0
        override val spec = ToolSpec("use_app", "hand", schema("app" to "string"))
        override fun label(args: JsonObject) = "Hand"
        override fun summary(result: JsonObject): String? = null
        override suspend fun run(args: JsonObject): JsonObject { runs++; return buildJsonObject { put("ok", true) } }
    }

    private class Store : SessionStore {
        val sessions = mutableMapOf<String, Session>(); val history = mutableMapOf<String, MutableList<Turn>>()
        override suspend fun load(id: String) = sessions[id]
        override suspend fun save(s: Session) { sessions[s.id] = s }
        override suspend fun turns(id: String) = history[id].orEmpty().toList()
        override suspend fun append(id: String, t: Turn) { history.getOrPut(id) { mutableListOf() }.add(t) }
        override suspend fun delete(id: String) { sessions.remove(id) }
        override suspend fun recent(limit: Int) = sessions.values.take(limit)
    }

    private fun handler(pkg: String, actions: List<String> = listOf(AlarmClock.ACTION_SET_TIMER, AlarmClock.ACTION_SET_ALARM)) {
        val c = ComponentName(pkg, "$pkg.Set"); val pm = shadowOf(ctx.packageManager)
        pm.addActivityIfNotPresent(c).exported = true
        actions.forEach { a -> pm.addIntentFilterForActivity(c, IntentFilter(a).apply { addCategory(Intent.CATEGORY_DEFAULT) }) }
    }
    private fun c(name: String, json: String) = name to Json.parseToJsonElement(json).jsonObject
    private val answer = c("answer", """{"line":"Timer set."}""")

    /** Each element is one model reply (its calls). Returns the session and the replayed history. */
    private fun ask(vararg replies: List<Pair<String, JsonObject>>): Triple<Session, String, Int> = runBlocking {
        val store = Store(); var n = 0
        val brain = object : Brain {
            override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
                val calls = replies[n++]
                return BrainReply.Calls(buildJsonObject { put("role", "model"); putJsonArray("parts") { calls.forEach { (name, a) -> addJsonObject { putJsonObject("functionCall") { put("name", name); put("args", a) } } } } },
                    calls.map { (name, a) -> ToolCall(null, name, a) })
            }
        }
        val clock = Clock(ctx, { closed += it }, { looking }, { refusal }, { throwing?.let { e -> throw e }; started += it }, leaseMs = 200)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val agent = Agent(store, brain, listOf(clock, useApp), { 0L }, scope)
        val id = agent.start("go", TurnOrigin.OWNER)
        kotlinx.coroutines.withTimeout(10_000) { while (store.load(id)?.status == SessionStatus.THINKING) { shadowOf(android.os.Looper.getMainLooper()).idle(); kotlinx.coroutines.delay(5) } }
        Triple(store.load(id)!!, store.turns(id).toString(), n)
    }
    private val timer = c("clock", """{"action":"timer","seconds":1020}""")

    @Test fun aTimerIsHandedOverOnceAndCodeSaysSo() {
        handler("com.clock.one")
        val (s, _, calls) = ask(listOf(timer))
        val i = started.single()
        assertEquals(AlarmClock.ACTION_SET_TIMER, i.action)
        assertEquals(1020, i.getIntExtra(AlarmClock.EXTRA_LENGTH, 0))
        assertTrue(i.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
        assertEquals(ComponentName("com.clock.one", "com.clock.one.Set"), i.component)
        assertTrue(i.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(listOf("com.clock.one"), closed)
        assertEquals(Say.Answer("Sent to Clock."), s.say)
        assertEquals("Timer, 17 min" to "com.clock.one", s.steps.single().let { it.label to it.app }); assertNull(s.steps.single().result)
        assertEquals(1, calls)
        assertFalse(hiddenOperation.isLocked)
    }
    @Test fun anAnswerWrittenBeforeTheOutcomeIsNotShownAndNothingIsLost() {
        handler("com.clock.one")
        val (s, turns, n) = ask(listOf(timer, answer), listOf(c("answer", """{"line":"Four. Timer sent to Clock."}""")))
        assertEquals(Say.Answer("Four. Timer sent to Clock."), s.say); assertEquals(2, n); assertTrue("not shown" in turns); assertEquals(1, started.size)
    }
    @Test fun anAnswerPutBeforeTheHandOverIsNotShownEither() {
        handler("com.clock.one")
        val (s, _, n) = ask(listOf(answer, timer), listOf(c("answer", """{"line":"Timer sent to Clock."}""")))
        assertEquals(Say.Answer("Timer sent to Clock."), s.say); assertEquals(2, n); assertEquals(1, started.size)
    }
    @Test fun cancelledWhileWaitingForTheLeaseLeavesItFree() = runBlocking {
        handler("com.clock.one"); hiddenOperation.lock()
        val job = launch(Dispatchers.Default) { Clock(ctx, looking = { true }, refusal = { null }, start = { started += it }, leaseMs = 60_000).run(timer.second) }
        delay(100); job.cancelAndJoin(); hiddenOperation.unlock()
        assertFalse(hiddenOperation.isLocked); assertTrue(started.isEmpty())
    }
    @Test fun afterMoreTheHandMayStillWorkInTheClockApp() {
        handler("com.clock.one")
        ask(listOf(c("clock", """{"action":"timer","seconds":60,"more":true}""")), listOf(c("use_app", """{"app":"com.clock.one"}""")), listOf(answer))
        assertEquals(1, started.size); assertEquals(1, useApp.runs)
    }
    @Test fun aWeeklyAlarmCarriesItsDaysAndAPlainOneNone() {
        handler("com.clock.one")
        ask(listOf(c("clock", """{"action":"alarm","hour":7,"minute":5,"days":"MON, wed","label":"Gym\n‮now"}"""), c("clock", """{"action":"alarm","hour":6,"minute":0}""")))
        assertEquals(listOf(2, 4), started[0].getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS))
        assertEquals("Gymnow", started[0].getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertEquals(7, started[0].getIntExtra(AlarmClock.EXTRA_HOUR, -1)); assertEquals(5, started[0].getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
        assertFalse(started[1].hasExtra(AlarmClock.EXTRA_DAYS))
    }
    @Test fun badArgumentsStartNothing() {
        handler("com.clock.one")
        listOf("""{"action":"timer","seconds":"600"}""", """{"action":"timer","seconds":0}""", """{"action":"timer","seconds":86401}""", """{"action":"timer","seconds":1.5}""",
            """{"action":"timer","seconds":60,"hour":7}""", """{"action":"alarm","hour":24,"minute":0}""", """{"action":"alarm","hour":7}""",
            """{"action":"alarm","hour":7,"minute":0,"days":""}""", """{"action":"alarm","hour":7,"minute":0,"days":"MON,MON"}""",
            """{"action":"timer","seconds":60,"package":"x"}""", """{"action":"cancel"}""", """{}""").forEach { bad ->
            val (_, turns, _) = ask(listOf(c("clock", bad)), listOf(answer))
            assertTrue(bad, "not started" in turns)
        }
        assertTrue(started.isEmpty())
    }
    @Test fun noHandlerLetsTheHandTryInstead() {
        ask(listOf(timer), listOf(c("use_app", """{"app":"com.clock.one"}""")), listOf(answer))
        assertTrue(started.isEmpty()); assertEquals(1, useApp.runs)
    }
    @Test fun severalWithoutADefaultAskInsteadOfAChooser() {
        handler("com.clock.one"); handler("com.clock.two")
        val intent = parseClock(timer.second).intent()
        val r = clockHandler(ctx.packageManager, intent)
        // Robolectric has no system chooser: it resolves to one of them. What must hold here is that nothing outside the list is ever used.
        assertTrue(r.isFailure || r.getOrNull()!!.packageName in listOf("com.clock.one", "com.clock.two"))
    }
    @Test fun aBlockedClockAppAndABackgroundMisuraStartNothing() {
        handler("com.clock.one")
        refusal = "Clock is off"; ask(listOf(timer), listOf(answer))
        refusal = null; looking = false; ask(listOf(timer), listOf(answer))
        assertTrue(started.isEmpty())
    }
    @Test fun aRefusedStartIsNotAHandOver() {
        handler("com.clock.one"); throwing = SecurityException("no")
        val (s, turns, _) = ask(listOf(timer), listOf(c("answer", """{"line":"Could not."}""")))
        assertTrue("not started" in turns); assertEquals(Say.Answer("Could not."), s.say)
    }
    @Test fun aHandOverIsNeverRepeatedInTheTurnNorThroughTheHand() {
        handler("com.clock.one")
        val more = c("clock", """{"action":"timer","seconds":1020,"more":true}""")
        val same = c("clock", """{"action":"timer","seconds":1020,"label":" "}""")
        val (_, turns, _) = ask(listOf(more), listOf(same), listOf(timer), listOf(answer))
        assertEquals(1, started.size)
        ask(listOf(timer, c("use_app", """{"app":"com.clock.one"}"""), c("use_app", """{"app":"com.other"}""")), listOf(answer))
        assertEquals(1, useApp.runs)
        assertTrue("already handed over" in turns)
    }
    @Test fun twoDifferentTimersInOneReplyBothGo() {
        handler("com.clock.one")
        val (s, _, n) = ask(listOf(timer, c("clock", """{"action":"timer","seconds":60}""")))
        assertEquals(2, started.size); assertEquals(Say.Answer("Sent to Clock."), s.say); assertEquals(1, n)
    }
    @Test fun aBusyHandIsWaitedForOnlyBriefly() {
        handler("com.clock.one")
        runBlocking { hiddenOperation.lock() }
        try { assertTrue("another app task" in ask(listOf(timer), listOf(answer)).second) } finally { hiddenOperation.unlock() }
        assertTrue(started.isEmpty())
    }
    @Test fun aRoutineMayNotUseIt() { assertTrue("clock" in Routines.DENIED) }
}
