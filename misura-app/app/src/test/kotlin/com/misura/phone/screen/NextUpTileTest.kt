package com.misura.phone.screen

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.misura.core.nextup.NextKind
import com.misura.core.nextup.NextOpen
import com.misura.core.nextup.NextUp
import com.misura.phone.cards.Look
import com.misura.phone.cards.Looks
import com.misura.phone.cards.M
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class NextUpTileTest {
    @get:Rule val compose = createComposeRule()
    private val systemFonts = Looks.fontDir

    companion object {
        val fonts: File by lazy {
            kotlin.io.path.createTempDirectory("nothing-fonts").toFile().also { d ->
                listOf("NDot55Caps.otf", "Ndot-57.otf", "NType82-Headline.otf", "NType82-Regular.otf").forEach { File(d, it).writeText("x") }
                d.deleteOnExit()
            }
        }
    }

    @After fun reset() { Looks.fontDir = systemFonts; Looks.use(Look.MISURA) }

    private fun use(look: Look) { Looks.fontDir = fonts; Looks.use(look) }

    private fun tile(title: String = "ICE 1234 09:14 → Berlin", detail: String = "in 40 min · Platform 7", progress: Float? = null,
        label: String = "Next · train", onTheWay: Boolean = progress != null) =
        NextUp(1, 0, NextKind.TRAIN, onTheWay, label, title, detail, progress, "Open trip", NextOpen.Event(1), null)

    private fun color(tag: String): Color {
        val out = mutableListOf<TextLayoutResult>()
        val node: SemanticsNode = compose.onNodeWithTag(tag).fetchSemanticsNode()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(out)
        return out.first().layoutInput.style.color
    }

    @Test fun drawsInMisura() = draws(Look.MISURA)
    @Test fun drawsInNothing() = draws(Look.NOTHING)
    @Test fun oneLineEachAt130PercentTextMisura() = oneLine(Look.MISURA)
    @Test fun oneLineEachAt130PercentTextNothing() = oneLine(Look.NOTHING)

    private fun draws(look: Look) {
        run {
            use(look)
            compose.setContent { NextUpTile(tile(), mark = null, onOpen = {}, modifier = Modifier.width(320.dp)) }
            val label = if (look == Look.NOTHING) "NEXT · TRAIN" else "Next · train"
            compose.onNodeWithText(label).assertExists()
            compose.onNodeWithText("ICE 1234 09:14 → Berlin").assertExists()
            compose.onNodeWithText("in 40 min · Platform 7").assertExists()
            compose.onNodeWithText("Open trip").assertExists()
        }
    }

    @Test fun nothingLabelIsAccent() {
        use(Look.NOTHING)
        compose.setContent { NextUpTile(tile(), null, {}) }
        assertEquals(Color(0xFFD71921), color("tile-label"))
        assertEquals(M.orange, color("tile-label"))
    }

    @Test fun misuraLabelIsTextTwo() {
        use(Look.MISURA)
        compose.setContent { NextUpTile(tile(), null, {}) }
        assertEquals(M.text2, color("tile-label"))
    }

    @Test fun progressHasANowMarkerMisura() = marker(Look.MISURA)
    @Test fun progressHasANowMarkerNothing() = marker(Look.NOTHING)

    private fun marker(look: Look) {
        use(look)
        compose.setContent { NextUpTile(tile(progress = 0.5f, label = "On the way"), null, {}) }
        fun colors(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().map { it.config[SegmentColor] }
        assertEquals(List(7) { M.text }, colors("seg-done"))
        assertEquals(listOf(M.orange), colors("seg-now"))
        assertEquals(List(6) { M.barOff }, colors("seg-rest"))
        assertEquals(if (look == Look.NOTHING) Color(0xFFD71921) else Color(0xFFF47B30), M.orange)
        compose.onNodeWithTag("tile-detail").assertExists()
    }

    @Test fun misuraLabelIsHanken() {
        use(Look.MISURA)
        compose.setContent { NextUpTile(tile(), null, {}) }
        val out = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("tile-label").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(out)
        assertEquals(com.misura.phone.cards.Hanken, out.first().layoutInput.style.fontFamily)
    }

    @Test fun noStripWhenNotOnTheWay() {
        use(Look.NOTHING)
        compose.setContent { NextUpTile(tile(), null, {}) }
        compose.onAllNodesWithTag("seg-now").assertCountEquals(0)
    }

    @Test fun nowSegmentStaysInsideTheStrip() {
        assertEquals(0, nowSegment(0f)); assertEquals(13, nowSegment(1f)); assertEquals(13, nowSegment(0.99f)); assertEquals(0, nowSegment(-1f))
    }

    private fun oneLine(look: Look) {
        run {
            use(look)
            compose.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.3f)) {
                    Column {
                        NextUpTile(tile("ICE 9 08:00 → Ulm", "in 5 min"), null, {}, Modifier.width(300.dp).testTag("short"))
                        NextUpTile(tile("ICE 1234 09:14 → " + "Frankfurt am Main Hauptbahnhof ".repeat(4), "in 40 min · " + "Very long platform description ".repeat(6)),
                            null, {}, Modifier.width(300.dp).testTag("long"))
                    }
                }
            }
            assertEquals(compose.onNodeWithTag("short").fetchSemanticsNode().size.height, compose.onNodeWithTag("long").fetchSemanticsNode().size.height)
            for (tag in listOf("tile-title", "tile-detail")) {
                val out = mutableListOf<TextLayoutResult>()
                compose.onAllNodesWithTag(tag)[1].fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(out)
                assertEquals(1, out.first().lineCount)
                assertTrue(out.first().hasVisualOverflow)
            }
        }
    }
}
