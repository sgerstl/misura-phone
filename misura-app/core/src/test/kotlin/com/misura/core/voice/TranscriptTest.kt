package com.misura.core.voice

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test

/** Codex review of Task 5: the caps hold on the rendered text, and the window never drops the line a request points at. */
class TranscriptTest {
    private fun body(c: String) = c.removePrefix(VoiceDesk.CONTEXT_HEAD).removeSuffix(")")

    @Test fun theBoundaryLineKeepsItsFittingTail() {
        val t = Transcript()
        t.said("o1", "A long idea " + "z".repeat(3_100) + " ENDS HERE"); t.talkedOver(listOf("o1")); t.owner("note it")
        val b = body(t.context("note it")!!)
        (b.length <= 3_000) shouldBe true
        b shouldStartWith "Misura: …"; b shouldContain "ENDS HERE [talked over]"; b shouldEndWith "\nOwner: note it"
    }
    @Test fun anOversizedLineIsCutToTheKeptCap() {
        val t = Transcript(); t.said("o1", "q".repeat(13_000))
        (t.chars <= Transcript.KEEP) shouldBe true
        body(t.context("x")!!) shouldStartWith "Misura: …"
    }
    @Test fun markingTalkedOverStaysWithinTheCap() {
        val t = Transcript(); repeat(120) { i -> t.said("o$i", "w".repeat(91)) } // 100 rendered + 1 newline each: 12,000 - 1
        t.talkedOver((0 until 120).map { "o$it" })
        (t.chars <= Transcript.KEEP) shouldBe true
    }
    @Test fun theOlderBudgetCountsItsNewlines() {
        val t = Transcript()
        repeat(60) { i -> t.said("m$i", "garden $i") } // short matching older lines: many fit, each with a newline
        repeat(40) { i -> t.said("f$i", "Sunny weather tomorrow, line $i, nothing more to add here at all, really.") }
        t.owner("garden")
        val b = body(t.context("garden")!!)
        val older = b.substringBefore("\n…\n") + "\n…\n"
        (older.length <= Transcript.OLDER) shouldBe true
        (b.length <= Transcript.OLDER + Transcript.RECENT) shouldBe true
    }
    /** Gemini: words of a cut turn that come late update that same line, still marked. */
    @Test fun theSameItemUpdatesItsLine() {
        val t = Transcript(); t.said("s-o0", "Old start"); t.talkedOver(listOf("s-o0")); t.said("s-o0", "Old start and ending."); t.owner("hm")
        body(t.context("hm")!!) shouldBe "Misura: Old start and ending. [talked over]\nOwner: hm"
    }
}
