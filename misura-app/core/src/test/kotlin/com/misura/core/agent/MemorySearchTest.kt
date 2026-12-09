package com.misura.core.agent

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

class MemorySearchTest {
    private fun doc(source: String, title: String, text: String, age: String? = null) = MemDoc(source, title, text, age)

    @Test fun titleBeatsBody() {
        val body = doc("b.md", "Misc", "harbor harbor")
        val title = doc("a.md", "Harbor plan", "nothing relevant")
        rankMemory("harbor", listOf(body, title), 4000).map { it.source } shouldBe listOf("a.md", "b.md")
    }

    @Test fun stopWordsIgnored() {
        val d = doc("a.md", "Notes", "what about the with that from this")
        rankMemory("what about the with that from this you are", listOf(d), 4000) shouldBe emptyList()
        rankMemory("the harbor", listOf(doc("b.md", "Harbor", "x")), 4000).map { it.source } shouldBe listOf("b.md")
    }

    @Test fun respectsMaxChars() {
        val docs = (1..10).map { doc("f$it.md", "Harbor $it", "harbor ".repeat(80)) }
        val out = rankMemory("harbor", docs, 1000)
        (out.sumOf { it.text.length } <= 1000) shouldBe true
        (out.isNotEmpty()) shouldBe true
    }

    @Test fun excerptIsBestParagraph() {
        val text = "intro about harbor\n\nboat kayak sail dock\n\nthe kayak and the harbor dock plan\n\nlast"
        val out = rankMemory("harbor kayak dock", listOf(doc("a.md", "Water", text)), 4000).single()
        out.text shouldContain "kayak and the harbor dock"
        (out.text.length <= 600) shouldBe true
    }

    @Test fun noMatchEmpty() {
        rankMemory("zebra", listOf(doc("a.md", "Harbor", "boats")), 4000) shouldBe emptyList()
        rankMemory("", listOf(doc("a.md", "Harbor", "boats")), 4000) shouldBe emptyList()
    }

    @Test fun headingHitsAreNotAlsoBodyHits() {
        val heading = doc("h.md", "Misc", "# Harbor\nnothing")
        val title = doc("t.md", "Harbor", "nothing")
        rankMemory("harbor", listOf(heading, title), 4000).map { it.source } shouldBe listOf("t.md", "h.md")
    }

    @Test fun frontmatterScoresValuesNotKeys() {
        rankMemory("description", listOf(doc("a.md", "A", "---\nname: x\ndescription: foo\n---\nbar")), 4000) shouldBe emptyList()
        val folded = doc("f.md", "F", "---\nname: x\ndescription: >\n  harbor harbor\n---\nbody")
        val bodyOnly = doc("b.md", "B", "harbor harbor harbor harbor harbor")
        rankMemory("harbor", listOf(bodyOnly, folded), 4000).map { it.source } shouldBe listOf("f.md", "b.md")
    }

    @Test fun lastExcerptIsCutToTheRemainingBudget() {
        val out = rankMemory("harbor", listOf(doc("a.md", "A", "harbor " + "x".repeat(132))), 79).single()
        out.text.length shouldBe 79
    }

    @Test fun excerptIsNotTheFrontmatter() {
        val text = "---\ndescription: harbor kayak dock\n---\n\nplain intro\n\nharbor note"
        rankMemory("harbor kayak dock", listOf(doc("a.md", "A", text)), 4000).single().text shouldBe "harbor note"
    }
}
