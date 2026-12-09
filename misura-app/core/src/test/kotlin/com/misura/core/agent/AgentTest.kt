package com.misura.core.agent

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

class AgentTest {
    private val placesSpec = ToolSpec("find_places", "find places", JsonObject(emptyMap()))
    private val twoPlaces = Json.parseToJsonElement(
        """{"places":[{"label":"Taberna","placeId":"A","mapsUri":"https://maps/a"},{"label":"Prado","placeId":"B"}]}""").jsonObject
    private val showBoth = Json.parseToJsonElement("""{"placeIds":["A","B"],"pick":"B","line":"Prado is quieter"}""").jsonObject
    private val askArea = Json.parseToJsonElement("""{"line":"Which area?","choices":["Kreuzberg","Mitte"]}""").jsonObject
    private fun ans(t: String) = obj("line" to JsonPrimitive(t))
    private fun places() = FakeTool(placesSpec) { twoPlaces }

    private class Run(val agent: Agent, val store: InMemorySessionStore, val problems: MutableList<String>)
    private fun TestScope.agent(brain: Brain, vararg tools: Tool): Run {
        val store = InMemorySessionStore(); val problems = mutableListOf<String>()
        return Run(Agent(store, brain, tools.toList(), clock = { testScheduler.currentTime }, scope = this, onProblem = { _, why -> problems += why }), store, problems)
    }
    private suspend fun Run.session(id: String) = store.load(id)!!
    private fun Turn.parts() = content["parts"]!!.jsonArray.map { it.jsonObject }


    @Test fun theModelReadsPlacesWithoutPhotoReferencesWhileCardsKeepThem() = runTest {
        // 2 Dec walk: photo ids in every later call took the prompt from 9k to 31k tokens after two searches.
        val withPhotos = Json.parseToJsonElement("""{"places":[{"label":"Taberna","placeId":"A","photos":[{"name":"places/A/photos/LONG-REFERENCE","author":"Ana"}]}]}""").jsonObject
        val brain = ScriptedBrain(call("find_places"), call("show_places", Json.parseToJsonElement("""{"placeIds":["A"]}""").jsonObject))
        val r = agent(brain, FakeTool(placesSpec) { withPhotos })
        val id = r.agent.start("tapas near me", TurnOrigin.OWNER); advanceUntilIdle()
        brain.seen.last().toString() shouldContain "Taberna"
        brain.seen.last().toString() shouldNotContain "LONG-REFERENCE"
        placeFacts(r.store.turns(id))["A"]!!.photos.single().name shouldBe "places/A/photos/LONG-REFERENCE"
    }

    @Test fun parallelTurnsRetainTheirOwnContextDuringToolRuns() = runTest {
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val observed = mutableListOf<Pair<String?, String?>>()
        var selection = "old"
        var captures = 0
        val tool = FakeTool(placesSpec) {
            val session = kotlin.coroutines.coroutineContext[RunningFor]?.session
            if (!firstStarted.isCompleted) {
                firstStarted.complete(Unit)
                release.await()
            }
            observed += session to kotlin.coroutines.coroutineContext[kotlinx.coroutines.CoroutineName]?.name
            twoPlaces
        }
        val brain = ScriptedBrain(call("find_places"), call("find_places"), text("second"), text("first"))
        val agent = Agent(InMemorySessionStore(), brain, listOf(tool), { testScheduler.currentTime }, this,
            turnContext = { captures++; kotlinx.coroutines.CoroutineName(selection) })
        val oldSession = agent.start("first", TurnOrigin.OWNER)
        firstStarted.await()
        selection = "new"
        val newSession = agent.start("second", TurnOrigin.OWNER)
        testScheduler.runCurrent()
        release.complete(Unit)
        advanceUntilIdle()
        observed shouldBe listOf(newSession to "new", oldSession to "old")
        captures shouldBe 2
    }

