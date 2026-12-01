package com.misura.core.agent

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

/** "What time is it" took 41 s on the phone (1 Dec 2026): the model knew the date but not the time, so it went looking with tools. */
class LocalTimeTest {
    @Test fun everyModelCallKnowsTheLocalTimeAndTheFixedPartStaysTheSame() = runTest {
        val systems = mutableListOf<String>()
        val brain = object : Brain {
            override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply { systems += system; return text("ok")() }
        }
        var now = Instant.parse("2026-12-01T10:29:00Z").toEpochMilli()
        val agent = Agent(InMemorySessionStore(), brain, emptyList(), { now }, this)
        val id = agent.start("what time is it", TurnOrigin.OWNER); advanceUntilIdle()
        now += 61 * 60_000; agent.followUp(id, "and now?"); advanceUntilIdle()
        fun hhmm(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalTime().toString().take(5)
        systems[0] shouldContain hhmm(now - 61 * 60_000)
        systems[1] shouldContain hhmm(now)
        // The time sits at the end: everything before it is the same text on both calls, so a provider's prompt cache still matches.
        val fixed = systemPrompt(null)
        systems.forEach { (it.indexOf(fixed) >= 0 && it.indexOf(fixed) < it.indexOf(hhmm(now - 61 * 60_000)).let { i -> if (i < 0) it.length else i }) shouldBe true }
        systems[0].substringBefore("\nNow:") shouldBe systems[1].substringBefore("\nNow:")
    }
}
