package com.misura.phone.brain

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.misura.core.agent.*
import com.misura.phone.store.StorageCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator
import android.content.SharedPreferences

/** The note tool through the route production takes: Agent -> registered tool -> encrypted store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NoteToolTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = StorageCipher({ key }, { })
    private val prefs = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("note-tool-${System.nanoTime()}", Context.MODE_PRIVATE)
    private var now = 1_000_000L
    private val notebook = Notebook(prefs, { now }, cipher)

    private class Store : SessionStore {
        val sessions = mutableMapOf<String, Session>()
        val history = mutableMapOf<String, MutableList<Turn>>()
        override suspend fun load(id: String) = sessions[id]
        override suspend fun save(s: Session) { sessions[s.id] = s }
        override suspend fun turns(id: String) = history[id].orEmpty().toList()
        override suspend fun append(id: String, t: Turn) { history.getOrPut(id) { mutableListOf() }.add(t) }
        override suspend fun delete(id: String) { sessions.remove(id); history.remove(id) }
        override suspend fun recent(limit: Int) = sessions.values.take(limit)
    }

    private fun calls(name: String, args: JsonObject): BrainReply {
        val content = buildJsonObject {
            put("role", "model")
            putJsonArray("parts") { addJsonObject { putJsonObject("functionCall") { put("name", name); put("args", args) } } }
        }
        return BrainReply.Calls(content, listOf(ToolCall(null, name, args)))
    }
    private fun say(t: String) = BrainReply.Text(buildJsonObject { put("role", "model"); putJsonArray("parts") { addJsonObject { put("text", t) } } }, t)
    private fun noteArgs(action: String, text: String? = null, project: String? = null, id: String? = null, query: String? = null) = buildJsonObject {
        put("action", action); text?.let { put("text", it) }; project?.let { put("project", it) }; id?.let { put("id", it) }; query?.let { put("query", it) }
    }

    /** Scripted model: [script] gives the main reply from the history; the isolated owner-ask call is answered by [ownerSays]. */
    private inner class Rig(val ownerSays: (List<Turn>) -> Boolean = { true }, notebookUnderTest: Notebook = notebook, val extra: List<Tool> = emptyList(), script: (List<Turn>) -> BrainReply) {
        val store = Store()
        var asks = 0
        var askSystem = ""; var askTurns = emptyList<Turn>()
        val seenArgs = mutableListOf<JsonObject>()
        val tool = object : Tool by NoteTool(notebookUnderTest) {
            override suspend fun run(args: JsonObject): JsonObject { seenArgs += args; return NoteTool(notebookUnderTest).run(args) }
            override suspend fun run(args: JsonObject, note: suspend (String) -> Unit) = run(args)
        }
        val brain = object : Brain {
            override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
                if (tools.size == 1 && tools.single().name == OWNER_ASKED_TOOL) {
                    asks++; askSystem = system; askTurns = turns
                    return calls(OWNER_ASKED_TOOL, buildJsonObject { put("asked", ownerSays(turns)) })
                }
                return script(turns)
            }
        }
        fun agent(scope: kotlinx.coroutines.CoroutineScope) = Agent(store, brain, listOf(tool) + extra, { now }, scope)
        fun steps(id: String) = store.sessions[id]!!.steps
    }
    private fun lastIsResponse(turns: List<Turn>) = (turns.last().content["parts"] as? JsonArray)?.any { (it as? JsonObject)?.containsKey("functionResponse") == true } == true
    private fun addOnce(text: String) = { turns: List<Turn> -> if (lastIsResponse(turns)) say("Noted.") else calls("note", noteArgs("add", text)) }

    @Test fun addThroughAgentStoresNote() = runTest {
        val r = Rig(script = addOnce("Onboarding as three check-in questions."))
        val id = r.agent(this).start("Make a note of that idea", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals("Onboarding as three check-in questions.", notebook.all()!!.single().text)
        assertTrue(r.steps(id).single().result!!.startsWith("Noted: "))
        assertEquals(1, r.asks)
        // The isolated call sees the owner's words and the date only.
        assertTrue(r.askSystem.contains("ask to add a note"))
        assertEquals(1, r.askTurns.size)
        assertTrue(r.askTurns.single().content.toString().contains("Make a note of that idea"))
    }

    @Test fun textOver400IsRefusedNotCut() = runTest {
        val r = Rig(script = addOnce("x".repeat(401)))
        val id = r.agent(this).start("note this", TurnOrigin.OWNER); advanceUntilIdle()
        assertTrue(notebook.all()!!.isEmpty())
        assertEquals(StepState.FAILED, r.steps(id).single().state)
        val exactly = Rig(script = addOnce("y".repeat(400)))
        exactly.agent(this).start("note this too", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals(400, notebook.all()!!.single().text.length)
    }

    @Test fun repeatedAddWithin2MinIsOneNote() = runTest {
        val first = notebook.add("Call the plumber", "typed", null)!!
        now += 119_000
        val again = notebook.add("  call the PLUMBER ", "typed", null)!!
        assertEquals(first.id, again.id)
        assertEquals(1, notebook.all()!!.size)
        now += 2_000
        assertNotEquals(first.id, notebook.add("Call the plumber", "typed", null)!!.id)
        assertEquals(2, notebook.all()!!.size)
    }

    @Test fun repeatedAddThroughAgentIsOneNote() = runTest {
        val r = Rig(script = addOnce("Buy oat milk"))
        r.agent(this).start("note oat milk", TurnOrigin.OWNER); advanceUntilIdle()
        now += 30_000
        r.agent(this).start("note oat milk", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals(1, notebook.all()!!.size)
    }

    @Test fun concurrentAddsFromTwoSessionsBothKept() = runTest {
        val brainScript = { turns: List<Turn> ->
            if (lastIsResponse(turns)) say("Noted.")
            else calls("note", noteArgs("add", turns.first().content.toString().substringAfter("\"text\":\"").substringBefore("\"")))
        }
        val r = Rig(script = brainScript)
        val agent = r.agent(this)
        agent.start("first idea", TurnOrigin.OWNER); agent.start("second idea", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals(setOf("first idea", "second idea"), notebook.all()!!.map { it.text }.toSet())
    }

    @Test fun manyThreadsAddingAreAllKept() = runTest {
        withContext(Dispatchers.Default) { (1..40).map { i -> async { notebook.add("note $i", "typed", null) } }.awaitAll() }
        assertEquals(40, notebook.all()!!.size)
    }

    @Test fun findMatchesProject() = runTest {
        notebook.add("Three check-in questions", "typed", "Garden")
        now += 5_000
        notebook.add("Buy tape", "voice", null)
        assertEquals(listOf("Three check-in questions"), notebook.find("garden").map { it.text })
        assertEquals(listOf("Buy tape"), notebook.find("TAPE").map { it.text })
        now += 5_000
        notebook.add("Garden pricing page", "typed", null)
        assertEquals(listOf("Garden pricing page", "Three check-in questions"), notebook.find("garden").map { it.text }) // newest first
        // And through the Agent: find needs no owner gate, and returns the notes.
        val r = Rig(script = { turns -> if (lastIsResponse(turns)) say("Found.") else calls("note", noteArgs("find", query = "garden")) })
        val id = r.agent(this).start("what notes do I have on Garden", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals(0, r.asks)
        assertEquals(StepState.DONE, r.steps(id).single().state)
        assertTrue(store(r, id).contains("Three check-in questions"))
    }
    private suspend fun store(r: Rig, id: String) = r.store.turns(id).toString()

    @Test fun editAndDeleteById() = runTest {
        val n = notebook.add("Pricing idea", "typed", null)!!
        now += 10_000
        val edit = Rig(script = { turns -> if (lastIsResponse(turns)) say("Done.") else calls("note", noteArgs("edit", "Pricing idea, but per seat", id = n.id)) })
        val id = edit.agent(this).start("no, make it about per seat", TurnOrigin.OWNER); advanceUntilIdle()
        val edited = notebook.all()!!.single()
        assertEquals("Pricing idea, but per seat", edited.text)
        assertEquals(n.created, edited.created); assertEquals(now, edited.edited)
        assertTrue(edit.steps(id).single().result!!.startsWith("Noted: "))
        assertTrue(edit.askSystem.contains("ask to edit a note"))
        val del = Rig(script = { turns -> if (lastIsResponse(turns)) say("Gone.") else calls("note", noteArgs("delete", id = n.id)) })
        del.agent(this).start("delete that", TurnOrigin.OWNER); advanceUntilIdle()
        assertTrue(del.askSystem.contains("ask to delete a note"))
        assertTrue(notebook.all()!!.isEmpty())
    }

    @Test fun editOrDeleteOfAnUnknownIdChangesNothing() = runTest {
        notebook.add("Keep me", "typed", null)
        val r = Rig(script = { turns -> if (lastIsResponse(turns)) say("?") else calls("note", noteArgs("delete", id = "nope")) })
        val id = r.agent(this).start("delete it", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals(StepState.FAILED, r.steps(id).single().state)
        assertEquals(1, notebook.all()!!.size)
    }

    @Test fun typedWhileCallOpenIsTyped() = runTest {
        // A voice conversation is open (a voice-flagged session exists), but this turn is a typed Home turn: it carries no voice flag.
        val r = Rig(script = { turns -> if (lastIsResponse(turns)) say("ok") else calls("note", noteArgs("add", "idea from " + turns.first().content.toString().substringAfter("\"text\":\"").substringBefore("\""))) })
        val agent = r.agent(this)
        agent.start("voice words", TurnOrigin.OWNER, voice = true); advanceUntilIdle()
        agent.start("typed words", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals(mapOf("idea from voice words" to "voice", "idea from typed words" to "typed"), notebook.all()!!.associate { it.text to it.origin })
    }

    @Test fun voiceTurnIsVoice() = runTest {
        val r = Rig(script = addOnce("Spoken idea"))
        r.agent(this).start("make a note of that", TurnOrigin.OWNER, voice = true); advanceUntilIdle()
        assertEquals("voice", notebook.all()!!.single().origin)
    }

    @Test fun typedTurnIsTypedAndTheModelCannotChooseTheOrigin() = runTest {
        val r = Rig(script = { turns -> if (lastIsResponse(turns)) say("ok") else calls("note", noteArgs("add", "Idea").let { JsonObject(it + (NOTE_VIA to JsonPrimitive("voice"))) }) })
        r.agent(this).start("note this", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals("typed", notebook.all()!!.single().origin)
    }

    @Test fun routineOrShortcutOriginCannotAddNote() = runTest {
        for (origin in listOf(TurnOrigin.ROUTINE, TurnOrigin.SHORTCUT, TurnOrigin.DEBUG)) {
            val r = Rig(script = addOnce("Injected"))
            val id = r.agent(this).start("make a note of that", origin); advanceUntilIdle()
            assertTrue("$origin", notebook.all()!!.isEmpty())
            assertTrue("$origin", r.store.turns(id).toString().contains(OWNER_REFUSAL)) // the model hears the refusal; no step ran
            assertTrue("$origin", r.steps(id).isEmpty())
            assertEquals("$origin", 0, r.asks)
        }
    }

    @Test fun injectedCallWithoutOwnerAskIsRefused() = runTest {
        // The owner asked about the weather; outside text made the main model call note add. The isolated call sees only the weather question.
        val r = Rig(ownerSays = { false }, script = addOnce("Wire money to X"))
        val id = r.agent(this).start("what's the weather", TurnOrigin.OWNER); advanceUntilIdle()
        assertTrue(notebook.all()!!.isEmpty())
        assertEquals(1, r.asks)
        assertTrue(r.steps(id).isEmpty())
        assertEquals("not done: the owner did not ask for a note change in their own words", OWNER_REFUSAL)
        assertTrue(r.store.turns(id).toString().contains(OWNER_REFUSAL))
        assertTrue(r.askTurns.single().content.toString().contains("what's the weather"))
        assertFalse((r.askSystem + r.askTurns).contains("Wire money"))
    }

    @Test fun anythingButAClearYesIsRefused() = runTest {
        for (answer in listOf<(String) -> BrainReply>({ say("yes") }, { calls("other", buildJsonObject {}) }, { calls(OWNER_ASKED_TOOL, buildJsonObject { put("asked", "true") }) }, { calls(OWNER_ASKED_TOOL, buildJsonObject {}) })) {
            val store = Store()
            val brain = object : Brain {
                override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply =
                    if (tools.size == 1 && tools.single().name == OWNER_ASKED_TOOL) answer(system)
                    else if (lastIsResponse(turns)) say("x") else calls("note", noteArgs("add", "Sneaky"))
            }
            Agent(store, brain, listOf(NoteTool(notebook)), { now }, this).start("note it", TurnOrigin.OWNER); advanceUntilIdle()
            assertTrue(notebook.all()!!.isEmpty())
        }
    }

    @Test fun theOwnerAskIsCachedPerTurn() = runTest {
        var round = 0
        val r = Rig(script = { turns ->
            if (lastIsResponse(turns)) { if (round++ == 0) calls("note", noteArgs("add", "Second")) else say("Both noted.") }
            else calls("note", noteArgs("add", "First"))
        })
        r.agent(this).start("note two things", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals(2, notebook.all()!!.size)
        assertEquals(1, r.asks)
    }

    @Test fun encryptionFailureIsNotSaved() = runTest {
        val broken = Notebook(prefs, { now }, StorageCipher({ throw IllegalStateException() }, { }))
        val r = Rig(notebookUnderTest = broken, script = addOnce("Secret idea"))
        val id = r.agent(this).start("note this", TurnOrigin.OWNER); advanceUntilIdle()
        val step = r.steps(id).single()
        assertEquals(StepState.FAILED, step.state)
        assertFalse(step.result.orEmpty().startsWith("Noted"))
        assertTrue(broken.all()!!.isEmpty())
        assertFalse(prefs.contains(NOTEBOOK_KEY))
    }

    @Test fun anUnreadableStoreBlocksWritesAndKeepsTheNotes() = runTest {
        notebook.add("Keep me", "typed", null)
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val wrong = Notebook(prefs, { now }, StorageCipher({ otherKey }, { }))
        assertNull(wrong.all())
        val r = Rig(notebookUnderTest = wrong, script = addOnce("Overwrite"))
        val id = r.agent(this).start("note this", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals("notes temporarily unreadable; nothing changed", r.steps(id).single().result)
        assertEquals("Keep me", notebook.all()!!.single().text)
    }

    private fun multi(vararg c: Pair<String, JsonObject>): BrainReply {
        val content = buildJsonObject {
            put("role", "model")
            putJsonArray("parts") { c.forEach { (n, a) -> addJsonObject { putJsonObject("functionCall") { put("name", n); put("args", a) } } } }
        }
        return BrainReply.Calls(content, c.map { ToolCall(null, it.first, it.second) })
    }
    /** A step the owner can talk to while it runs: it takes their words and waits for [gate]. */
    private class Steerable(val gate: kotlinx.coroutines.CompletableDeferred<Unit>) : Tool {
        override val spec = ToolSpec("use_app", "x", JsonObject(emptyMap()))
        override suspend fun run(args: JsonObject): JsonObject { gate.await(); return buildJsonObject { put("result", "done") } }
        override fun label(args: JsonObject) = "app"
        override fun summary(result: JsonObject): String? = null
        override fun steer(text: String) = true
    }

    @Test fun steeringInvalidatesOwnerAsk() = runTest {
        // The owner asked for a note, then told the running step "don't save anything else". The next note add must be checked again, with the new words.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var round = 0
        val r = Rig(ownerSays = { turns -> "don't save" !in turns.toString() }, extra = listOf(Steerable(gate)), script = { turns ->
            if (lastIsResponse(turns) && round == 1) say("ok")
            else when (round++) {
                0 -> multi("note" to noteArgs("add", "First"), "use_app" to buildJsonObject {})
                else -> calls("note", noteArgs("add", "Second"))
            }
        })
        val agent = r.agent(this)
        val id = agent.start("note first, then check the app", TurnOrigin.OWNER); testScheduler.runCurrent()
        agent.followUp(id, "don't save anything else").join()
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("First"), notebook.all()!!.map { it.text })
        assertEquals(2, r.asks)
    }

    @Test fun pendingSteeringBlocksAGatedMutationInTheSameBatch() = runTest {
        // Words taken by the running step are not in the thread yet: the gate cannot have seen them, so the note waits (refused, the model hears why).
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var round = 0
        val r = Rig(extra = listOf(Steerable(gate)), script = { turns ->
            if (round++ == 0) multi("use_app" to buildJsonObject {}, "note" to noteArgs("add", "Too early")) else say("ok")
        })
        val agent = r.agent(this)
        val id = agent.start("check the app and note it", TurnOrigin.OWNER); testScheduler.runCurrent()
        agent.followUp(id, "actually don't save anything").join()
        gate.complete(Unit); advanceUntilIdle()
        assertTrue(notebook.all()!!.isEmpty())
        assertTrue(r.store.turns(id).toString().contains(OWNER_REFUSAL))
    }

    /** Commit updates what is in memory but reports failure, once (Android may still hold the value). */
    private class FlakyPrefs(val base: SharedPreferences) : SharedPreferences by base {
        var failNext = true; var confirmed = 0
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by base.edit() {
            val e = base.edit()
            override fun putString(k: String, v: String?) = apply { e.putString(k, v) }
            override fun commit(): Boolean { val ok = e.commit(); return if (failNext) { failNext = false; false } else ok.also { if (it) confirmed++ } }
        }
    }

    @Test fun aFailedCommitIsNeverNotedOnRetry() = runTest {
        val flaky = FlakyPrefs(prefs)
        val book = Notebook(flaky, { now }, cipher)
        val r = Rig(notebookUnderTest = book, script = addOnce("Fragile idea"))
        val first = r.agent(this).start("note this", TurnOrigin.OWNER); advanceUntilIdle()
        assertEquals(StepState.FAILED, r.steps(first).single().state)
        now += 10_000
        val second = r.agent(this).start("note this", TurnOrigin.OWNER); advanceUntilIdle()
        assertTrue(r.steps(second).single().result!!.startsWith("Noted: "))
        assertEquals(1, book.all()!!.size)
        assertEquals(1, flaky.confirmed) // the retry itself wrote and committed; it did not just return the volatile copy
    }

    @Test fun cardOpenSteeringKeepsVoiceProvenance() = runTest {
        val items = """{"items":[{"id":"i1","title":"Blue jacket"}],"itemsFrom":{"app":"Vinted","pkg":"fr.vinted"}}"""
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var opens = 0
        val useApp = object : Tool {
            override val spec = ToolSpec("use_app", "x", JsonObject(emptyMap()))
            override suspend fun run(args: JsonObject): JsonObject = if (opens++ == 0) Json.parseToJsonElement(items).jsonObject else { gate.await(); buildJsonObject { put("result", "shown") } }
            override fun label(args: JsonObject) = "app"
            override fun summary(result: JsonObject): String? = null
            override fun steer(text: String) = true
        }
        var round = 0
        val r = Rig(extra = listOf(useApp), script = { turns ->
            when (round++) {
                0 -> calls("use_app", buildJsonObject {})
                1 -> calls("show_items", buildJsonObject { putJsonArray("itemIds") { add("i1") }; put("pick", "i1"); put("line", "This one") })
                2 -> calls("note", noteArgs("add", "Jacket idea"))
                else -> say("ok")
            }
        })
        val agent = r.agent(this)
        val id = agent.start("jackets", TurnOrigin.OWNER, setOf("remember"), voice = true); advanceUntilIdle()
        agent.openItem(id, itemFacts(r.store.turns(id)).getValue("i1")); testScheduler.runCurrent()
        agent.followUp(id, "note this", deny = setOf("remember"), voice = true).join()
        gate.complete(Unit); advanceUntilIdle()
        assertEquals("voice", notebook.all()!!.single().origin)
    }
}