    /** Records what the agent asked of Misura's own navigation; answers as the phone would. */
    private class FakeGuide(var answer: GuideStart = GuideStart.Started) : Guide {
        val started = mutableListOf<Pair<String, String>>(); var stops = 0
        override suspend fun start(place: PlaceFact, mode: String): GuideStart { started += place.id to mode; return answer }
        override suspend fun stop(): Boolean { stops++; return true }
    }

    @Test fun showingARouteOpensMapsPreviewAndNeverStartsNavigation() = runTest {
        // Baseline 4 Dec: "Show me the walking route to Alexanderplatz" started turn-by-turn navigation (3 of 3).
        val opened = mutableListOf<String>()
        val guide = FakeGuide()
        val r = agent(ScriptedBrain(call("find_places"), call("directions", obj("placeId" to JsonPrimitive("A"), "mode" to JsonPrimitive("walking"), "preview" to JsonPrimitive(true))), text("Here's the route.")), places(), Directions({ opened += it }, guide = guide))
        val id = r.agent.start("show me the walking route", TurnOrigin.OWNER); advanceUntilIdle()
        guide.started shouldBe emptyList()
        guide.stops shouldBe 0 // a running walk is not ended by looking at a route
        opened.single() shouldContain "travelmode=walking"
        opened.single() shouldNotContain "dir_action=navigate"
        r.store.turns(id).toString() shouldContain "route preview"
    }

    @Test fun walkingAndCyclingNavigateOnThePhoneItselfAndFallBackToMaps() = runTest {
        val opened = mutableListOf<String>()
        val guide = FakeGuide()
        // Walking with the phone's own navigation: nothing opens in Maps, the model learns it is navigating.
        val r = agent(ScriptedBrain(call("find_places"), call("directions", obj("placeId" to JsonPrimitive("A"), "mode" to JsonPrimitive("walking"))), text("Navigating.")), places(), Directions({ opened += it }, guide = guide))
        val id = r.agent.start("navigate me there", TurnOrigin.OWNER); advanceUntilIdle()
        guide.started shouldBe listOf("A" to "walking")
        opened shouldBe emptyList()
        r.store.turns(id).toString() shouldContain "navigating"
        r.session(id).steps.last().label shouldBe "Directions: walking to Taberna"
        r.session(id).steps.last().result shouldBe "Navigating"
        // Transit is not the phone's own: Maps gets it, unconfirmed as before.
        val transit = agent(ScriptedBrain(call("find_places"), call("directions", obj("placeId" to JsonPrimitive("A"), "mode" to JsonPrimitive("transit"))), text("Sent.")), places(), Directions({ opened += it }, guide = guide))
        transit.agent.start("by train", TurnOrigin.OWNER); advanceUntilIdle()
        guide.started.size shouldBe 1
        opened.single() shouldContain "travelmode=transit"
        guide.stops shouldBe 1 // the walk to the old place stops when Maps takes over
        // Own navigation unavailable here (no key, terms not accepted): Maps, unconfirmed.
        guide.answer = GuideStart.Unavailable("terms not accepted")
        val off = agent(ScriptedBrain(call("find_places"), call("directions", obj("placeId" to JsonPrimitive("A"), "mode" to JsonPrimitive("bicycling"))), text("Sent.")), places(), Directions({ opened += it }, guide = guide))
        val offId = off.agent.start("by bike", TurnOrigin.OWNER); advanceUntilIdle()
        opened.size shouldBe 2
        off.store.turns(offId).toString() shouldContain "cannot see whether navigation started"
        // A failure of the phone's own navigation is reported, not hidden behind Maps.
        guide.answer = GuideStart.Failed("no walking route found")
        val failed = agent(ScriptedBrain(call("find_places"), call("directions", obj("placeId" to JsonPrimitive("A"), "mode" to JsonPrimitive("walking"))), text("No route.")), places(), Directions({ opened += it }, guide = guide))
        val failedId = failed.agent.start("navigate", TurnOrigin.OWNER); advanceUntilIdle()
        opened.size shouldBe 2
        failed.store.turns(failedId).toString() shouldContain "no walking route found"
        // "Stop navigation" needs no place.
        val stop = agent(ScriptedBrain(call("directions", obj("stop" to JsonPrimitive(true))), text("Stopped.")), Directions({ opened += it }, guide = guide))
        stop.agent.start("stop navigation", TurnOrigin.OWNER); advanceUntilIdle()
        guide.stops shouldBe 3
    }

