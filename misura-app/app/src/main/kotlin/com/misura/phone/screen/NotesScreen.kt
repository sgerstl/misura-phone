package com.misura.phone.screen

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.misura.core.agent.Nav
import com.misura.core.agent.Screen
import com.misura.phone.TaskLine
import com.misura.phone.brain.NOTE_MAX
import com.misura.phone.brain.Note
import com.misura.phone.brain.Notebook
import com.misura.phone.brain.RefStatus
import com.misura.phone.brain.ageWords
import com.misura.phone.brain.matching
import com.misura.phone.cards.Field
import com.misura.phone.cards.Kind
import com.misura.phone.cards.LocalRadii
import com.misura.phone.cards.M
import com.misura.phone.cards.MButton
import com.misura.phone.cards.ST
import com.misura.phone.cards.T
import com.misura.phone.cards.u
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

/** Shown when there are no notes (and no search): how one gets made. */
const val NOTES_EMPTY = "Say or type: make a note of …"
const val NOTES_UNREADABLE = "Notes temporarily unreadable."
const val NOTES_SEARCH = "Search notes"

/** Under a note: its project (if the owner named one) and how it came in. */
fun noteSubline(n: Note): String = listOfNotNull(n.project, if (n.origin == "voice") "on a walk" else "typed").joinToString(" · ")

/** "References: 3 files, updated 2 h ago" / "References: failed, last 2 h ago"; null = never refreshed, nothing to say. */
fun referencesLine(s: RefStatus, now: Long): String? = when {
    s.lastError != null -> "References: failed" + (s.lastOk?.let { ", last ${ageWords(it, now)}" } ?: "")
    s.lastOk != null -> "References: ${s.files} ${if (s.files == 1) "file" else "files"}, updated ${ageWords(s.lastOk, now)}"
    else -> null
}

/** One `---` block per note (id, created, edited, origin, project when named), then its words. */
fun notesMarkdown(notes: List<Note>): String = notes.joinToString("\n") { n ->
    buildString {
        append("---\n")
        append("id: ").append(n.id).append('\n')
        append("created: ").append(Instant.ofEpochMilli(n.created)).append('\n')
        append("edited: ").append(Instant.ofEpochMilli(n.edited)).append('\n')
        append("origin: ").append(n.origin).append('\n')
        n.project?.let { append("project: ").append(kotlinx.serialization.json.JsonPrimitive(it)).append('\n') } // a JSON string is a valid YAML one
        append("---\n")
        append(n.text).append('\n')
    }
}

/** Most characters one share carries (it travels as text through the system, never as a file on disk). */
const val EXPORT_MAX = 200 * 1024

/** Shares [markdown] through [launch]; null = launched, else the line to show (too large, or sharing would not open). */
fun shareOutcome(markdown: String, launch: (String) -> Unit): String? {
    if (markdown.length > EXPORT_MAX) return "Too many notes to share at once."
    return try { launch(markdown); null } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { "Couldn't open sharing." }
}

/** The system share sheet with [markdown] as plain text. */
fun shareNotes(context: Context, markdown: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, markdown)
    context.startActivity(Intent.createChooser(send, "Export notes").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/**
 * The Notes screens, shown on Home while the nav stack's top is [Screen.Notes] (the list) or [Screen.Note] (one note open). The stack lives in
 * Home's saved nav state, so rotation and process restore land on the same screen. Debug builds only: Home passes a notebook only then.
 * [onNav] = a new stack; [onHome] = back from the list. [query] = what the bottom field says ("Search notes"). Never throws to the caller.
 */
@Composable
fun NotesPane(nav: Nav, onNav: (Nav) -> Unit, onHome: () -> Unit, notebook: Notebook, query: String, now: Long, refStatus: () -> RefStatus?, onExport: (String) -> Unit, modifier: Modifier = Modifier) {
    var loaded by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf<List<Note>?>(emptyList()) }
    var status by remember { mutableStateOf<RefStatus?>(null) }
    var line by remember { mutableStateOf<String?>(null) }
    val top = nav.top
    // The activity can outlive a lock or a trip to another app while the notebook changes (a note saved or deleted by voice): after each resume
    // the store is read again, whatever screen of Notes is open (final review P2).
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumes by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        var paused = false
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_PAUSE) paused = true else if (e == Lifecycle.Event.ON_RESUME && paused) { paused = false; resumes++ } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var handled by remember { mutableIntStateOf(0) }
    // Read from the store (never a copy that could be stale) at the start, each time the list comes back to the front and on resume; opening a note reads nothing.
    LaunchedEffect(notebook, top == Screen.Notes, resumes) {
        if (loaded && top !is Screen.Notes && handled == resumes) return@LaunchedEffect
        handled = resumes
        withContext(Dispatchers.IO) { notebook.all() to runCatching(refStatus).getOrNull() }.let { (all, refs) -> notes = all; status = refs; loaded = true; line = null }
    }
    val scope = rememberCoroutineScope()
    fun back() { nav.back()?.let(onNav) ?: onHome() }
    Column(modifier) {
        if (top is Screen.Note) {
            val note = notes?.firstOrNull { it.id == top.id }
            // The note is gone (deleted on the phone, or the list could not be read): back to the list rather than an empty card.
            LaunchedEffect(loaded, note == null) { if (loaded && note == null) back() }
            NavLine("Notes", "", 0, onBack = ::back, onSteps = {}, Modifier.padding(horizontal = M.gutter - M.m))
            Spacer(Modifier.weight(1f))
            if (note != null) NoteCard(note,
                onSave = { text -> withContext(Dispatchers.IO) { notebook.edit(note.id, text) }.also { ok -> if (ok) { notes = withContext(Dispatchers.IO) { notebook.all() }; back() } } },
                // A deleted note is gone from the list, and the effect above takes you back to it.
                onDelete = { withContext(Dispatchers.IO) { notebook.delete(note.id) }.also { ok -> if (ok) notes = withContext(Dispatchers.IO) { notebook.all() } } })
        } else {
            NavLine("Home", "Notes", 0, onBack = ::back, onSteps = {}, Modifier.padding(horizontal = M.gutter - M.m), title = true)
            if (loaded) NotesList(notes, query, status?.let { referencesLine(it, now) }, line,
                onOpen = { onNav(nav.open(Screen.Note(it.id))) },
                onRemove = { n ->
                    // A failed delete throws: the line springs back, and says so.
                    if (!withContext(Dispatchers.IO) { notebook.delete(n.id) }) { line = "Not deleted. Try again."; error("not deleted") }
                    line = null; notes = withContext(Dispatchers.IO) { notebook.all() }
                },
                // The notebook as it is at the tap, never what the screen last read.
                onExport = { scope.launch { val all = withContext(Dispatchers.IO) { notebook.all() }; notes = all; all?.let { line = shareOutcome(notesMarkdown(it.matching("")), onExport) } } })
        }
    }
}

