package com.misura.phone.hands

import io.kotest.matchers.shouldBe
import org.junit.Test

class CardWordsTest {
    @Test fun `text and label that differ only in case read as one word`() {
        cardWords("DELETE / Delete") shouldBe "Delete"
        cardWords("Send / Send message") shouldBe "Send / Send message"
        cardWords("Submit") shouldBe "Submit"
    }

    @Test fun `the words beside a button say which one`() {
        besideWords("00h 00m 00s") shouldBe "00h 00m 00s"
        besideWords("Item A\n08:30\nmore") shouldBe "Item A · 08:30"
        besideWords("") shouldBe ""
        besideWords("x".repeat(40)) shouldBe "x".repeat(29) + "…"
    }
}
