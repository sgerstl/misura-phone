package com.misura.core.voice

import com.misura.core.agent.*
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceDeskTest {
    private class Rig(val scope: TestScope) {
        val asked = mutableListOf<String>(); val replies = mutableListOf<Pair<String, String>>()
        val jobs = mutableListOf<CompletableDeferred<Unit>>()
        val sessions = mutableMapOf<String, Session>(); var typed: String? = null
        /** The background each hand-over carried (the voice transcript), in order. */
        val ctx = mutableListOf<String?>()
        val desk = VoiceDesk(scope, { t, c -> asked += "start:$t"; ctx += c; sessions["s"] = Session("s", SessionStatus.THINKING, 0, 0); "s" },
            { id, t, c -> asked += "more:$t"; ctx += c; sessions[id] = sessions[id]!!.copy(status = SessionStatus.THINKING); CompletableDeferred<Unit>().also { jobs += it } },
            { sessions[it] }, { typed ?: asked.last().substringAfter(":") }, { c, t -> replies += c to untag(t) })
        fun heard(t: String, id: String = t, final: Boolean = true) = desk.on(VoiceEvent.Heard(id, t, final))
        /** Most cases here go on with the same request (corrections), thread 1; [thread] = null is a new request, its own thread. */
        fun call(id: String, thread: Int? = 1) = desk.on(VoiceEvent.HandOver(id, thread))
        fun settle(line: String, id: String = "s") { val s = (sessions[id] ?: Session(id, SessionStatus.IDLE, 0, 0)).copy(status = SessionStatus.IDLE, say = Say.Answer(line)); if (id == "s") sessions[id] = s; desk.settled(s) }
        fun go() = scope.advanceUntilIdle()
        fun step() = scope.testScheduler.runCurrent()
    }
    private fun rig(block: suspend Rig.() -> Unit) = runTest { val r = Rig(this); r.block(); r.jobs.forEach { it.complete(Unit) }; r.desk.close() }

    @Test fun wordsSinceTheLastHandOverGoOverOnce() = rig {
        heard("find coffee"); heard("near the canal"); call("a"); step(); settle("Cafe A"); step()
        heard("and tea"); call("b"); step()
        asked shouldBe listOf("start:find coffee near the canal", "more:and tea")
    }
    @Test fun aHandOverBeforeTheTranscriptWaitsForIt() = rig {
        call("a"); step(); asked shouldBe emptyList()
        heard("play jazz"); step(); asked shouldBe listOf("start:play jazz")
        go(); asked.size shouldBe 1
    }
    /** Pieces without a final (Gemini): what was heard goes over once the wait is up. */
    @Test fun unfinishedPiecesGoOverWhenTheWaitIsUp() = rig {
        heard("play ", "i", final = false); heard("jazz", "i", final = false); call("a"); step(); asked shouldBe emptyList()
        scope.advanceTimeBy(3_001); asked shouldBe listOf("start:play jazz")
    }
    @Test fun noWordsStartsNothing() = rig {
        call("a"); go(); asked shouldBe emptyList(); replies shouldBe listOf("a" to VoiceDesk.NO_WORDS)
    }
    @Test fun theResultIsSpokenOnce() = rig {
        heard("x"); call("a"); step(); settle("Done."); settle("Done."); go()
        replies shouldBe listOf("a" to "Done.")
    }
    @Test fun anotherSessionsResultIsNotSpoken() = rig {
        heard("x"); call("a"); step(); settle("Other", id = "other"); go(); replies shouldBe emptyList()
    }
    /** Review focus 2: the first turn settles while the correction is still queued; its result must not answer the correction. */
    @Test fun anOlderTurnsResultNeverAnswersANewerRequest() = rig {
        heard("coffee"); call("a"); step(); heard("no, tea"); call("b"); step()
        settle("Coffee place"); step(); replies shouldBe listOf("a" to VoiceDesk.MERGED)
        settle("Tea place"); jobs.single().complete(Unit); go()
        replies shouldBe listOf("a" to VoiceDesk.MERGED, "b" to "Tea place")
    }
    /** A running step took the correction: its job ends at once, the session is still working, the settle speaks. */
    @Test fun wordsARunningStepTookAreAnsweredWhenItSettles() = rig {
        heard("coffee"); call("a"); step(); heard("quiet one"); call("b"); step(); jobs.single().complete(Unit); step()
        replies shouldBe listOf("a" to VoiceDesk.MERGED)
        settle("Quiet place"); go(); replies.last() shouldBe ("b" to "Quiet place")
    }
    /** The voice's own end is not the owner's silence (Codex audit), and the owner's silence is not yet "nothing new was asked" (Codex review). */
    @Test fun aResultWaitsUntilTheOwnersWordsAreDealtWith() = rig {
        heard("x"); call("a"); step(); desk.on(VoiceEvent.SpeechStarted); settle("Done."); step(); replies shouldBe emptyList()
        desk.on(VoiceEvent.SpeechDone); step(); replies shouldBe emptyList()
        desk.on(VoiceEvent.SpeechStopped); step(); replies shouldBe emptyList()
        desk.on(VoiceEvent.SpeechDone); step(); replies shouldBe listOf("a" to "Done.")
    }
    @Test fun aResultIsNotHeldForeverByALostEvent() = rig {
        heard("x"); call("a"); step(); desk.on(VoiceEvent.SpeechStarted); desk.on(VoiceEvent.SpeechStopped); settle("Done."); go(); replies shouldBe listOf("a" to "Done.")
        heard("y"); call("b"); step(); desk.on(VoiceEvent.SpeechStarted); settle("More."); jobs.single().complete(Unit); go(); replies.last() shouldBe ("b" to "More.")
    }
    /** Codex review: the work ended while the owner was correcting it. */
    @Test fun aCorrectionSpokenWhileTheResultArrivedReplacesIt() = rig {
        heard("coffee"); call("a"); step(); desk.on(VoiceEvent.SpeechStarted); settle("Coffee place"); desk.on(VoiceEvent.SpeechStopped); step()
        heard("no, tea"); call("b"); desk.on(VoiceEvent.SpeechDone); step(); replies shouldBe listOf("a" to VoiceDesk.MERGED)
        settle("Tea place"); jobs.single().complete(Unit); go(); replies.last() shouldBe ("b" to "Tea place")
    }
    @Test fun everyItemHasToBeCompleteBeforeItGoesOver() = rig {
        heard("", "1", final = false); heard("", "2", final = false); call("a"); heard("play", "1"); step(); asked shouldBe emptyList()
        heard("jazz", "2"); step(); asked shouldBe listOf("start:play jazz")
    }
    /** Codex review: pieces went over when the wait was up; the complete item that came later must not repeat them. */
    @Test fun wordsThatWentOverAreNotSentAgain() = rig {
        heard("play jazz", "i", final = false); call("a"); scope.advanceTimeBy(3_001); heard("play jazz now", "i"); step(); heard("tea", "j"); call("b"); step()
        asked shouldBe listOf("start:play jazz", "more:now tea")
    }
    /** Codex re-check: a number cut in two must not become another number; the whole sentence comes again instead. */
    @Test fun aWordCutInTwoComesAgainWhole() = rig {
        heard("set a timer for 1", "i", final = false); call("a"); scope.advanceTimeBy(3_001); heard("set a timer for 10 minutes", "i"); call("b"); step()
        asked shouldBe listOf("start:set a timer for 1", "more:set a timer for 10 minutes")
    }
    /** Codex second re-check: a decimal cut at its point comes again whole too. */
    @Test fun aDecimalCutAtItsPointComesAgainWhole() = rig {
        heard("set a timer for 1", "i", final = false); call("a"); scope.advanceTimeBy(3_001); heard("set a timer for 1.5 minutes", "i"); call("b"); step()
        asked shouldBe listOf("start:set a timer for 1", "more:set a timer for 1.5 minutes")
    }
    /** Codex second re-check: Home went on while a finished result waited for the owner's silence; that result is no longer this call's. */
    @Test fun aHeldResultIsCheckedAgainBeforeItIsSpoken() = rig {
        heard("coffee"); call("a"); step(); desk.on(VoiceEvent.SpeechStarted); settle("Cafe A"); step()
        typed = "and Anna's letter"; sessions["s"] = sessions["s"]!!.copy(status = SessionStatus.THINKING)
        desk.on(VoiceEvent.SpeechStopped); step(); desk.on(VoiceEvent.SpeechDone); go(); replies shouldBe emptyList()
        settle("Private answer"); go(); replies shouldBe listOf("a" to VoiceDesk.TAKEN_OVER)
    }
    /** Codex re-check: typed words that happen to end like the spoken ones are still the phone's. */
    @Test fun typedWordsEndingLikeTheSpokenOnesAreStillTyped() = rig {
        heard("coffee"); call("a"); step(); typed = "compare coffee"; settle("Private answer"); go(); replies shouldBe listOf("a" to VoiceDesk.TAKEN_OVER)
    }
    /** Two corrections one running step took are stored as one line. */
    @Test fun correctionsAStepTookTogetherAreOurs() = rig {
        heard("coffee"); call("a"); step(); heard("quiet"); call("b"); step(); heard("open late"); call("c"); step(); typed = "quiet open late"
        jobs.forEach { it.complete(Unit) }; settle("Place"); go(); replies.last() shouldBe ("c" to "Place")
    }
    /** Codex review (2 Dec): a click carried on a session whose step took "quiet" from the last conversation; "quiet open late" is still ours. */
    @Test fun aCarriedOnSessionKeepsWhatTheLastConversationHandedOver() = runTest {
        val replies = mutableListOf<Pair<String, String>>()
        var s = Session("s", SessionStatus.THINKING, 0, 0)
        val desk = VoiceDesk(this, { _, _ -> error("no new session") }, { _, _, _ -> Job().also { it.complete() } }, { s }, { "quiet open late" }, { c, t -> replies += c to untag(t) },
            resume = "s", handedOver = listOf("coffee", "quiet"))
        desk.on(VoiceEvent.Heard("i", "open late", true)); desk.on(VoiceEvent.HandOver("c", 1)); testScheduler.runCurrent()
        s = s.copy(status = SessionStatus.IDLE, say = Say.Answer("Place")); desk.settled(s); advanceUntilIdle()
        replies shouldBe listOf("c" to "Place")
        desk.close()
    }
    /** Codex re-check: a session deleted while its turn ran still answers the call; a store that throws answers FAILED. */
    @Test fun aSessionGoneOrAStoreFailingStillAnswersTheCall() = runTest {
        val replies = mutableListOf<Pair<String, String>>()
        var s: Session? = Session("s", SessionStatus.THINKING, 0, 0)
        val turn = Job()
        val desk = VoiceDesk(this, { _, _ -> "s" }, { _, _, _ -> turn }, { s }, { null }, { c, t -> replies += c to untag(t) }, resume = "s")
        desk.on(VoiceEvent.Heard("i", "more", true)); desk.on(VoiceEvent.HandOver("c", 1)); testScheduler.runCurrent()
        s = null; turn.complete(); advanceUntilIdle()
        replies shouldBe listOf("c" to VoiceDesk.FAILED)
        desk.close()
        val failing = VoiceDesk(this, { _, _ -> "s" }, { _, _, _ -> Job() }, { error("store down") }, { null }, { c, t -> replies += c to untag(t) }, resume = "s")
        failing.on(VoiceEvent.Heard("j", "again", true)); failing.on(VoiceEvent.HandOver("d", 1)); advanceUntilIdle()
        replies.last() shouldBe ("d" to VoiceDesk.FAILED)
        failing.close()
    }
    /** Codex review: Home went on in the same session; its answer must not be spoken as this call's. */
    @Test fun anAnswerToWordsTypedOnThePhoneIsNotSpoken() = rig {
        heard("coffee"); call("a"); step(); typed = "and what about Anna's letter"; settle("Private answer"); go()
        replies shouldBe listOf("a" to VoiceDesk.TAKEN_OVER)
    }
    /** Held while talking, then a newer request came: the old result is dropped, not spoken for the new call. */
    @Test fun aHeldResultIsDroppedByANewerRequest() = rig {
        heard("x"); call("a"); step(); desk.on(VoiceEvent.SpeechStarted); settle("Old"); step()
        desk.on(VoiceEvent.SpeechStopped.let { VoiceEvent.Heard("n", "new", true) }); call("b"); step()
        desk.on(VoiceEvent.SpeechStopped); step(); replies shouldBe listOf("a" to VoiceDesk.MERGED)
        settle("New"); jobs.single().complete(Unit); go(); replies.last() shouldBe ("b" to "New")
    }
    @Test fun aCancelledCallGetsNoReplyAndTheWorkGoesOn() = rig {
        heard("x"); call("a"); step(); desk.on(VoiceEvent.Cancelled(listOf("a"))); settle("Done."); go()
        replies shouldBe emptyList(); asked shouldBe listOf("start:x")
        heard("y"); call("b"); step(); asked.last() shouldBe "more:y"
    }
    /** Cancelled while it still waited for words: the words stay for the next hand-over. */
    @Test fun aCancelledWaitingCallHandsNothingOver() = rig {
        call("a"); step(); desk.on(VoiceEvent.Cancelled(listOf("a"))); heard("x"); go(); asked shouldBe emptyList()
        call("b"); step(); asked shouldBe listOf("start:x")
    }
    @Test fun closingSaysNothingMore() = rig {
        heard("x"); call("a"); step(); desk.close(); settle("Done."); go(); replies shouldBe emptyList()
    }
    @Test fun aFailedHandOverSaysSo() = runTest {
        val replies = mutableListOf<String>()
        val desk = VoiceDesk(this, { _, _ -> error("store down") }, { _, _, _ -> Job() }, { null }, { null }, { _, t -> replies += t })
        desk.on(VoiceEvent.Heard("i", "x", true)); desk.on(VoiceEvent.HandOver("a")); advanceUntilIdle()
        replies shouldBe listOf(VoiceDesk.FAILED); desk.close()
    }
    /** Events arrive from a socket thread and run on a thread pool: their order must hold, or a tool call overtakes the words it is about. */
    @Test fun eventOrderHoldsOnManyThreads() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        repeat(200) {
            val asked = CompletableDeferred<String>()
            val desk = VoiceDesk(scope, { t, _ -> asked.complete(t); "s" }, { _, _, _ -> Job() }, { null }, { null }, { _, _ -> }, holdMs = 10_000)
            repeat(20) { i -> desk.on(VoiceEvent.Heard("$i", "$i", true)) }; desk.on(VoiceEvent.HandOver("a"))
            kotlinx.coroutines.withTimeout(5_000) { asked.await() } shouldBe (0..19).joinToString(" ")
            desk.close()
        }
    }
    /** Task 5: the voice's own spoken words join the conversation the Agent is shown, beside the owner's (never as the owner's words). */
    @Test fun saidLinesJoinTranscript() = rig {
        desk.on(VoiceEvent.Said("o1", "A rooftop garden could work.")); heard("make a note of that idea"); call("a"); step()
        asked shouldBe listOf("start:make a note of that idea")
        val c = ctx.single()!!
        c.startsWith(VoiceDesk.CONTEXT_HEAD) shouldBe true
        c.endsWith(")") shouldBe true
        c shouldContain "Misura: A rooftop garden could work.\nOwner: make a note of that idea"
    }
    /** Generated is not heard (Astra): a line the owner talked over says so, whichever comes first, the line or the cut. */
    @Test fun talkedOverLineIsMarked() = rig {
        desk.on(VoiceEvent.Said("o1", "First idea.")); desk.talkedOver(listOf("o1"))
        desk.talkedOver(listOf("o2")); desk.on(VoiceEvent.Said("o2", "Second idea."))
        desk.on(VoiceEvent.Said("o3", "Third idea.")); heard("note it"); call("a"); step()
        ctx.single()!! shouldContain "Misura: First idea. [talked over]\nMisura: Second idea. [talked over]\nMisura: Third idea.\nOwner: note it"
    }
    /** Only final owner items: an unsettled sentence never becomes a note source. */
    @Test fun openOwnerItemNeverInTranscript() = rig {
        heard("first"); heard("half said", "i2", final = false); call("a"); scope.advanceTimeBy(3_001)
        asked shouldBe listOf("start:first half said")
        ctx.single()!!.let { it shouldContain "Owner: first"; it shouldNotContain "half said" }
    }
    @Test fun handOverPassesTranscriptContext() = rig {
        desk.on(VoiceEvent.Said("o1", "Try the quiet cafe.")); heard("find coffee"); call("a"); step(); settle("Cafe A"); step()
        desk.on(VoiceEvent.Said("o2", "Cafe A is open.")); heard("and tea"); call("b"); step()
        asked shouldBe listOf("start:find coffee", "more:and tea")
        ctx[1]!! shouldContain "Misura: Try the quiet cafe.\nOwner: find coffee\nMisura: Cafe A is open.\nOwner: and tea"
    }
    /** The last 3,000 characters go as they are; older lines only when they match what was just said, up to 1,000 characters. */
    @Test fun olderLinesRankedIn() = rig {
        desk.on(VoiceEvent.Said("old", "The rooftop garden needs drip irrigation."))
        desk.on(VoiceEvent.Said("old2", "Parking is free on Sundays."))
        repeat(50) { desk.on(VoiceEvent.Said("f$it", "Sunny weather tomorrow, line $it, nothing more to add here at all.")) }
        heard("what about the rooftop garden"); call("a"); step()
        val c = ctx.single()!!
        c shouldContain "Misura: The rooftop garden needs drip irrigation."
        c shouldNotContain "Parking is free"
        c shouldNotContain "line 0,"
        c shouldContain "line 49,"
        (c.indexOf("drip irrigation") < c.indexOf("line 49,")) shouldBe true // older lines first, in the order said
    }
    @Test fun transcriptCappedAt3000() = rig {
        repeat(100) { i -> desk.on(VoiceEvent.Said("o$i", "Line $i " + "x".repeat(90))) }
        heard("go on"); call("a"); step()
        val c = ctx.single()!!
        (c.length <= VoiceDesk.CONTEXT_HEAD.length + 3_000 + 1) shouldBe true
        c shouldContain "Owner: go on"; c shouldNotContain "Line 0 "
        // What is kept for later is bounded too: 12,000 characters.
        val t = Transcript(); repeat(200) { i -> t.said("o$i", "y".repeat(100)) }
        (t.chars <= 12_000) shouldBe true
    }
    @Test fun cardsAreNeverReadOutAsDone() {
        val s = Session("s", SessionStatus.IDLE, 0, 0)
        VoiceDesk.spoken(s.copy(say = Say.Approve("t", "Friend", "app")), draftWaits = true) shouldBe VoiceDesk.NEEDS_OK
        VoiceDesk.spoken(s.copy(say = Say.Approve("t", "Friend", "app"))) shouldBe "Check the message status on the phone."
        VoiceDesk.spoken(s.copy(say = Say.Question("Pay 40 euros?", listOf("Go ahead", "No"), gate = "g"))) shouldBe VoiceDesk.NEEDS_OK
        VoiceDesk.spoken(s.copy(say = Say.Question("Which one?", listOf("A", "B")))) shouldBe "Which one? Choices: A, B."
        VoiceDesk.spoken(s.copy(say = Say.Problem("Took too long."))) shouldBe "Took too long."
        VoiceDesk.spoken(s.copy(say = Say.Answer("Here."), places = Places(listOf("1", "2")))) shouldBe "Here."
        VoiceDesk.spoken(s.copy(places = Places(listOf("1", "2")))) shouldBe "Found 2 places."
        VoiceDesk.spoken(s) shouldBe "No result."
    }
}

/** The thread number every result starts with; the cases here are about what is said, the tag has its own cases. */
internal fun untag(t: String) = t.replace(Regex("^\\[thread \\d+\\] "), "")
