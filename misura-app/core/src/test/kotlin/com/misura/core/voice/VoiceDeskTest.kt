package com.misura.core.voice

import com.misura.core.agent.*
import io.kotest.matchers.shouldBe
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
        val desk = VoiceDesk(scope, { t -> asked += "start:$t"; sessions["s"] = Session("s", SessionStatus.THINKING, 0, 0); "s" },
            { id, t -> asked += "more:$t"; sessions[id] = sessions[id]!!.copy(status = SessionStatus.THINKING); CompletableDeferred<Unit>().also { jobs += it } },
            { sessions[it] }, { typed ?: asked.last().substringAfter(":") }, { c, t -> replies += c to t })
        fun heard(t: String, id: String = t, final: Boolean = true) = desk.on(VoiceEvent.Heard(id, t, final))
        fun call(id: String) = desk.on(VoiceEvent.HandOver(id))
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
        val desk = VoiceDesk(this, { error("no new session") }, { _, _ -> Job().also { it.complete() } }, { s }, { "quiet open late" }, { c, t -> replies += c to t },
            resume = "s", handedOver = listOf("coffee", "quiet"))
        desk.on(VoiceEvent.Heard("i", "open late", true)); desk.on(VoiceEvent.HandOver("c")); testScheduler.runCurrent()
        s = s.copy(status = SessionStatus.IDLE, say = Say.Answer("Place")); desk.settled(s); advanceUntilIdle()
        replies shouldBe listOf("c" to "Place")
        desk.close()
    }
    /** Codex re-check: a session deleted while its turn ran still answers the call; a store that throws answers FAILED. */
    @Test fun aSessionGoneOrAStoreFailingStillAnswersTheCall() = runTest {
        val replies = mutableListOf<Pair<String, String>>()
        var s: Session? = Session("s", SessionStatus.THINKING, 0, 0)
        val turn = Job()
        val desk = VoiceDesk(this, { "s" }, { _, _ -> turn }, { s }, { null }, { c, t -> replies += c to t }, resume = "s")
        desk.on(VoiceEvent.Heard("i", "more", true)); desk.on(VoiceEvent.HandOver("c")); testScheduler.runCurrent()
        s = null; turn.complete(); advanceUntilIdle()
        replies shouldBe listOf("c" to VoiceDesk.FAILED)
        desk.close()
        val failing = VoiceDesk(this, { "s" }, { _, _ -> Job() }, { error("store down") }, { null }, { c, t -> replies += c to t }, resume = "s")
        failing.on(VoiceEvent.Heard("j", "again", true)); failing.on(VoiceEvent.HandOver("d")); advanceUntilIdle()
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
        val desk = VoiceDesk(this, { error("store down") }, { _, _ -> Job() }, { null }, { null }, { _, t -> replies += t })
        desk.on(VoiceEvent.Heard("i", "x", true)); desk.on(VoiceEvent.HandOver("a")); advanceUntilIdle()
        replies shouldBe listOf(VoiceDesk.FAILED); desk.close()
    }
    /** Events arrive from a socket thread and run on a thread pool: their order must hold, or a tool call overtakes the words it is about. */
    @Test fun eventOrderHoldsOnManyThreads() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        repeat(200) {
            val asked = CompletableDeferred<String>()
            val desk = VoiceDesk(scope, { t -> asked.complete(t); "s" }, { _, _ -> Job() }, { null }, { null }, { _, _ -> }, holdMs = 10_000)
            repeat(20) { i -> desk.on(VoiceEvent.Heard("$i", "$i", true)) }; desk.on(VoiceEvent.HandOver("a"))
            kotlinx.coroutines.withTimeout(5_000) { asked.await() } shouldBe (0..19).joinToString(" ")
            desk.close()
        }
    }
    @Test fun cardsAreNeverReadOutAsDone() {
        val s = Session("s", SessionStatus.IDLE, 0, 0)
        VoiceDesk.spoken(s.copy(say = Say.Approve("t", "Friend", "app"))) shouldBe VoiceDesk.NEEDS_OK
        VoiceDesk.spoken(s.copy(say = Say.Question("Pay 40 euros?", listOf("Go ahead", "No"), gate = "g"))) shouldBe VoiceDesk.NEEDS_OK
        VoiceDesk.spoken(s.copy(say = Say.Question("Which one?", listOf("A", "B")))) shouldBe "Which one? Choices: A, B."
        VoiceDesk.spoken(s.copy(say = Say.Problem("Took too long."))) shouldBe "Took too long."
        VoiceDesk.spoken(s.copy(say = Say.Answer("Here."), places = Places(listOf("1", "2")))) shouldBe "Here."
        VoiceDesk.spoken(s.copy(places = Places(listOf("1", "2")))) shouldBe "Found 2 places."
        VoiceDesk.spoken(s) shouldBe "No result."
    }
}