    @Test fun withoutAWayOfTravelTheTimesForEachComeBackInsteadOfAnError() = runTest {
        val opened = mutableListOf<String>()
        val guide = FakeGuide()
        val asked = mutableListOf<String>()
        val times: suspend (PlaceFact) -> Map<String, Int>? = { p -> asked += p.id; mapOf("walking" to 37, "bicycling" to 10, "transit" to 11, "driving" to 10) }
        val r = agent(ScriptedBrain(call("find_places"), call("directions", obj("placeId" to JsonPrimitive("A"))), text("37 minutes on foot, 10 by bike. How?")), places(), Directions({ opened += it }, guide = guide, times = times))
        val id = r.agent.start("navigate me there", TurnOrigin.OWNER); advanceUntilIdle()
        asked shouldBe listOf("A")
        opened shouldBe emptyList()
        guide.started shouldBe emptyList()
        val turns = r.store.turns(id).toString()
        turns shouldContain "travelTimes"
        turns shouldContain "37 min"
        // No times to be had (no location, no Google): the old question.
        val none = agent(ScriptedBrain(call("find_places"), call("directions", obj("placeId" to JsonPrimitive("A"))), text("Walking or driving?")), places(), Directions({ opened += it }, guide = guide, times = { null }))
        val noneId = none.agent.start("navigate me there", TurnOrigin.OWNER); advanceUntilIdle()
        none.store.turns(noneId).toString() shouldContain "mode is required"
    }

    @Test fun howFarAsksTheRunningNavigation() = runTest {
        val guide = object : Guide {
            override suspend fun start(place: PlaceFact, mode: String) = GuideStart.Started
            override suspend fun stop() = true
            override suspend fun status() = "Next: turn right onto Station Road in 120 metres. 1.2 kilometres, 14 minutes to Taberna."
        }
        val r = agent(ScriptedBrain(call("directions", obj("status" to JsonPrimitive(true))), text("120 metres, then right.")), Directions({}, guide = guide))
        val id = r.agent.start("how far is it still?", TurnOrigin.OWNER); advanceUntilIdle()
        r.store.turns(id).toString() shouldContain "14 minutes to Taberna"
    }

    @Test fun directionsUsesOnlyThisSessionsPlaces() = runTest {
        val opened = mutableListOf<String>()
        val r = agent(ScriptedBrain(call("find_places"), call("directions", obj("placeId" to JsonPrimitive("A"), "mode" to JsonPrimitive("walking"))), text("Sent walking directions to Maps. Unlock to start.")), places(), Directions({ opened += it }))
        val id = r.agent.start("navigate me there", TurnOrigin.OWNER); advanceUntilIdle()
        // Opening Maps is not navigating: the model learns it cannot see whether navigation started (Maps waits for an unlocked phone).
        r.store.turns(id).toString() shouldContain "cannot see whether navigation started"
        opened shouldBe listOf(directionsUrl(PlaceFact("A", "Taberna"), "walking"))
        opened.single() shouldContain "dir_action=navigate"
        r.session(id).steps.last().label shouldBe "Directions: walking to Taberna"
        r.session(id).steps.last().result shouldBe "Sent to Maps"
        r.session(id).say shouldBe Say.Answer("Sent walking directions to Maps. Unlock to start.")
        // No way of travel: nothing opens, the model is told to ask (headphones imply neither walking nor driving).
        val noMode = agent(ScriptedBrain(call("find_places"), call("directions", obj("placeId" to JsonPrimitive("A"))), text("Walking or driving?")), places(), Directions({ opened += it }))
        val asked = noMode.agent.start("navigate me there", TurnOrigin.OWNER); advanceUntilIdle()
        opened.size shouldBe 1
        noMode.store.turns(asked).toString() shouldContain "mode is required"
        val unknown = agent(ScriptedBrain(call("directions", obj("placeId" to JsonPrimitive("A"))), text("Unknown place.")), Directions({ opened += it }))
        val other = unknown.agent.start("directions", TurnOrigin.OWNER); advanceUntilIdle()
        opened.size shouldBe 1
        unknown.session(other).steps.single().state shouldBe StepState.FAILED
        unknown.store.turns(other).toString() shouldContain "placeId must come from this session"
    }

