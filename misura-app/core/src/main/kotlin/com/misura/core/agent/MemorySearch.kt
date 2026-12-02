package com.misura.core.agent

/** One searchable text: a reference file ([source] = its path) or a note. [age] is words ("3 days ago") or null. */
data class MemDoc(val source: String, val title: String, val text: String, val age: String?)
data class Excerpt(val source: String, val text: String, val age: String?)

private val STOP = setOf("the", "and", "for", "with", "that", "this", "from", "what", "have", "you", "are", "was", "were", "will", "about", "into")
private const val EXCERPT_MAX = 600
private const val BODY_CAP = 5
private const val MIN_TAIL = 80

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

private fun frontmatter(text: String): List<String> {
    val lines = text.lines()
    if (lines.firstOrNull()?.trim() != "---") return emptyList()
    val end = lines.drop(1).indexOfFirst { it.trim() == "---" }.takeIf { it >= 0 } ?: return emptyList()
    return lines.subList(1, end + 1)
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
        val front = frontmatter(d.text)
        val important = words(d.title + " " + front.filter { it.trimStart().let { l -> l.startsWith("name:") || l.startsWith("description:") } }.joinToString(" "))
        val headings = counts(d.text.lineSequence().filter { it.startsWith("#") }.joinToString(" "), termSet)
        val body = counts(d.text, termSet)
        val score = terms.sumOf { t ->
            3 * important.count { it == t } + 2 * (headings[t] ?: 0) + minOf(BODY_CAP, body[t] ?: 0)
        }
        if (score == 0) null else d to score
    }.sortedByDescending { it.second }
    val out = mutableListOf<Excerpt>()
    var left = maxChars
    for ((d, _) in scored) {
        val best = d.text.split(BLANK).maxByOrNull { p -> val w = words(p).toSet(); terms.count { it in w } } ?: continue
        val cut = best.trim().take(EXCERPT_MAX)
        val fit = if (cut.length <= left) cut else if (left >= MIN_TAIL) cut.take(left) else break
        out += Excerpt(d.source, fit, d.age)
        left -= fit.length
    }
    return out
}
