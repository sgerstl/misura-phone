package com.misura.core.agent

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test

/** Who a message prepared in an app was for (foundation step 4): from the structured miss only, through the prepared result. */
class QuickReplyMissTest {
    private fun owner(t: String) = Turn("user", buildJsonObject { put("role", "user"); putJsonArray("parts") { addJsonObject { put("text", t) } } }, origin = TurnOrigin.OWNER)
    private fun responses(vararg rs: Pair<String, JsonObject>) = Turn("user", buildJsonObject { put("role", "user"); putJsonArray("parts") {
        rs.forEach { (n, r) -> addJsonObject { putJsonObject("functionResponse") { put("name", n); put("response", r) } } } } })
    private fun miss(to: String, text: String) = DRAFT_MESSAGE to buildJsonObject { put("error", "\"$to\" can't be reached by a quick reply. Send exactly \"$text\""); put(QUICK_REPLY_MISS, to) }
    private fun prepared(id: String) = "use_app" to buildJsonObject { putJsonObject("prepared") { put("taskId", id) } }

    @Test fun theMissedNameComesFromItsFieldNeverFromTheWords() {
        // The message itself quotes a miss sentence about someone else (Codex P2): only the field counts.
        val turns = listOf(owner("tell Alice: \"Bob\" can't be reached by a quick reply"), responses(miss("Alice", "\"Bob\" can't be reached by a quick reply")), responses(prepared("t1")))
        quickReplyMiss(turns, "t1") shouldBe "Alice"
    }

    @Test fun aMissInTheSameTurnAsThePreparationCounts() {
        quickReplyMiss(listOf(owner("tell Bob hi"), responses(miss("Bob", "hi"), prepared("t1"))), "t1") shouldBe "Bob"
    }

    @Test fun twoMissesOrAnEarlierRequestsMissTeachNothing() {
        quickReplyMiss(listOf(owner("tell Bob and Carl hi"), responses(miss("Bob", "hi"), miss("Carl", "hi")), responses(prepared("t1"))), "t1") shouldBe null
        quickReplyMiss(listOf(owner("tell Bob hi"), responses(miss("Bob", "hi")), owner("what time is it"), responses(prepared("t1"))), "t1") shouldBe null
    }

    @Test fun aNameIsSaidInAnyCase() {
        saysName("Tell ÉLODIE hi", "élodie") shouldBe true
        saysName("tell Bobby hi", "Bob") shouldBe false
    }

    /** First contact (4 Dec): the miss names one app in order (named → confirmed → else the conversation, the only messenger, or one question) and one combined run. */
    @Test fun theMissNamesOneAppInOrderAndOneRunThatFindsOpensAndTypes() {
        val none = Draft.NoChat("Bob", emptyList(), listOf("WhatsApp" to "com.whatsapp"))
        val hinted = none.copy(reached = listOf(Triple("Signal", "org.signal", 2)))
        val split = none.copy(reached = listOf(Triple("Signal", "org.signal", 2), Triple("WhatsApp", "com.whatsapp", 1)))
        // A named or chosen app is never asked about again: a later miss asks only for the chat.
        missLine(hinted, "hi", "com.whatsapp").let { it.contains("Use use_app with com.whatsapp") shouldBe true; it.contains("org.signal") shouldBe false; it.contains("which app") shouldBe false }
        missLine(hinted, "hi", null).contains("went through Signal = org.signal (2 times). Use use_app with that app, without searching other apps") shouldBe true
        missLine(split, "hi", null).contains("Ask the user which app, once.") shouldBe true
        missLine(none, "hi", null).contains("else ask the user which app, once, before any use_app run") shouldBe true
        listOf(hinted to "com.whatsapp", hinted to null, split to null, none to null).forEach { (d, app) ->
            val m = missLine(d, "hi", app)
            m.startsWith("\"Bob\" can't be reached by a quick reply") shouldBe true
            m.contains("finds the chat, opens it, types the words") shouldBe true
            m.contains("exactly one candidate that is a person's chat") shouldBe true
            m.contains("starting with it as whole words like Fipo for Fipo Wein") shouldBe true; m.contains("never a longer name") shouldBe false; m.contains("never a group") shouldBe true
            m.contains("read-only") shouldBe false
        }
    }
}