    @Test fun plainTextEndsAsAnswerAndIdle() = runTest {
        val r = agent(ScriptedBrain(text("Lost In closes at midnight")))
        val id = r.agent.start("when does Lost In close?", TurnOrigin.OWNER); advanceUntilIdle()
        r.session(id).status shouldBe SessionStatus.IDLE
        r.session(id).say shouldBe Say.Answer("Lost In closes at midnight")
        r.session(id).revision shouldBe 1
    }

    @Test fun findThenShowPlacesSetsPlacesAndLine() = runTest {
        val r = agent(ScriptedBrain(call("find_places"), call("show_places", showBoth)), places())
        val id = r.agent.start("restaurants", TurnOrigin.OWNER); advanceUntilIdle()
        r.session(id).places shouldBe Places(listOf("A", "B"), "B")
        r.session(id).say shouldBe Say.Answer("Prado is quieter")
        r.session(id).status shouldBe SessionStatus.IDLE
    }

    @Test fun findAndShowInOneReplyWorks() = runTest {
        val brain = ScriptedBrain(Calls(listOf(Triple("find_places", obj(), "a"), Triple("show_places", showBoth, "b"))))
        val r = agent(brain, places())
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        r.session(id).places shouldBe Places(listOf("A", "B"), "B")
    }

    @Test fun terminalToolStillAnswersEveryCallInTheReply() = runTest {
        val brain = ScriptedBrain(Calls(listOf(Triple("find_places", obj(), "a"), Triple("show_places", showBoth, "b"), Triple("answer", ans("done"), "c"))), text("unused"))
        val r = agent(brain, places())
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        val responses = r.store.turns(id).last().parts().map { it["functionResponse"]!!.jsonObject["id"]!!.jsonPrimitive.content }
        responses shouldBe listOf("a", "b", "c")
        r.session(id).status shouldBe SessionStatus.IDLE
    }

    @Test fun answerAfterShowPlacesKeepsPlaces() = runTest {
        val r = agent(ScriptedBrain(call("find_places"), call("show_places", showBoth), call("answer", ans("Prado opens at 19:00"))), places())
        val id = r.agent.start("restaurants", TurnOrigin.OWNER); advanceUntilIdle()
        r.agent.followUp(id, "when does Prado open?"); advanceUntilIdle()
        r.session(id).places shouldBe Places(listOf("A", "B"), "B")
        r.session(id).say shouldBe Say.Answer("Prado opens at 19:00")
    }

    @Test fun followUpSendsCompleteHistory() = runTest {
        val brain = ScriptedBrain(call("find_places", id = "s"), call("show_places", showBoth, id = "f"), text("Prado opens at 19:00"))
        val r = agent(brain, places())
        val id = r.agent.start("restaurants", TurnOrigin.OWNER); advanceUntilIdle()
        r.agent.followUp(id, "opening times for the second one?"); advanceUntilIdle()
        brain.seen[2].map { it.role } shouldBe listOf("user", "model", "user", "model", "user", "user")
    }

