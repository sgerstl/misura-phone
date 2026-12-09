package com.misura.phone.screen

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.misura.core.agent.Agent
import com.misura.core.agent.Brain
import com.misura.core.agent.BrainReply
import com.misura.core.agent.ToolSpec
import com.misura.core.agent.Turn
import com.misura.core.shortcut.LinkTemplate
import com.misura.core.shortcut.Shortcut
import com.misura.core.shortcut.Target
import com.misura.phone.HomeScreen
import com.misura.phone.nextup.NextUpCalendar
import com.misura.phone.nextup.NextUpHidden
import com.misura.phone.shortcut.ShortcutStore
import com.misura.phone.store.MisuraDb
import com.misura.phone.store.RoomSessionStore
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The next-up tile on the real Home (spec 8 Dec): a real event in a local calendar of the emulator, read through the real [NextUpCalendar],
 * taps recorded by a fake launcher, the swipe through the real gesture. DB Navigator is faked installed by the injected set (the emulator has none).
 */
class HomeNextUpTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dbName = "home-nextup-test.db"
    private lateinit var db: MisuraDb
    private lateinit var sessions: RoomSessionStore
    private lateinit var store: ShortcutStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val account = "nextup-test@example.invalid"
    private var calendarId = 0L
    private val db_pkg = "de.hafas.android.db"

    @Before fun open() {
        for (p in listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) inst.uiAutomation.grantRuntimePermission(ctx.packageName, p)
        ctx.deleteDatabase(dbName); db = MisuraDb.open(ctx, dbName); sessions = RoomSessionStore(db)
        clearPrefs()
        ctx.getSharedPreferences("first-use", 0).edit().putBoolean("apps-opened", true).commit()
        store = ShortcutStore(ctx)
        removeCalendar(); calendarId = addCalendar()
    }
    @After fun close() {
        removeCalendar(); clearPrefs()
        ctx.getSharedPreferences("first-use", 0).edit().clear().commit()
        db.close()
    }
    private fun clearPrefs() {
        ctx.getSharedPreferences("shortcuts", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("next-up-hidden", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // ---- a local calendar, as a sync adapter for the local account ----
    private fun syncUri(base: Uri): Uri = base.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, account).appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()
    private fun addCalendar(): Long {
        val v = ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, account); put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL); put(Calendars.OWNER_ACCOUNT, account)
            put(Calendars.NAME, "nextup-test"); put(Calendars.CALENDAR_DISPLAY_NAME, "nextup-test"); put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.VISIBLE, 1); put(Calendars.SYNC_EVENTS, 1); put(Calendars.CALENDAR_TIME_ZONE, "UTC")
        }
        return ContentUris.parseId(ctx.contentResolver.insert(syncUri(Calendars.CONTENT_URI), v)!!)
    }
    private fun removeCalendar() {
        ctx.contentResolver.delete(syncUri(Calendars.CONTENT_URI), "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=?", arrayOf(account, CalendarContract.ACCOUNT_TYPE_LOCAL))
    }
    private fun addEvent(title: String, inMinutes: Long, minutes: Long = 60, location: String = "", description: String = ""): Long {
        val begin = System.currentTimeMillis() + inMinutes * 60_000
        val v = ContentValues().apply {
            put(Events.CALENDAR_ID, calendarId); put(Events.TITLE, title); put(Events.DTSTART, begin); put(Events.DTEND, begin + minutes * 60_000)
            put(Events.EVENT_TIMEZONE, "UTC"); put(Events.EVENT_LOCATION, location); put(Events.DESCRIPTION, description)
        }
        return ContentUris.parseId(ctx.contentResolver.insert(syncUri(Events.CONTENT_URI), v)!!)
    }

    // ---- Home ----
    private object NoBrain : Brain {
        override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply = error("no model call in these tests")
    }
    private fun agent() = Agent(sessions, NoBrain, emptyList(), System::currentTimeMillis, scope)
    private class Opens(private val answer: (Target) -> Boolean) {
        val asked = java.util.concurrent.CopyOnWriteArrayList<Target>()
        val events = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val open: suspend (Target) -> Boolean = { t -> asked += t; answer(t) }
    }
    private fun home(o: Opens, installed: Set<String> = setOf(db_pkg), calendar: NextUpCalendar = NextUpCalendar(ctx)) {
        rule.setContent { HomeScreen(agent(), sessions, null, null, shortcutStore = store, openTarget = o.open, nextUpCalendar = calendar,
            installedApps = { installed }, openEvent = { o.events += it }, nextUpHidden = NextUpHidden(ctx)) }
    }
    /** Home built again on the same activity (a recreation), with the real calendar. */
    private fun again(o: Opens) = rule.runOnUiThread { rule.activity.setContent { HomeScreen(agent(), sessions, null, null, shortcutStore = store, openTarget = o.open,
        nextUpCalendar = NextUpCalendar(ctx), installedApps = { setOf(db_pkg) }, openEvent = { _ -> }, nextUpHidden = NextUpHidden(ctx)) } }
    private fun count(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().size
    private fun waitFor(m: SemanticsMatcher, n: Int = 1, ms: Long = 8_000) = rule.waitUntil(ms) { count(m) >= n }
    private fun settle() { Thread.sleep(1_000); rule.waitForIdle() }
    private fun bounds(m: SemanticsMatcher) = rule.onNode(m).fetchSemanticsNode().boundsInRoot
    private val tileTitle = hasTestTag("tile-title")

    @Test fun trainEventShowsTileAndOpensJourneys() {
        addEvent("Train to Hamburg Hbf", 60)
        val o = Opens { true }; home(o)
        waitFor(hasText("Next · train")); waitFor(tileTitle)
        rule.onNodeWithText("Open trip").performClick()
        rule.waitUntil(5_000) { o.asked.isNotEmpty() }
        o.asked.toList() shouldBe listOf<Target>(Target.Link(LinkTemplate.DB_JOURNEYS, ""))
        o.events.toList() shouldBe emptyList()
    }

    @Test fun trainTapFallsBackToApp() {
        addEvent("Train to Hamburg Hbf", 60)
        val o = Opens { it is Target.App }; home(o)
        waitFor(hasText("Next · train"))
        rule.onNodeWithText("Open trip").performClick()
        rule.waitUntil(5_000) { o.asked.size == 2 }
        o.asked.toList() shouldBe listOf(Target.Link(LinkTemplate.DB_JOURNEYS, ""), Target.App(db_pkg))
        o.events.toList() shouldBe emptyList()
    }

    @Test fun trainWithoutTheAppOpensTheEvent() {
        val id = addEvent("Train to Hamburg Hbf", 60)
        val o = Opens { true }; home(o, installed = emptySet())
        waitFor(hasText("Next · train"))
        rule.onNodeWithText("Open event").performClick()
        rule.waitUntil(5_000) { o.events.isNotEmpty() }
        o.events.toList() shouldBe listOf(id)
        o.asked.toList() shouldBe emptyList()
    }

    @Test fun callShowsTenMinutesBefore() {
        val url = "https://meet.google.com/abc-defg-hij"
        addEvent("Weekly sync", 5, location = url)
        val o = Opens { true }; home(o)
        waitFor(hasText("Join"))
        rule.onNodeWithText("Join").performClick()
        rule.waitUntil(5_000) { o.asked.isNotEmpty() }
        o.asked.toList() shouldBe listOf<Target>(Target.Link(LinkTemplate.CALL_JOIN, url))
    }

    /** A link that will not open and has no app to fall back to: the calendar's own event view, never nothing. */
    @Test fun callThatWillNotOpenFallsBackToTheEvent() {
        val id = addEvent("Weekly sync", 5, location = "https://meet.google.com/abc-defg-hij")
        val o = Opens { false }; home(o)
        waitFor(hasText("Join")); rule.onNodeWithText("Join").performClick()
        rule.waitUntil(5_000) { o.events.isNotEmpty() }
        o.asked.toList() shouldBe listOf<Target>(Target.Link(LinkTemplate.CALL_JOIN, "https://meet.google.com/abc-defg-hij"))
        o.events.toList() shouldBe listOf(id)
    }

    @Test fun navigateThatWillNotOpenFallsBackToTheEvent() {
        val id = addEvent("Hair appointment", 30, location = "Example Street 12, Sample Town")
        val o = Opens { false }; home(o)
        waitFor(hasText("Navigate")); rule.onNodeWithText("Navigate").performClick()
        rule.waitUntil(5_000) { o.events.isNotEmpty() }
        o.asked.toList() shouldBe listOf<Target>(Target.Link(LinkTemplate.MAPS_NAV, "Example Street 12, Sample Town"))
        o.events.toList() shouldBe listOf(id)
    }

    @Test fun trainWhereLinkAndAppBothFailOpensTheEvent() {
        val id = addEvent("Train to Hamburg Hbf", 60)
        val o = Opens { false }; home(o)
        waitFor(hasText("Next · train")); rule.onNodeWithText("Open trip").performClick()
        rule.waitUntil(5_000) { o.events.isNotEmpty() }
        o.asked.toList() shouldBe listOf(Target.Link(LinkTemplate.DB_JOURNEYS, ""), Target.App(db_pkg))
        o.events.toList() shouldBe listOf(id)
    }

    @Test fun callMoreThanTenMinutesAwayShowsNothing() {
        addEvent("Weekly sync", 30, location = "https://meet.google.com/abc-defg-hij")
        home(Opens { true }); settle()
        rule.onAllNodes(hasText("Join")).assertCountEquals(0)
    }

    /** Whatever the tree says, without ids (they change on every composition) and without the minute-bound clock text. */
    private fun tree() = rule.onRoot().printToString(Int.MAX_VALUE).replace(Regex("Node #\\d+"), "Node").replace(Regex("@[0-9a-f]{5,}"), "@x").replace(Regex("Text = '\\[[^]]*:\\d\\d[^]]*]'"), "Text = clock")

    @Test fun nothingQualifiesHomeUnchanged() {
        val o = Opens { true }
        addEvent("Lunch", 30)
        home(o); settle()
        count(tileTitle) shouldBe 0
        val withEvent = tree()
        removeCalendar(); calendarId = addCalendar()
        again(o)
        settle()
        tree() shouldBe withEvent
    }

    @Test fun swipeHidesForThatEventOnly() {
        addEvent("Train to Hamburg Hbf", 60); addEvent("Train to Berlin Hbf", 90)
        val o = Opens { true }; home(o)
        waitFor(hasText("Hamburg", substring = true))
        rule.onAllNodes(hasText("Berlin", substring = true)).assertCountEquals(0)
        val b = bounds(tileTitle); val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        rule.onRoot().performTouchInput { swipe(Offset(root.width * 0.9f, b.center.y), Offset(root.width * 0.1f, b.center.y), 250) }
        waitFor(hasText("Berlin", substring = true)); settle()
        rule.onAllNodes(hasText("Hamburg", substring = true)).assertCountEquals(0)
        rule.onAllNodes(hasText("Berlin", substring = true)).assertCountEquals(1)
        o.asked.toList() shouldBe emptyList() // a swipe never opens
        // The replacement is really there: on screen, full height, and a tap on it opens (a swiped-away state must not carry over).
        val rb = bounds(hasText("Open trip")); val tb = bounds(tileTitle)
        check(rb.left >= 0f && rb.right <= root.right && rb.height > 20f && tb.height > 20f) { "replacement tile not displayed: title $tb button $rb root $root" }
        rule.onNodeWithText("Open trip").performClick()
        rule.waitUntil(5_000) { o.asked.isNotEmpty() }
        o.asked.toList() shouldBe listOf<Target>(Target.Link(LinkTemplate.DB_JOURNEYS, ""))
        // Home recreated: the hidden one stays hidden, the other still shows.
        again(o)
        waitFor(hasText("Berlin", substring = true)); settle()
        rule.onAllNodes(hasText("Hamburg", substring = true)).assertCountEquals(0)
    }

    private fun keep(title: String) = check(store.keep(Shortcut("id-$title", title, "prompt for $title", null, createdAt = System.currentTimeMillis()), null) == com.misura.phone.shortcut.KeepResult.Kept) { "store full" }

    /** The tile yields first: at every height the shortcut lines sit exactly where they sit without a tile, the tile appears only where it fits, and at least one height of each kind is seen. */
    @Test fun tileYieldsFirst() {
        keep("One"); keep("Two"); keep("Three")
        val lines = hasContentDescription(", shortcut", substring = true)
        var h by mutableStateOf(800.dp)
        var real by mutableStateOf(true)
        val o = Opens { true }
        val none = NextUpCalendar(object : ContextWrapper(ctx) {
            override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_DENIED
        })
        val live = NextUpCalendar(ctx)
        addEvent("Train to Hamburg Hbf", 60)
        rule.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, 1.3f)) {
                Box(Modifier.fillMaxWidth().height(h)) { HomeScreen(agent(), sessions, null, null, shortcutStore = store, openTarget = o.open,
                    nextUpCalendar = if (real) live else none, installedApps = { setOf(db_pkg) }, openEvent = {}, nextUpHidden = NextUpHidden(ctx)) }
            }
        }
        waitFor(lines, 1)
        real = true; waitFor(tileTitle) // the tile does show when there is room
        val heights = (800 downTo 300 step 20).map { it.dp }
        val reference = heights.associateWith { d -> real = false; h = d; settle(); rule.onAllNodes(lines).fetchSemanticsNodes().map { it.boundsInRoot } }
        var shown = 0; var hidden = 0
        for (d in heights) {
            real = true; h = d
            settle()
            val tile = count(tileTitle) > 0
            rule.onAllNodes(lines).fetchSemanticsNodes().map { it.boundsInRoot } shouldBe reference.getValue(d)
            if (tile) {
                shown++
                val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
                val first = rule.onAllNodes(lines).fetchSemanticsNodes().first().boundsInRoot
                val button = rule.onNodeWithText("Open trip").fetchSemanticsNode().boundsInRoot
                check(button.bottom <= first.top) { "tile $button runs into the first line $first at $d" }
                check(button.bottom <= root.bottom) { "tile off screen at $d" }
            } else hidden++
        }
        check(shown > 0 && hidden > 0) { "tile shown at $shown heights and hidden at $hidden: the sweep proves nothing" }
    }

    @Test fun permissionRevokedNoTile() {
        addEvent("Train to Hamburg Hbf", 60)
        NextUpCalendar(ctx).events(System.currentTimeMillis()).size shouldBe 1 // the event is really there and readable
        // A context that says "denied": the real reader refuses before it asks the provider (revoking for real would end this very process).
        val denied = NextUpCalendar(object : ContextWrapper(ctx) {
            override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_DENIED
        })
        home(Opens { true }, calendar = denied); settle()
        count(tileTitle) shouldBe 0
        rule.onAllNodes(hasText("Next · train")).assertCountEquals(0)
    }
}
