package com.misura.core.voice

import com.misura.core.agent.*
import com.misura.core.task.TaskState
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/** A spoken ok sends a waiting message only after Misura read it out in full, and any speech in the next 10 s stops it. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceOkTest {
    private val item = Readback.Item("t1", "d1", "Anna", "Chat", "See you at 7.30")

    private class Rig(val scope: TestScope, val item: Readback.Item) {
        val asked = mutableListOf<String>(); val replies = mutableListOf<Pair<String, String>>()
        val sent = mutableListOf<Readback>()
        /** Set: the send waits here before its claim (a slow queue), so the test can speak meanwhile. */
        var slow: CompletableDeferred<Unit>? = null
        /** Set: the send waits here after its claim (going out), so a new request can come meanwhile. */
        var going: CompletableDeferred<Unit>? = null
        val sessions = mutableMapOf<String, Session>()
        val sends = object : VoiceSends {
            override suspend fun readback(s: Session) = (s.say as? Say.Approve)?.let { Readback(s.id, s.revision, it.taskId, listOf(item)) }
            override suspend fun send(r: Readback, claim: () -> Boolean): String {
                slow?.await()
                if (!claim()) return VOICE_STOPPED
                going?.await()
                sent += r; return "Sent to Anna."
            }
        }
        val desk = VoiceDesk(scope, { t, _ -> asked += "start:$t"; sessions["s"] = Session("s", SessionStatus.THINKING, 0, 0); "s" },
            { id, t, _ -> asked += "more:$t"; sessions[id] = sessions[id]!!.copy(status = SessionStatus.THINKING); CompletableDeferred<Unit>().also { it.complete(Unit) } },
            { sessions[it] }, { asked.last().substringAfter(":") }, { c, t -> replies += c to t },
            waitingForApproval = { true }, sends = sends)
        fun heard(t: String, id: String = t, final: Boolean = true) = desk.on(VoiceEvent.Heard(id, t, final))
        fun call(id: String) = desk.on(VoiceEvent.HandOver(id))
        fun step() = scope.testScheduler.runCurrent()
        /** The owner asked for a message; the card waits; Misura's answer is the readback. */
        fun drafted() {
            heard("message anna"); call("a"); step()
            val s = sessions["s"]!!.copy(status = SessionStatus.IDLE, say = Say.Approve("t1", "Anna", "Chat")); sessions["s"] = s; desk.settled(s); step()
        }
        fun readOut(text: String = "Message to Anna on Chat: \"See you at 7.30\". Say send, and it goes in ten seconds. Say stop to keep it.") {
            desk.on(VoiceEvent.Said("v1", text)); step()
        }
        // OpenAI's order: speech starts, stops, then the transcription of that item completes; the tool call comes with or after it.
        fun ok(words: String = "Send it.") { desk.on(VoiceEvent.SpeechStarted); desk.on(VoiceEvent.SpeechStopped); heard(words, "ok"); call("b"); step() }
    }
    private fun rig(block: suspend Rig.() -> Unit) = runTest { val r = Rig(this, item); r.block(); r.desk.close() }

    @Test fun theCardIsReadOutWithWhoWhereAndTheExactWords() = rig {
        drafted()
        replies.single().second shouldContain "Message to Anna on Chat: \"See you at 7.30\"."
        replies.single().second shouldContain "Say send, and it goes in ten seconds. Say stop to keep it."
    }

    @Test fun okAfterTheWholeReadbackSendsAfterTenSeconds() = rig {
        drafted(); readOut(); ok()
        desk.busy shouldBe true
        scope.advanceTimeBy(9_900); sent shouldBe emptyList()
        scope.advanceTimeBy(200); step()
        sent.single().items shouldBe listOf(item)
        replies.last() shouldBe ("b" to "Sent to Anna.")
        asked shouldBe listOf("start:message anna") // the ok never reached the Agent
    }

    @Test fun stopDuringTheCountdownKeepsIt() = rig {
        drafted(); readOut(); ok(); scope.advanceTimeBy(4_000)
        desk.on(VoiceEvent.SpeechStarted); heard("stop", "stop"); call("c"); step()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList()
        replies.last() shouldBe ("c" to VOICE_STOPPED)
    }

    @Test fun otherWordsDuringTheCountdownStopItAndGoToTheAgent() = rig {
        drafted(); readOut(); ok(); scope.advanceTimeBy(4_000)
        desk.on(VoiceEvent.SpeechStarted); heard("make it eight", "edit"); call("c"); step()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList()
        asked.last() shouldBe "more:make it eight"
    }

    @Test fun aReworkedReadbackIsNotArmed() = rig {
        drafted(); readOut("Message to Anna on Chat: see you at 7. Say send."); ok()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList(); asked.last() shouldBe "more:Send it."
    }

    @Test fun theReadbackMustBeSaidAsOnePieceOfWholeWords() {
        val one = Readback("s", 0, "t1", listOf(item))
        one.saidIn("Message to Anna on Chat: See you at 730.") shouldBe false
        one.saidIn("Message to Anna on Chat: \"See you at 7.30.\" Say send.") shouldBe true
        Readback("s", 0, "t1", listOf(item.copy(name = "Ann"))).saidIn("Message to Anna on Chat: See you at 7.30.") shouldBe false
        Readback("s", 0, "t1", listOf(item.copy(content = "10"))).saidIn("Message to Anna on Chat: 100.") shouldBe false
        Readback("s", 0, "t1", listOf(item.copy(content = "-10"))).saidIn("Message to Anna on Chat: 10.") shouldBe false
        val two = Readback("s", 0, "t1", listOf(item.copy(content = "yes"), Readback.Item("t2", "d2", "Ben", "Chat", "no")))
        two.saidIn("Messages on Chat. To Anna: \"yes\". To Ben: \"no\".") shouldBe true
        two.saidIn("Messages on Chat. To Anna: \"no\". To Ben: \"yes\".") shouldBe false // bodies swapped
    }

    @Test fun aLateOkWhileTheOwnerAlreadySaysMoreIsNotOne() = rig {
        drafted(); readOut()
        desk.on(VoiceEvent.SpeechStarted); desk.on(VoiceEvent.SpeechStopped); desk.on(VoiceEvent.SpeechStarted) // already saying more
        heard("send it", "ok"); call("b"); step()
        heard("to Ben instead", "more"); desk.on(VoiceEvent.SpeechStopped); step()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList()
    }

    @Test fun anOkWhoseFinalComesDuringALongSecondUtteranceIsNotOne() = rig {
        drafted(); readOut()
        desk.on(VoiceEvent.SpeechStarted); desk.on(VoiceEvent.SpeechStopped); desk.on(VoiceEvent.SpeechStarted) // the ok, then talking on
        scope.advanceTimeBy(31_000); step() // the 30 s cap clears "talking"; the second utterance has not stopped
        heard("send it", "ok"); call("b"); step()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList()
    }

    @Test fun closingAfterTheCountdownButBeforeTheClaimSendsNothing() = rig {
        slow = CompletableDeferred()
        drafted(); readOut(); ok(); scope.advanceTimeBy(10_100); step()
        desk.close(); slow!!.complete(Unit); scope.advanceTimeBy(5_000); step()
        sent shouldBe emptyList()
    }

    @Test fun laterWordsWithoutANewStartStillStopTheCountdown() = rig {
        drafted(); readOut(); ok(); scope.advanceTimeBy(3_000)
        heard("and tell her hi", "late"); call("c"); step()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList(); asked.last() shouldBe "more:and tell her hi"
    }

    @Test fun aReadbackCutBeforeItsTranscriptCameIsNotArmed() = rig {
        drafted(); desk.talkedOver(listOf("v1")); step(); readOut(); ok()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList()
    }

    @Test fun speakingAfterTheCountdownButBeforeTheClaimStillStopsIt() = rig {
        slow = CompletableDeferred()
        drafted(); readOut(); ok(); scope.advanceTimeBy(10_100); step()
        desk.on(VoiceEvent.SpeechStarted); desk.on(VoiceEvent.SpeechStopped); heard("stop", "stop"); call("c"); step()
        slow!!.complete(Unit); scope.advanceTimeBy(5_000); step()
        sent shouldBe emptyList(); replies.last() shouldBe ("c" to VOICE_STOPPED)
    }

    @Test fun theOutcomeNeverAnswersANewerRequestAsItsOwn() = rig {
        going = CompletableDeferred()
        drafted(); readOut(); ok(); scope.advanceTimeBy(10_100); step() // claimed, going out
        desk.on(VoiceEvent.SpeechStarted); desk.on(VoiceEvent.SpeechStopped); heard("what time is it", "q"); call("c"); step()
        val s = sessions["s"]!!.copy(status = SessionStatus.IDLE, say = Say.Answer("Noon.")); sessions["s"] = s; desk.settled(s); step()
        replies.none { it.first == "c" } shouldBe true // not answered while the send runs
        going!!.complete(Unit); scope.advanceTimeBy(6_000); step() // answers wait for the owner to settle (5 s)
        replies.last() shouldBe ("c" to "Sent to Anna. Noon.")
        sent.size shouldBe 1
    }

    @Test fun aTalkedOverReadbackIsNotArmed() = rig {
        drafted(); readOut(); desk.talkedOver(listOf("v1")); step(); ok()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList(); asked.last() shouldBe "more:Send it."
    }

    @Test fun halfAnOkNeverGoesOverOrSends() = rig {
        drafted(); readOut()
        desk.on(VoiceEvent.SpeechStarted); heard("send", "i", final = false); call("b"); step()
        scope.advanceTimeBy(7_000); step()
        asked shouldBe listOf("start:message anna")
        heard("send it tomorrow at nine", "i"); step()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList(); asked.last() shouldBe "more:send it tomorrow at nine"
    }

    @Test fun theProviderCancellingTheCallStopsTheCountdown() = rig {
        drafted(); readOut(); ok(); desk.on(VoiceEvent.Cancelled(listOf("b"))); step()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList(); replies.none { it.first == "b" } shouldBe true
    }

    @Test fun closingStopsTheCountdown() = rig {
        drafted(); readOut(); ok(); desk.close()
        scope.advanceTimeBy(20_000); step()
        sent shouldBe emptyList()
    }

    @Test fun onlyAWholeOkCounts() {
        listOf("ok", "Okay.", "Send it!", "send them").all { isVoiceOk(it) } shouldBe true
        listOf("yes", "go", "send it to Ben", "ok but later", "okay so").none { isVoiceOk(it) } shouldBe true
        listOf("Stop!", "don't send it", "cancel").all { isVoiceStop(it) } shouldBe true
    }

    @Test fun anUncertainSendIsNeverSentOrNotSent() {
        sentLine(listOf("Anna" to TaskState.DONE)) shouldBe "Sent to Anna."
        sentLine(listOf("Anna" to TaskState.OUTCOME_UNKNOWN)) shouldContain "can't tell"
        sentLine(listOf("Anna" to TaskState.DONE, "Ben" to null)) shouldBe "Sent to Anna. The message to Ben changed meanwhile, so it was not sent."
    }
}