    @Test fun showPlacesWithUnknownIdsIsRejectedThenProblem() = runTest {
        val bad = Json.parseToJsonElement("""{"placeIds":["Z"]}""").jsonObject
        val brain = ScriptedBrain(call("find_places"), call("show_places", bad), call("show_places", bad))
        val r = agent(brain, places())
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        brain.seen[2].last().parts().single()["functionResponse"]!!.jsonObject["response"]!!.jsonObject.containsKey("error") shouldBe true
        r.session(id).status shouldBe SessionStatus.FAILED
        r.session(id).say.shouldBeInstanceOf<Say.Problem>()
        r.session(id).places shouldBe null
        r.problems.size shouldBe 1
    }

    @Test fun askSetsQuestion() = runTest {
        val r = agent(ScriptedBrain(call("ask", askArea)))
        val id = r.agent.start("dinner", TurnOrigin.OWNER); advanceUntilIdle()
        r.session(id).say shouldBe Say.Question("Which area?", listOf("Kreuzberg", "Mitte"))
        r.session(id).status shouldBe SessionStatus.IDLE
    }

    @Test fun chooseAgainstOldRevisionIsRefused() = runTest {
        val r = agent(ScriptedBrain(call("ask", askArea)))
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        val before = r.store.turns(id).size
        r.agent.choose(id, 0, seenRevision = 0).await() shouldBe false
        r.store.turns(id).size shouldBe before
    }

    @Test fun chooseAddsTheLabelAsAUserTurn() = runTest {
        val r = agent(ScriptedBrain(call("ask", askArea), text("Mitte it is")))
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        r.agent.choose(id, 1, seenRevision = 1).await() shouldBe true
        val t = r.store.turns(id).last { it.role == "user" && it.parts().first().containsKey("text") }.parts().map { it["text"]!!.jsonPrimitive.content }
        t shouldBe listOf("I picked Mitte", PICK_NOTE) // marked as a tap, so the screen keeps echoing what was said
        r.session(id).say shouldBe Say.Answer("Mitte it is")
    }

    @Test fun aChoiceKeepsRunningWhenTheScreenGoesAway() = runTest {
        val r = agent(ScriptedBrain(call("ask", askArea), { delay(5_000); text("Mitte it is")() }))
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        val screen = launch { r.agent.choose(id, 1, seenRevision = 1).await() }
        advanceTimeBy(1_000); screen.cancel(); advanceUntilIdle()
        r.session(id).status shouldBe SessionStatus.IDLE
        r.session(id).say shouldBe Say.Answer("Mitte it is")
    }

    @Test fun retryResendsLastUserText() = runTest {
        val brain = ScriptedBrain({ throw BrainError("x", code = "400") }, text("worked")) // not a blip: blips are retried on their own
        val r = agent(brain)
        val id = r.agent.start("bibimbap please", TurnOrigin.OWNER); advanceUntilIdle()
        r.agent.retry(id); advanceUntilIdle()
        val texts = r.store.turns(id).filter { it.role == "user" }.mapNotNull { it.parts().first()["text"]?.jsonPrimitive?.content }
        texts shouldBe listOf("bibimbap please", "bibimbap please")
        r.session(id).say shouldBe Say.Answer("worked")
    }

    @Test fun recoverEndsInterruptedSessions() = runTest {
        val r = agent(ScriptedBrain())
        r.store.save(Session("s1", SessionStatus.THINKING, 0, 0))
        r.agent.recover()
        r.session("s1").status shouldBe SessionStatus.FAILED
        r.session("s1").say shouldBe Say.Problem("Misura stopped mid-answer. Ask again.")
    }
    @Test fun toolResultGoesBackToTheModel() = runTest {
        val brain = ScriptedBrain(call("find_places", obj("query" to JsonPrimitive("x")), id = "c1"), text("none"))
        val r = agent(brain, FakeTool(placesSpec) { obj("places" to kotlinx.serialization.json.JsonArray(emptyList())) })
        r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        val last = brain.seen[1].last()
        last.role shouldBe "user"
        val fr = last.parts().single()["functionResponse"]!!.jsonObject
        fr["name"]!!.jsonPrimitive.content shouldBe "find_places"
        fr["id"]!!.jsonPrimitive.content shouldBe "c1"
        fr["response"]!!.jsonObject.containsKey("places") shouldBe true
    }

