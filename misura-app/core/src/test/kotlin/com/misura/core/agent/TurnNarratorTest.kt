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

    @Test fun theStartSaysTheRoadAndTheFirstTurnWithoutACompassDirection() {
        // 2 Dec walk: the start was "Head southeast on …", then nothing for over a minute.
        val n = TurnNarrator(soonMetres = 25)
        n.next(1, "Head southeast on Main Street", 0, depart = true, road = "Main Street", after = NextStep(2, "Turn left onto Park Lane", 600)) shouldBe
            "Follow Main Street for 600 metres, then turn left onto Park Lane"
        n.next(1, "Head southeast on Main Street", 0, depart = true, road = "Main Street", after = NextStep(2, "Turn left onto Park Lane", 600)) shouldBe null
        // That turn becomes the next one a few metres on: its distance was just said, so only the call when close is left.
        n.next(2, "Turn left onto Park Lane", 590) shouldBe null
        n.next(2, "Turn left onto Park Lane", 300) shouldBe null
        n.next(2, "Turn left onto Park Lane", 20) shouldBe "Turn left onto Park Lane"
        n.next(3, "Turn right onto Elm Road", 400) shouldBe "In 400 metres, turn right onto Elm Road"
        // No road name: the first turn still comes with the start.
        TurnNarrator(25).next(1, "Head north", 0, depart = true, after = NextStep(2, "Turn right", 120)) shouldBe "In 120 metres, turn right"
        // Nothing known after the start: the road alone.
        TurnNarrator(25).next(1, "Head north on Main Street", 0, depart = true, road = "Main Street") shouldBe "Follow Main Street"
    }

    @Test fun aRerouteThatGoesOnTheSameWayIsNotSaidAgain() {
        // 2 Dec walk: a reroute seconds after the start cut the first line off and said it again.
        val n = TurnNarrator(soonMetres = 25)
        val first = NextStep(2, "Turn left onto Park Lane", 600)
        n.next(1, "Head south on Main Street", 0, depart = true, road = "Main Street", after = first) shouldBe "Follow Main Street for 600 metres, then turn left onto Park Lane"
        n.reroute()
        n.next(1, "Head south on Main Street", 0, depart = true, road = "Main Street", after = first.copy(metres = 590)) shouldBe null
        // A reroute that changes the way is said.
        n.reroute()
        n.next(1, "Head north on Main Street", 0, depart = true, road = "Main Street", after = NextStep(2, "Turn right onto Elm Road", 300)) shouldBe
            "Follow Main Street for 300 metres, then turn right onto Elm Road"
        // Codex review: the same turn, now close after a reroute, is still said.
        val m = TurnNarrator(soonMetres = 25)
        m.next(2, "Turn left onto Park Lane", 500) shouldBe "In 500 metres, turn left onto Park Lane"
        m.reroute()
        m.next(2, "Turn left onto Park Lane", 10) shouldBe "Turn left onto Park Lane"
        // Codex re-check: a line dropped before it played is said by the new route even if it is the same.
        val k = TurnNarrator(soonMetres = 25)
        k.next(1, "Head south on Main Street", 0, depart = true, road = "Main Street", after = first) shouldBe "Follow Main Street for 600 metres, then turn left onto Park Lane"
        k.reroute(lastUnheard = true)
        k.next(1, "Head south on Main Street", 0, depart = true, road = "Main Street", after = first) shouldBe "Follow Main Street for 600 metres, then turn left onto Park Lane"
        // A step number reused by the new route is still news.
        n.reroute()
        n.next(2, "Turn left onto Oak Street", 200) shouldBe "In 200 metres, turn left onto Oak Street"
    }

    @Test fun distancesAreRoundedTheWayPeopleSayThem() {
        spokenDistance(7) shouldBe "10 metres"
        spokenDistance(243) shouldBe "240 metres"
        spokenDistance(996) shouldBe "1 kilometre"
        spokenDistance(2049) shouldBe "2 kilometres"
        spokenDistance(1260) shouldBe "1.3 kilometres"
    }
}