/** The list, newest first like Earlier: plain lines, swipe to Delete, then Export and the references line. */
@Composable
fun NotesList(notes: List<Note>?, query: String, references: String?, note: String?, onOpen: (Note) -> Unit, onRemove: suspend (Note) -> Unit, onExport: () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = M.gutter - M.m)) {
        if (notes == null) { Text(NOTES_UNREADABLE, style = ST.step, color = M.text2, modifier = Modifier.padding(vertical = 12.dp)); return@Column }
        val shown = notes.matching(query)
        if (shown.isEmpty()) Text(if (notes.isEmpty()) NOTES_EMPTY else "No notes match.", style = ST.step, color = M.text2, modifier = Modifier.padding(vertical = 12.dp))
        shown.forEach { n -> androidx.compose.runtime.key(n.id) {
            TaskLine(n.text, maxLines = 2, action = "Delete", onRemove = { onRemove(n) }, detail = noteSubline(n)) { onOpen(n) }
        } }
        note?.let { Text(it, style = ST.step, color = M.text2, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(vertical = 12.dp)) }
        if (notes.isNotEmpty()) Text("Export", style = ST.nav, color = M.text,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Export notes", onClick = onExport).padding(vertical = 16.dp))
        references?.let { Text(it, style = ST.date, modifier = Modifier.padding(vertical = 12.dp)) }
    }
}

/**
 * One note, open: its words editable, Save (solid orange) and Delete (grey outline). [onSave] / [onDelete] return whether the store confirmed;
 * a failure says so on the card and keeps the words. Over [NOTE_MAX] characters Save is off and says why; the text is never cut.
 */
@Composable
fun NoteCard(note: Note, onSave: suspend (String) -> Boolean, onDelete: suspend () -> Boolean) {
    var text by rememberSaveable(note.id) { mutableStateOf(note.text) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val length = text.trim().length
    val over = length > NOTE_MAX
    fun run(failure: String, work: suspend () -> Boolean) {
        if (busy) return
        busy = true; problem = null
        scope.launch { try { if (!work()) problem = failure } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { problem = failure } finally { busy = false } }
    }
    Column(Modifier.fillMaxWidth().background(M.surface, RoundedCornerShape(LocalRadii.current.card)).padding(M.p), verticalArrangement = Arrangement.spacedBy(M.p)) {
        Column(Modifier.padding(start = 12.u, end = 12.u, top = 8.u, bottom = 8.u), verticalArrangement = Arrangement.spacedBy(4.u)) {
            Text(noteSubline(note), style = T.src)
            // Bounded (about 8 lines, scrolls inside) so the error and the buttons below it never leave the screen; locked while a save is out.
            Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                Field(text, { text = it; problem = null }, hint = "Note", label = "Note text", acceptInput = !busy)
            }
            val say = if (over) "$length characters, over the $NOTE_MAX limit. Shorten it." else problem
            if (say != null) Text(say, style = ST.step, color = M.text2, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(M.p)) {
            MButton("Save", Kind.Commit, Modifier.weight(1.6f), enabled = !over && length > 0 && !busy) { run("Not saved") { onSave(text.trim()) } }
            MButton("Delete", Kind.Secondary, Modifier.weight(0.8f), enabled = !busy) { run("Not deleted") { onDelete() } }
        }
    }
}