    @Test fun noIdOnTheWireWhenTheModelGaveNone() = runTest {
        val brain = ScriptedBrain(call("find_places"), text("none"))
        val r = agent(brain, FakeTool(placesSpec) { obj() })
        r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        brain.seen[1].last().parts().single()["functionResponse"]!!.jsonObject.containsKey("id") shouldBe false
    }

    @Test fun modelContentIsKeptVerbatim() = runTest {
        val first = call("find_places", signature = "SIG123")
        val brain = ScriptedBrain(first, text("ok"))
        val r = agent(brain, FakeTool(placesSpec) { obj() })
        r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        val model = brain.seen[1].first { it.role == "model" }
        model.parts().first()["thoughtSignature"]!!.jsonPrimitive.content shouldBe "SIG123"
    }

    @Test fun tooManyToolCallsEndsInProblem() = runTest {
        val brain = ScriptedBrain(*Array(9) { call("find_places") })
        val r = agent(brain, FakeTool(placesSpec) { obj() })
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        r.session(id).status shouldBe SessionStatus.FAILED
        r.session(id).say.shouldBeInstanceOf<Say.Problem>().line shouldContain "too many steps"
    }

    @Test fun brainErrorEndsInProblem() = runTest {
        for ((code, reason) in listOf("401" to "credentials rejected: 401", "project" to "no Cloud project set")) {
            val r = agent(ScriptedBrain({ throw BrainError(code, auth = true, code = code) }))
            val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
            r.session(id).say.shouldBeInstanceOf<Say.Problem>().line shouldBe "Misura can't reach the model ($reason)."
            r.problems.size shouldBe 1
        }
    }

    @Test fun accessDenialAndTokenExchangeFailureAreNotReportedAsExpiredSignIn() = runTest {
        for (code in listOf("403", "google_oauth_400", "google_oauth_network", "google_credentials_invalid")) {
            val r = agent(ScriptedBrain({ throw BrainError("secret fixture", auth = true, code = code) }))
            val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
            val line = r.session(id).say.shouldBeInstanceOf<Say.Problem>().line
            line shouldContain code
            line.contains("sign-in expired") shouldBe false
            line.contains("secret fixture") shouldBe false
        }
    }

    // Like any client of a hosted model: a dropped connection or a 5xx is tried again (after 1.5 s, then 4 s). Only the model
    // call repeats: a tool that already ran is not run again, because nothing runs until a reply has arrived.
    @Test fun aNetworkBlipOnTheModelCallIsRetriedWithoutRerunningTools() = runTest {
        val tool = places()
        val brain = ScriptedBrain(call("find_places"), { throw BrainError("x", code = "network") },
            { throw BrainError("x", code = "503") }, text("done"))
        val r = agent(brain, tool)
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        r.session(id).say shouldBe Say.Answer("done")
        tool.runs shouldBe 1
        brain.seen.size shouldBe 4
    }

    @Test fun retriesAreBoundedAndSignInErrorsAreNotRetried() = runTest {
        val down = ScriptedBrain(*Array(4) { { throw BrainError("x", code = "google_oauth_network") } })
        val r = agent(down)
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        r.session(id).say.shouldBeInstanceOf<Say.Problem>().line shouldContain "google_oauth_network"
        down.seen.size shouldBe 3 // the first try and two retries
        val denied = ScriptedBrain({ throw BrainError("x", auth = true, code = "401") }, text("never"))
        val r2 = agent(denied)
        r2.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        denied.seen.size shouldBe 1
    }

