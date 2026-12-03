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
}
