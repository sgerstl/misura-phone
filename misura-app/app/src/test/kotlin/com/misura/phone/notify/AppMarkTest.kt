package com.misura.phone.notify

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.misura.phone.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Misura's own mark (orbit app icon, one state mark per alert), posted through the real alert paths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppMarkTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    private fun iconOf(tag: String?, id: Int? = null) =
        nm.activeNotifications.single { it.tag == tag && (id == null || it.id == id) }.notification.smallIcon.resId

    @Test fun eachAlertShowsItsStateMarkInMisurasOrange() {
        shadowOf(ctx as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        SessionAlerts.show(ctx, "s1", Alert.Result("Coffee", "Two near you."))
        SessionAlerts.show(ctx, "s2", Alert.NeedsOk("Send to Instinct?"))
        ProblemAlert.showSession(ctx, "s3", "It stopped.")
        assertEquals(R.drawable.ic_stat_done, iconOf(SessionAlerts.resultTag("s1")))
        assertEquals(R.drawable.ic_stat_needs, iconOf(SessionAlerts.needsTag("s2")))
        assertEquals(R.drawable.ic_stat_problem, iconOf(null, ProblemAlert.id("s3")))
        nm.activeNotifications.forEach { assertEquals(MISURA_ORANGE, it.notification.color) }
    }

    @Test fun theAppIconIsTheOrbit() {
        assertEquals(R.mipmap.ic_launcher, ctx.packageManager.getApplicationInfo(ctx.packageName, 0).icon)
    }
}
