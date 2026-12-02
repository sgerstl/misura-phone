package com.misura.core.voice

import com.misura.core.agent.MemDoc
import com.misura.core.agent.rankMemory

/**
 * Both sides of a voice conversation, as lines: "Owner: …" from final transcribed items only (an unsettled sentence never becomes a note
 * source) and "Misura: …" from the voice model's own spoken words, marked " [talked over]" when the owner cut it off (generated is not
 * heard). Handed to the Agent as background with each hand-over, never as the owner's words. Kept to [KEEP] characters, oldest lines first out.
 */
class Transcript {
    private class Line(val id: String?, val who: String, val text: String) {
        var over = false
        /** From a conversation this one carried on. */
        var carried = false
        override fun toString() = "$who: $text" + if (over) TALKED_OVER else ""
    }
    private val lines = ArrayDeque<Line>()
    /** Items cut off before their words came. Bounded: an id that never gets words must not pile up. */
    private val cut = LinkedHashSet<String>()

    /** Characters kept, lines and their line breaks. */
    val chars: Int @Synchronized get() = lines.sumOf { it.toString().length + 1 }

    @Synchronized fun owner(text: String) = add(Line(null, "Owner", text.trim()))
    @Synchronized fun said(itemId: String, text: String) = add(Line(itemId, "Misura", text.trim()).also { if (cut.remove(itemId)) it.over = true })

    @Synchronized fun talkedOver(itemIds: Collection<String>) {
        for (id in itemIds) {
            val line = lines.lastOrNull { it.id == id }
            if (line != null) line.over = true else { cut += id; while (cut.size > CUT_MAX) cut.remove(cut.first()) }
        }
    }

    /** Everything so far came from the last conversation, carried on by a click. */
    @Synchronized fun carry() = lines.forEach { it.carried = true }
    /** The carried-on session is gone (cleared on the phone): its talk goes with it; this conversation's own lines stay. */
    @Synchronized fun dropCarried() { lines.removeAll { it.carried } }

    private fun add(l: Line) {
        if (l.text.isEmpty()) return
        lines.addLast(l)
        var n = chars
        while (n > KEEP && lines.size > 1) n -= lines.removeFirst().toString().length + 1
    }

    /**
     * The background for a hand-over: the last [RECENT] characters as they are, then up to [OLDER] characters of earlier lines that match
     * [words] (the owner's current words), placed first, in the order they were said. Null when nothing was said yet.
     */
    @Synchronized fun context(words: String): String? {
        if (lines.isEmpty()) return null
        val all = lines.map { it.toString() }
        val recent = ArrayDeque<String>()
        var room = RECENT
        var i = all.size - 1
        while (i >= 0 && all[i].length + (if (recent.isEmpty()) 0 else 1) <= room) { room -= all[i].length + if (recent.isEmpty()) 0 else 1; recent.addFirst(all[i]); i-- }
        // One line longer than the whole window: its end, which is where the latest words are.
        if (recent.isEmpty()) { recent.addFirst(all[i].takeLast(RECENT)); i-- }
        val older = all.subList(0, i + 1)
        val picked = rankMemory(words, older.mapIndexed { n, l -> MemDoc("$n", "", l, null) }, OLDER).sortedBy { it.source.toInt() }.map { it.text }
        val body = (if (picked.isEmpty()) "" else picked.joinToString("\n") + "\n…\n") + recent.joinToString("\n")
        return VoiceDesk.CONTEXT_HEAD + body + ")"
    }

    companion object {
        const val KEEP = 12_000
        const val RECENT = 3_000
        const val OLDER = 1_000
        const val TALKED_OVER = " [talked over]"
        private const val CUT_MAX = 50
    }
}
