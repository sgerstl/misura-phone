package com.misura.phone.nextup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NextUpHiddenTest {
    private val day = 24 * 3_600_000L

    @Test fun hidesOneOccurrenceAndKeepsItAcrossInstances() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val now = 10 * day
        NextUpHidden(ctx).hide(1, now + 1000, now)
        NextUpHidden(ctx).hide(1, now + day, now) // the same event, another day
        assertEquals(setOf("1:${now + 1000}", "1:${now + day}"), NextUpHidden(ctx).all())
    }

    @Test fun dropsEntriesOlderThanTwoDaysOnWrite() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val h = NextUpHidden(ctx)
        val then = 100 * day
        h.hide(7, then, then)
        h.hide(8, then + 3 * day, then + 3 * day) // 3 days later: the first began more than two days ago
        assertEquals(setOf("8:${then + 3 * day}"), h.all())
    }
}
