package com.misura.phone.glyph

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.misura.core.agent.Agent
import com.misura.core.agent.Brain
import com.misura.core.agent.BrainReply
import com.misura.core.agent.Session
import com.misura.core.agent.SessionStore
import com.misura.core.agent.ToolSpec
import com.misura.core.agent.Turn
import com.misura.phone.notify.Alert
import com.misura.phone.notify.SessionAlerts
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LightsTest {
    private val B = 31..35; private val A = 20..30; private val C = 0..19

    /** What the lights showed last, by strip: "B" = only the short strip lit, "" = all off. */
    private class Seen { var last: IntArray? = IntArray(36); val frames = mutableListOf<IntArray?>()
        val out = GlyphOut { last = it; frames += it }
        fun lit(r: IntRange) = last?.let { f -> r.any { f[it] > 0 } } == true
        val off get() = last == null
        val on get() = last?.any { it > 0 } == true }

    private fun TestScope.lights(seen: Seen, needs: () -> Boolean = { false }, brightness: () -> Int? = { 1000 }) =
        Lights(seen.out, this, { testScheduler.currentTime }, brightness, needs)

    @Test fun framesLightOnlyTheirStrip() {
        // working: a short lit run that goes round every LED in one lap
        val laps = (0 until 2_000 step 20).map { GlyphFrames.working(it.toLong(), 4000) }
        laps.all { f -> f.count { it > 0 } in 1..7 } shouldBe true
        (0 until 36).all { i -> laps.any { it[i] > 0 } } shouldBe true
        GlyphFrames.needs(0, 4000).withIndex().all { (i, v) -> (v > 0) == (i in A) } shouldBe true
        GlyphFrames.needs(200, 4000).all { it == 0 } shouldBe true // between the two blinks
        GlyphFrames.sweep(GlyphFrames.SWEEP_MS - 1, 4000)!!.withIndex().all { (i, v) -> v == 0 || i in C } shouldBe true
        GlyphFrames.sweep(GlyphFrames.SWEEP_MS, 4000) shouldBe null
    }

    @Test fun workingCirclesUntilTheLastSessionStops() = runTest {
        val seen = Seen(); val l = lights(seen)
        l.working("a", true); l.working("b", true); advanceTimeBy(500); runCurrent()
        seen.on shouldBe true
        l.working("a", false); advanceTimeBy(500); runCurrent(); seen.on shouldBe true
        l.working("b", false); advanceTimeBy(500); runCurrent(); seen.off shouldBe true
        advanceUntilIdle() // the loop stopped: nothing keeps running
    }

    @Test fun needsYouWinsAndEndsWhenTheShadeNoLongerHasIt() = runTest {
        var needs = true; val seen = Seen(); val l = lights(seen, needs = { needs })
        l.working("a", true); l.nudge(needsPosted = true); runCurrent()
        seen.lit(A) shouldBe true; seen.lit(B) shouldBe false
        needs = false; advanceTimeBy(Lights.CHECK_MS + 100); runCurrent() // swiped away, or Home cleared it
        seen.lit(A) shouldBe false; seen.on shouldBe true
        l.working("a", false); advanceUntilIdle(); seen.off shouldBe true
    }

    @Test fun needsYouBlinksFiveMinutesAtMost() = runTest {
        val seen = Seen(); val l = lights(seen, needs = { true })
        l.nudge(needsPosted = true); advanceTimeBy(Lights.NEEDS_MAX_MS + 2 * Lights.CHECK_MS); runCurrent()
        seen.off shouldBe true
        l.nudge(needsPosted = true); runCurrent(); seen.lit(A) shouldBe true // a new one starts again
        advanceUntilIdle()
    }

    /** Codex P1: a second needs-you alert while the first blinks crashed the renderer (needsFrom read as null). */
    @Test fun aSecondNeedsYouWhileBlinkingRestartsTheBlink() = runTest {
        val seen = Seen(); val l = lights(seen, needs = { true })
        l.nudge(needsPosted = true); advanceTimeBy(500); runCurrent()
        l.nudge(needsPosted = true); runCurrent(); advanceTimeBy(Lights.FRAME_MS); runCurrent()
        seen.lit(A) shouldBe true
        advanceUntilIdle()
    }

    @Test fun aResultSweepsOnceThenWorkingGoesOn() = runTest {
        val seen = Seen(); val l = lights(seen)
        l.working("a", true); l.done(); runCurrent(); seen.lit(C) shouldBe true
        advanceTimeBy(GlyphFrames.SWEEP_MS + 100); runCurrent(); seen.on shouldBe true
        l.working("a", false); advanceUntilIdle()
    }

    @Test fun glyphsSwitchedOffOnThePhoneShowNothing() = runTest {
        val seen = Seen(); val l = lights(seen, brightness = { null })
        l.working("a", true); l.done(); runCurrent(); seen.off shouldBe true
        advanceUntilIdle()
    }

    /** The route: a real Agent turn saves THINKING through the watched store, so the lights breathe while it runs and stop after. */
    @Test fun anAgentTurnCirclesWhileItRuns() = runTest {
        val seen = Seen(); val l = lights(seen)
        val gate = CompletableDeferred<Unit>()
        val store = object : SessionStore {
            val s = HashMap<String, Session>(); val t = HashMap<String, MutableList<Turn>>()
            override suspend fun load(id: String) = s[id]
            override suspend fun save(x: Session) { s[x.id] = x }
            override suspend fun turns(id: String) = t[id].orEmpty().toList()
            override suspend fun append(id: String, x: Turn) { t.getOrPut(id) { mutableListOf() } += x }
            override suspend fun delete(id: String) { s -= id }
            override suspend fun recent(limit: Int) = s.values.toList()
        }
        val brain = object : Brain { override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
            gate.await(); return BrainReply.Text(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject { put("text", "Done.") } } }, "Done.") } }
        val agent = Agent(store.watchedBy(l), brain, emptyList(), { 0 }, this)
        agent.start("find a cafe", com.misura.core.agent.TurnOrigin.OWNER); runCurrent(); advanceTimeBy(300); runCurrent()
        seen.on shouldBe true
        gate.complete(Unit); advanceTimeBy(500); runCurrent()
        seen.off shouldBe true
        advanceUntilIdle()
    }

    /** The route: SessionAlerts posts "needs your OK" -> the lights blink; the owner swipes it away -> they stop. A result -> one sweep. */
    @Test fun theShadesAlertsDriveTheLights() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(NotificationManager::class.java)
        val seen = Seen()
        Glyph.lights = lights(seen, needs = { nm.activeNotifications.any { it.tag?.startsWith("needs:") == true } })
        try {
            SessionAlerts.show(app, "s1", Alert.NeedsOk("Message to a friend")); runCurrent()
            seen.lit(A) shouldBe true
            nm.cancel(SessionAlerts.needsTag("s1"), 1); advanceTimeBy(Lights.CHECK_MS + 100); runCurrent() // swiped
            seen.off shouldBe true
            SessionAlerts.show(app, "s2", Alert.Result("cafe", "Found 3 places")); runCurrent()
            seen.lit(C) shouldBe true
            advanceUntilIdle(); seen.off shouldBe true
        } finally { Glyph.lights = null; SessionAlerts.clearAll(app) }
    }
}
