package com.misura.core.agent

/** One searchable text: a reference file ([source] = its path) or a note. [age] is words ("3 days ago") or null. */
data class MemDoc(val source: String, val title: String, val text: String, val age: String?, val note: Boolean = false)
/** [note] says which store it came from, never a prefix of [source] (a file name can imitate any prefix). */
data class Excerpt(val source: String, val text: String, val age: String?, val note: Boolean = false)

private val STOP = setOf("the", "and", "for", "with", "that", "this", "from", "what", "have", "you", "are", "was", "were", "will", "about", "into")
private const val EXCERPT_MAX = 600
private const val BODY_CAP = 5

private val SPLIT = Regex("[^\\p{L}\\p{N}]+")
private val BLANK = Regex("\\n\\s*\\n")

private fun words(s: String): List<String> = s.lowercase().split(SPLIT).filter { it.length >= 3 && it !in STOP }

/** Word counts for the query terms only: one pass, no list of every word of a long file. */
private fun counts(s: String, terms: Set<String>): Map<String, Int> {
    val out = HashMap<String, Int>()
    val lower = s.lowercase()
    var i = 0
    val n = lower.length
    while (i < n) {
        while (i < n && !lower[i].isLetterOrDigit()) i++
        val start = i
        while (i < n && lower[i].isLetterOrDigit()) i++
        if (i - start >= 3) { val w = lower.substring(start, i); if (w in terms) out.merge(w, 1, Int::plus) }
    }
    return out
}

/** Splits a document into its frontmatter lines (between the first two `---` lines) and the rest. */
private fun split(text: String): Pair<List<String>, String> {
    val lines = text.lines()
    if (lines.firstOrNull()?.trim() != "---") return emptyList<String>() to text
    val end = lines.drop(1).indexOfFirst { it.trim() == "---" }.takeIf { it >= 0 } ?: return emptyList<String>() to text
    return lines.subList(1, end + 1) to lines.drop(end + 2).joinToString("\n")
}

/** The VALUES of the column-0 `name:` and `description:` keys, with the indented continuation lines of folded or block values; never the keys. */
private fun fieldValues(front: List<String>): String {
    val out = StringBuilder()
    var inField = false
    for (line in front) {
        val indented = line.isNotEmpty() && line[0].isWhitespace()
        if (!indented && line.isNotBlank()) {
            val key = line.substringBefore(':', "").trim()
            inField = ':' in line && (key == "name" || key == "description")
            if (inField) out.append(' ').append(line.substringAfter(':').trim().takeIf { it !in setOf(">", "|", ">-", "|-", ">+", "|+") }.orEmpty())
        } else if (inField) out.append(' ').append(line.trim())
    }
    return out.toString()
}

/**
 * Ranks [docs] against [query] and returns excerpts that fit [maxChars] in all. Per doc, per distinct query term:
 * 3 x hits in the title and the frontmatter name/description, 2 x hits in `#` headings, 1 x hits in the body (at most 5 per term).
 * Docs scoring 0 are dropped. The excerpt is the blank-line separated paragraph with the most distinct query terms, cut to 600 characters.
 */
fun rankMemory(query: String, docs: List<MemDoc>, maxChars: Int): List<Excerpt> {
    val terms = words(query).distinct()
    if (terms.isEmpty() || maxChars <= 0) return emptyList()
    val termSet = terms.toSet()
    val scored = docs.mapNotNull { d ->
        val (front, rest) = split(d.text)
        val important = words(d.title + " " + fieldValues(front))
        val restLines = rest.lines()
        val headings = counts(restLines.filter { it.startsWith("#") }.joinToString(" "), termSet)
        val body = counts(restLines.filterNot { it.startsWith("#") }.joinToString("\n"), termSet)
        val score = terms.sumOf { t ->
            3 * important.count { it == t } + 2 * (headings[t] ?: 0) + minOf(BODY_CAP, body[t] ?: 0)
        }
        if (score == 0) null else d to score
    }.sortedByDescending { it.second }
    val out = mutableListOf<Excerpt>()
    var left = maxChars
    for ((d, _) in scored) {
        val best = split(d.text).second.ifBlank { d.text }.split(BLANK).maxByOrNull { p -> val w = words(p).toSet(); terms.count { it in w } } ?: continue
        val cut = best.trim().take(EXCERPT_MAX)
        val fit = cut.take(left)
        if (fit.isEmpty()) break
        out += Excerpt(d.source, fit, d.age, d.note)
        left -= fit.length
    }
    return out
}
