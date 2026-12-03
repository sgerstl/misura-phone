package com.misura.phone.voice.live

import io.kotest.matchers.shouldBe
import org.junit.Test

/** Codex audit P1-2: the headset's proof that an item was heard whole, as HeadsetOut drives it under its lock. */
class PlayProofTest {
    private fun heard(p: PlayProof, head: Long = 1_000, there: Boolean = true): Int {
        var n = 0; p.ended("v1") { n++ }; p.due(head, emptySet(), there).forEach { it() }; return n
    }

    @Test fun anItemPlayedWholeOnTheHeadsetIsHeardOnce() {
        val p = PlayProof(); p.wrote("v1", 400, true); p.wrote("v1", 800, true)
        heard(p) shouldBe 1
        p.due(2_000, emptySet(), true) shouldBe emptyList() // once
    }
    @Test fun notBeforeThePlayheadPassedItsLastFrameNorWhileStillQueued() {
        val p = PlayProof(); p.wrote("v1", 800, true)
        heard(p, head = 700) shouldBe 0
        p.due(900, setOf("v1"), true) shouldBe emptyList()
        p.due(900, emptySet(), true).size shouldBe 1
    }
    @Test fun awayAndBackBetweenWritesIsNotHeard() {
        val p = PlayProof(); p.wrote("v1", 400, true)
        p.routeChanged(); p.routeChanged() // the listener ran late: by then the route was back on the headset
        p.wrote("v1", 800, true)
        heard(p) shouldBe 0
    }
    @Test fun aLossBetweenTheMuteAndTheAcknowledgementIsNotHeard() {
        val p = PlayProof(); p.wrote("v1", 800, true)
        p.routeChanged() // muted by the routing listener, in the same lock
        heard(p) shouldBe 0
    }
    @Test fun aMutedFrameOrAnAcknowledgementOffTheHeadsetIsNotHeard() {
        val p = PlayProof(); p.wrote("v1", 400, false); p.wrote("v1", 800, true)
        heard(p) shouldBe 0
        val q = PlayProof(); q.wrote("v1", 800, true)
        heard(q, there = false) shouldBe 0
    }
    @Test fun aCutItemIsNeverHeardAndANewItemAfterALossStillCan() {
        val p = PlayProof(); p.wrote("v1", 800, true); p.ended("v1") { error("cut") }; p.cut()
        p.due(1_000, emptySet(), true) shouldBe emptyList()
        val q = PlayProof(); q.routeChanged(); q.wrote("v2", 800, true); var n = 0; q.ended("v2") { n++ }
        q.due(1_000, emptySet(), true).forEach { it() }; n shouldBe 1
    }
}
