package com.misura.phone.nextup

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Instances
import com.misura.core.nextup.CalEvent
import com.misura.core.nextup.LOOK_AHEAD_MS
import com.misura.core.nextup.LOOK_BACK_MS

/** Reads the owner's own, visible calendars around now for the next-up tile. Denied permission or a failing provider gives nothing. */
class NextUpCalendar(private val ctx: Context) {
    fun events(now: Long): List<CalEvent> {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return emptyList()
        return try {
            val own = ownCalendars()
            if (own.isEmpty()) emptyList() else instances(now - LOOK_BACK_MS, now + LOOK_AHEAD_MS, own)
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    /** Calls [onChange] on the main thread whenever the calendar store changes; the returned function stops it. Without permission it does nothing. */
    fun observe(onChange: () -> Unit): () -> Unit {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return {}
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        try {
            ctx.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, observer)
        } catch (e: SecurityException) {
            return {}
        }
        return { ctx.contentResolver.unregisterContentObserver(observer) }
    }

    private fun ownCalendars(): Set<Long> = buildSet {
        val columns = arrayOf(Calendars._ID, Calendars.OWNER_ACCOUNT, Calendars.ACCOUNT_NAME, Calendars.VISIBLE)
        val selection = "${Calendars.OWNER_ACCOUNT}=${Calendars.ACCOUNT_NAME} AND ${Calendars.VISIBLE}=1"
        ctx.contentResolver.query(Calendars.CONTENT_URI, columns, selection, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == c.getString(2) && c.getInt(3) == 1) add(c.getLong(0))
        }
    }

    private fun instances(from: Long, to: Long, own: Set<Long>): List<CalEvent> {
        val uri = Instances.CONTENT_URI.buildUpon().also { ContentUris.appendId(it, from); ContentUris.appendId(it, to) }.build()
        val columns = arrayOf(Instances.EVENT_ID, Instances.TITLE, Instances.EVENT_LOCATION, Instances.DESCRIPTION, Instances.BEGIN,
            Instances.END, Instances.ALL_DAY, Instances.CALENDAR_ID, Instances.SELF_ATTENDEE_STATUS)
        val found = mutableListOf<CalEvent>()
        ctx.contentResolver.query(uri, columns, null, null, "${Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext()) {
                if (c.getLong(7) !in own || c.getInt(6) != 0 || c.getInt(8) == Attendees.ATTENDEE_STATUS_DECLINED) continue
                found += CalEvent(c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty(), c.getString(3).orEmpty(), c.getLong(4), c.getLong(5))
            }
        }
        return found.sortedBy { it.begin }
    }
}
