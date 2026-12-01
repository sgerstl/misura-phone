package com.misura.core.agent

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class TurnNarratorTest {
    @Test fun saysEachTurnOnceAheadAndOnceWhenClose() {
        val n = TurnNarrator(soonMetres = 25)
        // First update: the coming turn, with its distance.
        n.next(1, "Turn right onto Station Road", 240) shouldBe "In 240 metres, turn right onto Station Road"
        // The same step again (about once a second): nothing new to say.
        n.next(1, "Turn right onto Station Road", 180) shouldBe null
        // Close to the turn: said once, without a distance.
        n.next(1, "Turn right onto Station Road", 20) shouldBe "Turn right onto Station Road"
        n.next(1, "Turn right onto Station Road", 8) shouldBe null
        // The next step starts already close: one line, no "in N metres".
        n.next(2, "Turn left onto Park Lane", 15) shouldBe "Turn left onto Park Lane"
        n.next(3, "Continue onto Main Street", 1340) shouldBe "In 1.3 kilometres, continue onto Main Street"
        // No distance known: the instruction as it is.
        n.next(4, "Your destination is on the left", null) shouldBe "Your destination is on the left"
        // A blank instruction is never spoken.
        n.next(5, "  ", 300) shouldBe null
    }

    @Test fun distancesAreRoundedTheWayPeopleSayThem() {
        spokenDistance(7) shouldBe "10 metres"
        spokenDistance(243) shouldBe "240 metres"
        spokenDistance(996) shouldBe "1 kilometre"
        spokenDistance(2049) shouldBe "2 kilometres"
        spokenDistance(1260) shouldBe "1.3 kilometres"
    }
}
