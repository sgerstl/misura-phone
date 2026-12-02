package com.misura.phone

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.misura.core.agent.Agent
import com.misura.core.agent.Brain
import com.misura.core.agent.BrainReply
import com.misura.core.agent.Session
import com.misura.core.agent.SessionStore
import com.misura.core.agent.ToolSpec
import com.misura.core.agent.Turn
import com.misura.phone.brain.Notebook
import com.misura.phone.brain.RefStatus
import com.misura.phone.store.StorageCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

/** The real Home: the Notes link beside Earlier, the screens behind it, and the saver round trip in the middle of an edit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HomeNotesTest {
    @get:Rule val rule = createComposeRule()

    private class Store : SessionStore {
        val sessions = mutableMapOf<String, Session>()
        override suspend fun load(id: String) = sessions[id]
        override suspend fun save(s: Session) { sessions[s.id] = s }
        override suspend fun turns(id: String) = emptyList<Turn>()
        override suspend fun append(id: String, t: Turn) {}
        override suspend fun delete(id: String) { sessions.remove(id) }
        override suspend fun recent(limit: Int) = sessions.values.toList()
    }
    private val brain = object : Brain { override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply = error("no model call in this test") }
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("home-notes-${System.nanoTime()}", Context.MODE_PRIVATE)
    private val notebook = Notebook(prefs, System::currentTimeMillis, StorageCipher({ key }, { }))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun waitFor(text: String) = rule.waitUntil(10_000) { runCatching { rule.onNodeWithText(text).assertExists() }.isSuccess }

    @Test fun homeToNotesToEditAndBackRestores() {
        runBlocking { notebook.add("Walk idea", "voice", "Fixture Co") }
        val store = Store()
        val agent = Agent(store, brain, emptyList(), System::currentTimeMillis, scope)
        val restoration = StateRestorationTester(rule)
        restoration.setContent { HomeScreen(agent, store, null, null, notebook = notebook, referenceStatus = { RefStatus(2, System.currentTimeMillis() - 3_600_000L * 3, null) }) }
        rule.onNodeWithText("Notes ›").performClick()
        waitFor("Walk idea")
        // The status is read when the screen opens, a moment after Home's clock last ticked (once a second since 2 Dec): the age settles on the next tick.
        waitFor("References: 2 files, updated 3 h ago")
        rule.onNodeWithText("Walk idea").performClick()
        waitFor("Save")
        restoration.emulateSavedInstanceStateRestore()   // Home's saved nav state brings the open note back
        waitFor("Save")
        rule.onNode(hasSetTextAction()).performTextReplacement("Walk idea, edited")
        rule.onNodeWithText("Save").performClick()
        waitFor("Walk idea, edited")
        assertEquals("Walk idea, edited", runBlocking { notebook.all()!!.single().text })
        rule.onNodeWithText("‹ Home").performClick()
        rule.onNodeWithText("Notes ›").assertExists()
    }

    @Test fun noNotebookNoLink() {
        val store = Store()
        rule.setContent { HomeScreen(Agent(store, brain, emptyList(), System::currentTimeMillis, scope), store, null, null) }
        rule.onNodeWithText("Notes ›").assertDoesNotExist()
    }
}