    // The app search gets the whole request: a condition left out can't be matched to the app's own category (owner, 24 Nov).
    @Test fun appSearchesKeepTheUsersConditions() = runTest {
        var system = ""
        val r = agent(object : Brain { override suspend fun next(s: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply { system = s; return text("ok")() } })
        r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        system shouldContain "pass use_app the user's whole request with its conditions"
        system.contains("without conditions") shouldBe false
    }

    @Test fun slowModelTimesOut() = runTest {
        val r = agent(ScriptedBrain({ delay(31_000); text("late")() }))
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        r.session(id).status shouldBe SessionStatus.FAILED
        r.session(id).say.shouldBeInstanceOf<Say.Problem>()
    }

    @Test fun turnsOnOneSessionRunInOrder() = runTest {
        val brain = ScriptedBrain(text("a"), { delay(1_000); text("b")() }, text("c"))
        val r = agent(brain)
        val id = r.agent.start("one", TurnOrigin.OWNER); advanceUntilIdle()
        r.agent.followUp(id, "two"); r.agent.followUp(id, "three"); advanceUntilIdle()
        val userTexts = r.store.turns(id).filter { it.role == "user" }.map { it.parts().single()["text"]!!.jsonPrimitive.content }
        userTexts shouldBe listOf("one", "two", "three")
        brain.seen[2].last().parts().single()["text"]!!.jsonPrimitive.content shouldBe "three"
        r.session(id).say shouldBe Say.Answer("c")
    }

    @Test fun toolExceptionEndsInProblem() = runTest {
        val r = agent(ScriptedBrain(call("find_places")), FakeTool(placesSpec) { error("boom") })
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        r.session(id).status shouldBe SessionStatus.FAILED
        r.problems.size shouldBe 1
    }

    @Test fun aFailedTurnClosesItsOpenCallsSoTheNextTurnWorks() = runTest {
        val brain = ScriptedBrain(call("find_places", id = "c1"), text("second try worked"))
        val r = agent(brain, FakeTool(placesSpec) { if (it.isEmpty()) error("boom") else obj() })
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceUntilIdle()
        r.agent.followUp(id, "try again"); advanceUntilIdle()
        val shown = brain.seen[1]
        shown.map { it.role } shouldBe listOf("user", "model", "user", "user")
        shown[2].parts().single()["functionResponse"]!!.jsonObject["id"]!!.jsonPrimitive.content shouldBe "c1"
        r.session(id).say shouldBe Say.Answer("second try worked")
    }

    @Test fun followUpsRunInTheOrderTheyWereSent() = runBlocking<Unit> {
        val store = InMemorySessionStore()
        val echo = object : Brain {
            override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply =
                text("ok")()
        }
        val agent = Agent(store, echo, emptyList(), System::currentTimeMillis, CoroutineScope(Dispatchers.Default))
        val id = agent.start("0", TurnOrigin.OWNER)
        (1..40).map { agent.followUp(id, "$it") }.joinAll()
        while (store.load(id)!!.status == SessionStatus.THINKING) delay(10)
        val texts = store.turns(id).filter { it.role == "user" }.mapNotNull { it.parts().single()["text"]?.jsonPrimitive?.content }
        texts shouldBe (0..40).map { "$it" }
    }

    @Test fun recoverNeverOverwritesALiveTurn() = runTest {
        val r = agent(ScriptedBrain({ delay(5_000); text("the answer")() }))
        val id = r.agent.start("x", TurnOrigin.OWNER); advanceTimeBy(1_000)
        r.agent.recover(); advanceUntilIdle()
        r.session(id).say shouldBe Say.Answer("the answer")
        r.session(id).status shouldBe SessionStatus.IDLE
    }

    @Test fun stepLogsNeverContainWhatTheUserTyped() = runTest {
        val steps = mutableListOf<String>()
        val store = InMemorySessionStore()
        val agent = Agent(store, ScriptedBrain(text("ok")), emptyList(), { 0 }, this, onStep = { steps += it })
        agent.start("my bank pin is 4711", TurnOrigin.OWNER); advanceUntilIdle()
        steps.none { "4711" in it } shouldBe true
    }
}
