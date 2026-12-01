package com.misura.phone.brain

import io.kotest.matchers.shouldBe
import org.junit.Test

class TravelTimesTest {
    @Test fun aRoutesDurationBecomesWholeMinutesRoundedUp() {
        routeMinutes("""{"routes":[{"duration":"2198s"}]}""") shouldBe 37
        routeMinutes("""{"routes":[{"duration":"20s"}]}""") shouldBe 1
        routeMinutes("""{}""") shouldBe null
        routeMinutes("""not json""") shouldBe null
    }
}
