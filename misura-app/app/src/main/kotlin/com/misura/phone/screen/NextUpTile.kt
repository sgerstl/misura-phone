package com.misura.phone.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.misura.core.nextup.NextUp
import com.misura.phone.cards.Hanken
import com.misura.phone.cards.Kind
import com.misura.phone.cards.LocalRadii
import com.misura.phone.cards.Looks
import com.misura.phone.cards.M
import com.misura.phone.cards.MButton
import com.misura.phone.cards.T
import com.misura.phone.cards.u

const val PROGRESS_SEGMENTS = 14

/** The drawn colour of a strip segment, for tests. */
internal val SegmentColor = androidx.compose.ui.semantics.SemanticsPropertyKey<androidx.compose.ui.graphics.Color>("SegmentColor")

/** Segments before the current position are done; this one is "now" (the strip never shows as finished while on the way). */
internal fun nowSegment(progress: Float): Int = (progress.coerceIn(0f, 1f) * PROGRESS_SEGMENTS).toInt().coerceAtMost(PROGRESS_SEGMENTS - 1)

/**
 * The next-up tile (spec 8 Dec): label and app mark on top, title, then detail (with a progress strip while on the way)
 * beside one verb button. Only the button taps; the tile itself is not clickable.
 */
@Composable
fun NextUpTile(n: NextUp, mark: (@Composable () -> Unit)?, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().background(M.surface, RoundedCornerShape(LocalRadii.current.card)).padding(12.u),
        verticalArrangement = Arrangement.spacedBy(4.u),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Nothing's small dot labels are capitals in Nothing OS.
            Text(if (Looks.nothing) n.label.uppercase() else n.label, style = if (Looks.nothing) T.src else T.src.copy(fontFamily = Hanken), color = M.tileLabel, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).testTag("tile-label"))
            if (mark != null) Box(Modifier.padding(start = 8.u)) { mark() }
        }
        Text(n.title, style = T.who, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("tile-title"))
        if (n.progress != null) Text(n.detail, style = T.msg, color = M.text2, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("tile-detail"))
        Row(Modifier.padding(top = 6.u), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).padding(end = 10.u)) {
                if (n.progress != null) Strip(n.progress!!)
                else Text(n.detail, style = T.msg, color = M.text2, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("tile-detail"))
            }
            MButton(n.action, Kind.Forward, onClick = onOpen)
        }
    }
}

@Composable
private fun Strip(progress: Float) {
    val now = nowSegment(progress)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.u)) {
        repeat(PROGRESS_SEGMENTS) { i ->
            val (tag, color) = when {
                i < now -> "seg-done" to M.text
                i == now -> "seg-now" to M.orange
                else -> "seg-rest" to M.barOff
            }
            Box(Modifier.weight(1f).height(8.u).background(color, RoundedCornerShape(2.u)).testTag(tag).semantics { this[SegmentColor] = color })
        }
    }
}
