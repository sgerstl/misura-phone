package com.misura.core.voice

import com.misura.core.agent.MemDoc
import com.misura.core.agent.rankMemory

/**
 * Both sides of a voice conversation, as lines: "Owner: …" from final transcribed items only (an unsettled sentence never becomes a note
 * source) and "Misura: …" from the voice model's own spoken words, marked " [talked over]" when the owner cut it off (generated is not
 * heard). Handed to the Agent as background with each hand-over, never as the owner's words. Every cap counts the rendered text: labels,
 * marks and line breaks. [clock] stamps [changedAt], the conversation's last line, for carrying it on to the next click.
 */
class Transcript(private val clock: () -> Long = { 0L }) {
    private class Line(val id: String?, val who: String, var text: String) {
        var over = false
        /** From a conversation this one carried on. */
        var carried = false
        val mark get() = if (over) TALKED_OVER else ""
        fun render() = "$who: $text$mark"
        /** This line in at most [room] characters: its label, then the end of its words (where the latest are), then its mark. */
        fun tail(room: Int): String? {
            val keep = room - "$who: $CUT".length - mark.length
            return if (keep <= 0) null else "$who: $CUT${text.takeLast(keep)}$mark"
        }
    }
    private val lines = ArrayDeque<Line>()
    /** Items cut off before their words came. Bounded: an id that never gets words must not pile up. */
    private val cut = LinkedHashSet<String>()

    /** When the last line came or changed; null = nothing said yet. */
    @Volatile var changedAt: Long? = null; private set

    /** Characters kept, rendered: lines, labels, marks and the line breaks between them. */
    val chars: Int @Synchronized get() = rendered(lines)

    @Synchronized fun owner(text: String) = add(Line(null, "Owner", text.trim()))

    /** The voice's words for [itemId]; the same item again (late words of a cut turn) replaces its line's words. */
    @Synchronized fun said(itemId: String, text: String) {
        val words = text.trim()
        if (words.isEmpty()) return
        val line = lines.lastOrNull { it.id == itemId }
        if (line != null) { line.text = words; touched() } else add(Line(itemId, "Misura", words).also { if (cut.remove(itemId)) it.over = true })
    }

    @Synchronized fun talkedOver(itemIds: Collection<String>) {
        for (id in itemIds) {
            val line = lines.lastOrNull { it.id == id }
            if (line != null) line.over = true else { cut += id; while (cut.size > CUT_MAX) cut.remove(cut.first()) }
        }
        fit()
    }

    /** Everything so far came from the last conversation, carried on by a click. */
    @Synchronized fun carry() = lines.forEach { it.carried = true }
    /** The carried-on session is gone (cleared on the phone): its talk goes with it; this conversation's own lines stay. */
    @Synchronized fun dropCarried() { lines.removeAll { it.carried } }

    private fun add(l: Line) {
        if (l.text.isEmpty()) return
        lines.addLast(l)
        touched()
    }
    private fun touched() { changedAt = clock(); fit() }

    /** Oldest lines out until the rest fits [KEEP]; a single line over it keeps its end. */
    private fun fit() {
        while (rendered(lines) > KEEP && lines.size > 1) lines.removeFirst()
        lines.singleOrNull()?.takeIf { it.render().length > KEEP }?.let { l -> l.text = CUT + l.text.takeLast(KEEP - (l.render().length - l.text.length) - CUT.length) }
    }

    /**
     * The background for a hand-over: the last [RECENT] characters as they are (a line that only partly fits keeps its label and its end),
     * then up to [OLDER] characters of earlier lines that match [words] (the owner's current words), placed first, in the order they were
     * said. Null when nothing was said yet.
     */
    @Synchronized fun context(words: String, others: Collection<String> = emptyList()): String? {
        // What the owner said for other requests is their jobs' business: a new café search must not message someone too (phone, 4 Dec).
        val lines = if (others.isEmpty()) this.lines else ArrayDeque(this.lines.filterNot { l -> l.who == "Owner" && others.any { l.text in it } })
        if (lines.isEmpty()) return null
        val recent = ArrayDeque<String>()
        var room = RECENT
        var i = lines.size - 1
        while (i >= 0) {
            val sep = if (recent.isEmpty()) 0 else 1
            val r = lines[i].render()
            if (r.length + sep <= room) { room -= r.length + sep; recent.addFirst(r); i-- ; continue }
            // The line a short request points at ("note that") may be long: its end comes, never nothing.
            lines[i].tail(room - sep)?.let { recent.addFirst(it) }
            i--
            break
        }
        val older = lines.subList(0, i + 1).map { it.render() }
        // In score order, each with its line break, and the "…" line after them: all within OLDER.
        var left = OLDER - SKIP.length
        val picked = mutableListOf<Pair<Int, String>>()
        for (e in rankMemory(words, older.mapIndexed { n, l -> MemDoc("$n", "", l, null) }, OLDER)) {
            val text = e.text.take((left - (if (picked.isEmpty()) 0 else 1)).coerceAtLeast(0))
            if (text.isEmpty()) break
            left -= text.length + if (picked.isEmpty()) 0 else 1
            picked += e.source.toInt() to text
        }
        val head = if (picked.isEmpty()) "" else picked.sortedBy { it.first }.joinToString("\n") { it.second } + SKIP
        return VoiceDesk.CONTEXT_HEAD + head + recent.joinToString("\n") + ")"
    }

    private fun rendered(ls: Collection<Line>) = ls.sumOf { it.render().length } + (ls.size - 1).coerceAtLeast(0)

    companion object {
        const val KEEP = 12_000
        const val RECENT = 3_000
        const val OLDER = 1_000
        const val TALKED_OVER = " [talked over]"
        private const val CUT = "…"
        private const val SKIP = "\n…\n"
        private const val CUT_MAX = 50
    }
}
