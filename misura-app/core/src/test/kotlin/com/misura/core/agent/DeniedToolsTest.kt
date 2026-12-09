package com.misura.core.agent

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test

/** A session can be denied tools (a routine run: no app control, no memory, no new routines), even when the model calls them anyway. */
class DeniedToolsTest {
    @Test fun aDeniedToolIsHiddenAndRefusedForThatSessionOnly() = runTest {
        val hand = FakeTool(ToolSpec("use_app", "operate an app", JsonObject(emptyMap()))) { obj() }
        val seen = mutableListOf<List<String>>()
        val brain = object : Brain {
            val q = ArrayDeque(listOf(call("use_app"), text("done"), call("use_app"), text("done")))
            override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply { seen += tools.map { it.name }; return q.removeFirst()() }
        }
        val store = InMemorySessionStore()
        val agent = Agent(store, brain, listOf(hand), { testScheduler.currentTime }, this)
        val restricted = agent.start("x", TurnOrigin.OWNER, deny = setOf("use_app")); advanceUntilIdle()
        hand.runs shouldBe 0
        ("use_app" in seen[0]) shouldBe false
        store.turns(restricted).toString() shouldContain "tool unavailable this turn"
        agent.followUp(restricted, "now do it yourself"); advanceUntilIdle() // the owner's own words: every tool again
        hand.runs shouldBe 1
    }

    private fun hand(name: String = "use_app", result: suspend (JsonObject) -> JsonObject = { obj() }) = FakeTool(ToolSpec(name, "operate an app", JsonObject(emptyMap())), result = result)
    private val noHand = setOf("use_app")

    /** A voice follow-up stays limited after the first turn settled; the owner's next plain words get every tool back. */
    @Test fun aLimitedFollowUpStaysLimitedAndAPlainOneIsNot() = runTest {
        val hand = hand()
        val brain = ScriptedBrain(text("hi"), call("use_app"), text("done"), call("use_app"), text("done"))
        val agent = Agent(InMemorySessionStore(), brain, listOf(hand), { testScheduler.currentTime }, this)
        val id = agent.start("x", TurnOrigin.OWNER, deny = noHand); advanceUntilIdle()
        agent.followUp(id, "by voice", deny = noHand); advanceUntilIdle()
        hand.runs shouldBe 0
        agent.followUp(id, "typed"); advanceUntilIdle()
        hand.runs shouldBe 1
    }

    /** Codex audit: plain words arriving before a limited turn began must not lift that turn's limit. */
    @Test fun plainWordsBeforeTheLimitedTurnStartsDoNotLiftItsLimit() = runTest {
        val hand = hand()
        val brain = ScriptedBrain(text("hi"), call("use_app"), text("limited done"), text("plain done"))
        val agent = Agent(InMemorySessionStore(), brain, listOf(hand), { testScheduler.currentTime }, this)
        val id = agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        agent.followUp(id, "by voice", deny = noHand); agent.followUp(id, "typed") // both queued, nothing drained yet
        advanceUntilIdle()
        hand.runs shouldBe 0
    }

    /** Codex audit: limited words must not be taken by a step of a turn that may use the denied tools: they stop it and start a limited turn. */
    @Test fun limitedWordsNeverSteerAnUnlimitedTurn() = runTest {
        var steered = 0
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : Tool {
            override val spec = ToolSpec("slow", "takes a while", JsonObject(emptyMap()))
            override suspend fun run(args: JsonObject): JsonObject { gate.await(); return obj() }
            override fun label(args: JsonObject) = "Working"
            override fun summary(result: JsonObject): String? = null
            override fun steer(text: String): Boolean { steered++; return true }
        }
        val hand = hand()
        val brain = ScriptedBrain(call("slow"), call("use_app"), text("done"))
        val agent = Agent(InMemorySessionStore(), brain, listOf(slow, hand), { testScheduler.currentTime }, this, turnTimeoutMs = 1_000_000)
        val id = agent.start("x", TurnOrigin.OWNER); testScheduler.runCurrent()
        agent.followUp(id, "by voice", deny = noHand); gate.complete(Unit); advanceUntilIdle()
        steered shouldBe 0
        hand.runs shouldBe 0
    }

