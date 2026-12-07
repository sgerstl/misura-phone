package com.misura.phone.cards

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.misura.core.agent.PlaceFact
import com.misura.phone.screen.PlaceCard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Nothing look (§13): a place card keeps one height whatever its content, also with large text, so the carousel never jumps. */
@RunWith(RobolectricTestRunner::class)
// Native graphics: the default fake graphics gives text no real size, so every card would trivially match.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class NothingCardsTest {
    @get:Rule val compose = createComposeRule()
    private val systemFonts = Looks.fontDir

    // One stand-in font folder for the whole run: the Nothing font families are cached once per process, so a folder that
    // went away after an earlier test would change what later tests measure.
    companion object {
        val fonts: File by lazy {
            kotlin.io.path.createTempDirectory("nothing-fonts").toFile().also { d ->
                listOf("NDot55Caps.otf", "Ndot-57.otf", "NType82-Headline.otf", "NType82-Regular.otf").forEach { File(d, it).writeText("x") }
                d.deleteOnExit()
            }
        }
    }

    @Before fun nothing() {
        Looks.fontDir = fonts
        Looks.use(Look.NOTHING)
    }
    @After fun reset() { Looks.fontDir = systemFonts; Looks.use(Look.MISURA) }

    @Test fun aLongPlaceAndAShortOneTakeTheSameHeightAtLargeText() {
        val short = PlaceFact("a", "Oto", why = "Quiet.", rating = 4.9, ratingCount = 87, kind = "Cafe", price = 1)
        val long = PlaceFact("b", "Café Kranzler am Kurfürstendamm und Umgebung", why = "A very long reason. ".repeat(12),
            rating = 4.7, ratingCount = 12_345, kind = "Coffee shop and roastery with a bakery corner", price = 3)
        // The pick: PICK sits beside the name when there is no photo.
        val bare = PlaceFact("c", "Picked place", why = "Close by.", rating = 4.2, ratingCount = 9, kind = "Bar")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.3f)) {
                // Side by side like the carousel, so no card is squeezed by the test screen's height (place cards scroll inside).
                Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.Top) {
                    Column(Modifier.width(300.dp).testTag("short")) { PlaceCard(short, isPick = false, photos = null) {} }
                    Column(Modifier.width(300.dp).testTag("long")) { PlaceCard(long, isPick = false, photos = null) {} }
                    Column(Modifier.width(300.dp).testTag("bare")) { PlaceCard(bare, isPick = true, photos = null) {} }
                }
            }
        }
        val a = compose.onNodeWithTag("short").fetchSemanticsNode().size.height
        val b = compose.onNodeWithTag("long").fetchSemanticsNode().size.height
        assertEquals(a, b)
        assertEquals(a, compose.onNodeWithTag("bare").fetchSemanticsNode().size.height)
    }

    /** 7 Dec phone: the Nothing field had lost its padding, focus ring and TalkBack label (they hung on Misura's branch only).
     *  The label is checked here; the padding was checked on the phone (Robolectric places the hint at the field's edge). */
    @Test fun theNothingFieldKeepsItsTalkBackLabel() {
        compose.setContent { Field("", {}, "What should we do?", Modifier.width(300.dp)) }
        compose.onNodeWithContentDescription("What should we do?").assertExists()
    }
}
