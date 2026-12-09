package com.misura.phone.cards

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The look choice (§13): offered only where Nothing OS's fonts are, Nothing by default there, the owner's pick kept, and tokens follow. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LooksTest {
    @get:Rule val dir = TemporaryFolder()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val systemFonts = Looks.fontDir

    @After fun reset() { Looks.fontDir = systemFonts; Looks.use(Look.MISURA) }

    private fun nothingPhone() {
        listOf("NDot55Caps.otf", "Ndot-57.otf", "NType82-Headline.otf", "NType82-Regular.otf").forEach { File(dir.root, it).writeText("x") }
        Looks.fontDir = dir.root
    }

    @Test fun anOtherPhoneOnlyHasMisurasLookEvenIfNothingWasSaved() {
        Looks.fontDir = dir.root
        Looks.save(ctx, Look.NOTHING)
        Looks.load(ctx)
        assertEquals(listOf(Look.MISURA), Looks.available())
        assertEquals(Look.MISURA, Looks.current)
    }

    @Test fun aNothingPhoneStartsInTheNothingLookAndKeepsTheOwnersPick() {
        nothingPhone()
        Looks.load(ctx)
        assertEquals(Look.NOTHING, Looks.current)
        Looks.save(ctx, Look.MISURA)
        Looks.use(Look.NOTHING)
        Looks.load(ctx)
        assertEquals(Look.MISURA, Looks.current)
    }

    @Test fun tokensFollowTheLook() {
        nothingPhone()
        Looks.use(Look.MISURA)
        val orange = M.orange; val sans = T.msg.fontFamily
        Looks.use(Look.NOTHING)
        assertNotEquals(orange, M.orange)
        assertEquals(Geist, T.msg.fontFamily)
        assertNotEquals(sans, T.msg.fontFamily)
    }

    @Test fun aHomeLineSplitsAtItsFirstDotIntoAskedAndState() {
        Looks.use(Look.NOTHING)
        val line = com.misura.phone.lookLine("Find a café · Café Oto · 4 min")
        assertEquals("Find a café · Café Oto · 4 min", line.text)
        val spans = line.spanStyles.map { it.item.color to line.text.substring(it.start, it.end) }
        assertEquals(listOf(M.orange to " · ", M.text2 to "Café Oto · 4 min"), spans)
    }
}