    /** The same limit on both sides: the running step takes the words as before. */
    @Test fun limitedWordsSteerATurnWithTheSameLimit() = runTest {
        var steered = 0
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : Tool {
            override val spec = ToolSpec("slow", "takes a while", JsonObject(emptyMap()))
            override suspend fun run(args: JsonObject): JsonObject { gate.await(); return obj() }
            override fun label(args: JsonObject) = "Working"
            override fun summary(result: JsonObject): String? = null
            override fun steer(text: String): Boolean { steered++; return true }
        }
        val agent = Agent(InMemorySessionStore(), ScriptedBrain(call("slow"), text("done")), listOf(slow), { testScheduler.currentTime }, this, turnTimeoutMs = 1_000_000)
        val id = agent.start("x", TurnOrigin.OWNER, deny = noHand); testScheduler.runCurrent()
        agent.followUp(id, "by voice", deny = noHand); gate.complete(Unit); advanceUntilIdle()
        steered shouldBe 1
    }

    /** Codex P1: trying failed voice words again must not give them the tools they were denied. */
    @Test fun tryingLimitedWordsAgainKeepsTheLimit() = runTest {
        val hand = hand()
        val brain = ScriptedBrain({ throw BrainError("down", code = "500") }, { throw BrainError("down", code = "500") }, { throw BrainError("down", code = "500") }, call("use_app"), text("no"))
        val agent = Agent(InMemorySessionStore(), brain, listOf(hand), { testScheduler.currentTime }, this)
        val id = agent.start("x", TurnOrigin.OWNER, deny = noHand); advanceUntilIdle()
        agent.retry(id); advanceUntilIdle()
        hand.runs shouldBe 0
    }

    /** A routine's retry tap is the owner's: every tool, as before. */
    @Test fun tryingARoutineAgainGivesEveryTool() = runTest {
        val hand = hand()
        val brain = ScriptedBrain({ throw BrainError("bad", code = "400") }, call("use_app"), text("done"))
        val agent = Agent(InMemorySessionStore(), brain, listOf(hand), { testScheduler.currentTime }, this)
        val id = agent.start("x", TurnOrigin.ROUTINE, deny = noHand); advanceUntilIdle()
        agent.retry(id); advanceUntilIdle()
        hand.runs shouldBe 1
    }

    /** Codex P2: words typed on Home while a limited turn's step runs start their own turn with every tool. */
    @Test fun plainWordsDuringALimitedStepAreNotLimited() = runTest {
        var steered = 0
        val slow = object : Tool {
            override val spec = ToolSpec("slow", "takes a while", JsonObject(emptyMap()))
            override suspend fun run(args: JsonObject): JsonObject { kotlinx.coroutines.awaitCancellation() }
            override fun label(args: JsonObject) = "Working"
            override fun summary(result: JsonObject): String? = null
            override fun steer(text: String): Boolean { steered++; return true }
        }
        val hand = hand()
        val agent = Agent(InMemorySessionStore(), ScriptedBrain(call("slow"), call("use_app"), text("done")), listOf(slow, hand), { testScheduler.currentTime }, this, turnTimeoutMs = 1_000_000)
        val id = agent.start("x", TurnOrigin.OWNER, deny = noHand); testScheduler.runCurrent()
        agent.followUp(id, "typed"); advanceUntilIdle()
        steered shouldBe 0; hand.runs shouldBe 1
    }

    /** Codex second re-check: a choice tapped on the card of a limited request goes on with that request, limit included, and so does its retry. */
    @Test fun aChoiceOnALimitedRequestKeepsTheLimit() = runTest {
        val hand = hand()
        val store = InMemorySessionStore()
        val down: suspend () -> BrainReply = { throw BrainError("down", code = "500") }
        val brain = ScriptedBrain(text("hi"), call("use_app"), text("no"), down, down, down, call("use_app"), text("no"))
        val agent = Agent(store, brain, listOf(hand), { testScheduler.currentTime }, this)
        val id = agent.start("x", TurnOrigin.OWNER, deny = noHand); advanceUntilIdle()
        suspend fun pick() { val s = store.load(id)!!.copy(say = Say.Question("Which?", listOf("A", "B"))); store.save(s); agent.choose(id, 0, s.revision).await(); advanceUntilIdle() }
        pick(); hand.runs shouldBe 0
        pick(); agent.retry(id); advanceUntilIdle() // the choice failed and is tried again
        hand.runs shouldBe 0
    }
}
