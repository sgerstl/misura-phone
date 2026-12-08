package com.misura.phone.nextup

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Instances
import androidx.test.core.app.ApplicationProvider
import com.misura.core.nextup.LOOK_AHEAD_MS
import com.misura.core.nextup.LOOK_BACK_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver

private class Cal(val id: Long, val owner: String, val account: String, val visible: Int = 1)
private class Inst(
    val id: Long, val cal: Long, val title: String? = "Event", val location: String? = null, val description: String? = null,
    val begin: Long = 1_000, val end: Long = 2_000, val allDay: Int = 0, val self: Int = Attendees.ATTENDEE_STATUS_ACCEPTED,
)

/** In-memory stand-in for the calendar store: answers the Calendars and Instances queries and records the Instances range. */
private class FakeCalendar : ContentProvider() {
    var calendars = listOf<Cal>()
    var instances = listOf<Inst>()
    var range: Pair<Long, Long>? = null
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val cols = projection ?: emptyArray()
        val c = MatrixCursor(cols)
        if (uri.path!!.startsWith("/instances")) {
            val seg = uri.pathSegments
            range = seg[seg.size - 2].toLong() to seg[seg.size - 1].toLong()
            instances.forEach { i ->
                c.addRow(cols.map { col ->
                    when (col) {
                        Instances.EVENT_ID -> i.id; Instances.TITLE -> i.title; Instances.EVENT_LOCATION -> i.location
                        Instances.DESCRIPTION -> i.description; Instances.BEGIN -> i.begin; Instances.END -> i.end
                        Instances.ALL_DAY -> i.allDay; Instances.CALENDAR_ID -> i.cal; Instances.SELF_ATTENDEE_STATUS -> i.self
                        else -> null
                    }
                })
            }
        } else {
            calendars.forEach { k ->
                c.addRow(cols.map { col ->
                    when (col) {
                        Calendars._ID -> k.id; Calendars.OWNER_ACCOUNT -> k.owner; Calendars.ACCOUNT_NAME -> k.account
                        Calendars.VISIBLE -> k.visible; else -> null
                    }
                })
            }
        }
        return c
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NextUpCalendarTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val ctx: Context = app
    private lateinit var fake: FakeCalendar

    @Before fun setUp() {
        fake = Robolectric.setupContentProvider(FakeCalendar::class.java, CalendarContract.AUTHORITY)
        fake.calendars = listOf(Cal(1, "me@example.com", "me@example.com"))
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR)
    }

    @Test fun deniedPermissionGivesNothing() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_CALENDAR)
        fake.instances = listOf(Inst(1, 1))
        assertTrue(NextUpCalendar(ctx).events(5_000).isEmpty())
    }

    @Test fun onlyOwnCalendars() {
        fake.calendars = listOf(Cal(1, "me@example.com", "me@example.com"), Cal(2, "boss@example.com", "me@example.com"),
            Cal(3, "me@example.com", "me@example.com", visible = 0))
        fake.instances = listOf(Inst(10, 1), Inst(11, 2), Inst(12, 3))
        assertEquals(listOf(10L), NextUpCalendar(ctx).events(5_000).map { it.id })
    }

    @Test fun declinedAndAllDayDropped() {
        fake.instances = listOf(Inst(10, 1), Inst(11, 1, self = Attendees.ATTENDEE_STATUS_DECLINED), Inst(12, 1, allDay = 1))
        assertEquals(listOf(10L), NextUpCalendar(ctx).events(5_000).map { it.id })
    }

    @Test fun rangeIsLookBackAndAhead() {
        NextUpCalendar(ctx).events(10_000_000_000L)
        assertEquals(10_000_000_000L - LOOK_BACK_MS to 10_000_000_000L + LOOK_AHEAD_MS, fake.range)
    }

    @Test fun descriptionIsReadNullsBecomeEmptyAndSortedByBegin() {
        fake.instances = listOf(Inst(1, 1, title = "B", description = "Booking 123", location = "Hall", begin = 3_000, end = 4_000),
            Inst(2, 1, title = null, begin = 1_000, end = 2_000))
        val e = NextUpCalendar(ctx).events(5_000)
        assertEquals(listOf(2L, 1L), e.map { it.id })
        assertEquals("", e[0].title); assertEquals("", e[0].location); assertEquals("", e[0].description)
        assertEquals("Booking 123", e[1].description); assertEquals("Hall", e[1].location)
        assertEquals(3_000L, e[1].begin); assertEquals(4_000L, e[1].end)
    }

    @Test fun observeFiresOnChangeAndStopsAfterUnregister() {
        var n = 0
        val stop = NextUpCalendar(ctx).observe { n++ }
        ctx.contentResolver.notifyChange(CalendarContract.Events.CONTENT_URI, null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, n)
        stop()
        ctx.contentResolver.notifyChange(CalendarContract.Events.CONTENT_URI, null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, n)
    }
}

/** The calendar provider refuses observers without permission; Robolectric does not, so this shadow does. */
@Implements(ContentResolver::class)
class RefusingResolverShadow : ShadowContentResolver() {
    @Implementation
    override fun registerContentObserver(uri: Uri, descendants: Boolean, observer: ContentObserver) {
        val denied = RuntimeEnvironment.getApplication().checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED
        if (denied || refuses) throw SecurityException("no calendar permission")
        super.registerContentObserver(uri, descendants, observer)
    }
    companion object { var refuses = false }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [RefusingResolverShadow::class])
class NextUpCalendarRefusedObserverTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    @After fun reset() { RefusingResolverShadow.refuses = false }

    @Test fun observeWithDeniedPermissionDoesNotThrowAndGivesANoOp() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_CALENDAR)
        NextUpCalendar(app).observe { }()
    }

    @Test fun observeWhenRegistrationThrowsSecurityExceptionGivesANoOp() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR)
        RefusingResolverShadow.refuses = true
        NextUpCalendar(app).observe { }()
    }
}
