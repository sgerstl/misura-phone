package com.misura.phone.brain

import android.content.SharedPreferences
import com.misura.core.agent.NOTE
import com.misura.core.agent.NOTE_VIA
import com.misura.core.agent.Tool
import com.misura.core.agent.ToolSpec
import com.misura.core.agent.schema
import com.misura.phone.store.StorageCipher
import com.misura.phone.store.privateString
import com.misura.phone.store.putSecret
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Key in the "brain" prefs; "notes" belongs to [Remember]. */
const val NOTEBOOK_KEY = "notebook"
/** A note is one or two short sentences; longer text is refused, never cut. */
const val NOTE_MAX = 400
private const val DUPLICATE_WINDOW_MS = 2 * 60_000L
private const val PROJECT_MAX = 80
private const val FIND_MAX = 20

/** [origin] is "voice" or "typed": how the owner's words reached Misura. */
@Serializable data class Note(val id: String, val created: Long, val edited: Long, val text: String, val origin: String, val project: String? = null)

/**
 * The owner's notebook: what they asked Misura to keep ("make a note of that idea"). One encrypted JSON list in the "brain" prefs, written only
 * through [putSecret], so a note is never stored in plain text and a save that was not confirmed is reported as not saved.
 * Every change reads, edits and writes under one lock: two sessions saving at once keep both notes.
 */
class Notebook(private val prefs: SharedPreferences, private val clock: () -> Long, private val cipher: StorageCipher = StorageCipher.shared,
    /** Test seam: runs between a first read's "nothing cached" check and its load. */ private val afterCacheMiss: () -> Unit = {}) {
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val list = ListSerializer(Note.serializer())
    /** The last list the store CONFIRMED (read from it once, then set by every commit that returned true): a write that was not confirmed never shows, so a row stays, an old text stays and a retry acts on the real state. */
    @Volatile private var confirmed: List<Note>? = null

    /** Every note, oldest first; null = the store holds something that can't be read (nothing is changed then). */
    fun all(): List<Note>? {
        confirmed?.let { return it }
        // The first read and every change publish under [state]: a read cannot slip in between a change's write and its confirmation and cache an unconfirmed note.
        return synchronized(state) {
            confirmed?.let { return@synchronized it }
            afterCacheMiss()
            val stored = prefs.privateString(NOTEBOOK_KEY, cipher)
            val read = if (stored == null) { if (prefs.contains(NOTEBOOK_KEY)) return@synchronized null else emptyList() }
            else runCatching { json.decodeFromString(list, stored) }.getOrNull() ?: return@synchronized null
            confirmed = read
            read
        }
    }
    private val state = Any()

    private fun save(notes: List<Note>) = prefs.putSecret(NOTEBOOK_KEY, json.encodeToString(list, notes), cipher).also { if (it) confirmed = notes }

    /** The saved note, or the one already saved from the same words within 2 minutes (a retried or repeated save); null = not saved. */
    suspend fun add(text: String, origin: String, project: String?): Note? = lock.withLock { synchronized(state) {
        val notes = all() ?: return@synchronized null
        val now = clock()
        val words = text.trim()
        notes.firstOrNull { now - it.created < DUPLICATE_WINDOW_MS && it.text.trim().equals(words, ignoreCase = true) }?.let { return@synchronized it }
        val note = Note(UUID.randomUUID().toString(), now, now, words, origin, project?.trim()?.takeIf { it.isNotEmpty() })
        if (save(notes + note)) note else null
    } }

    suspend fun edit(id: String, text: String): Boolean = lock.withLock { synchronized(state) {
        val notes = all() ?: return@synchronized false
        if (notes.none { it.id == id }) return@synchronized false
        save(notes.map { if (it.id == id) it.copy(text = text.trim(), edited = clock()) else it })
    } }

    suspend fun delete(id: String): Boolean = lock.withLock { synchronized(state) {
        val notes = all() ?: return@synchronized false
        if (notes.none { it.id == id }) return@synchronized false
        save(notes.filterNot { it.id == id })
    } }

    /** Case-insensitive match on text or project, newest first. */
    fun find(query: String): List<Note> = all().orEmpty().matching(query)
}

/** The notes whose text or project contains [query] (blank = all), newest first: one rule for the tool's find and the Notes screen's search. */
fun List<Note>.matching(query: String): List<Note> {
    val q = query.trim()
    return filter { q.isEmpty() || it.text.contains(q, ignoreCase = true) || it.project?.contains(q, ignoreCase = true) == true }.sortedByDescending { it.created }
}

/**
 * Keeps, finds, changes and deletes notes. Changes run only when the owner asked for them in their own words ([ownerRequest]: code asks
 * an isolated model call before [run]); a find is a read. Its text may come from the whole conversation, so it is not [userOnly].
 */
class NoteTool(private val notebook: Notebook) : Tool {
    override val app = NOTE
    override val ownerRequest = true
    override val spec = ToolSpec(
        "note",
        "Keep, find, change or delete the owner's notes. Use it only when the owner asks to note, save or drop something, or to find or change a note. text = one short, precise note in plain words, from what the owner asked to keep (the conversation can be the source); no preamble, no filler; at most two sentences. If it is unclear which point the owner means, ask one short question instead. When the owner asks you to remember something and remember is not available, save it as a note and say: Saved as a note. project = a project name only if the owner named one.",
        schema("action" to "string", "text" to "string", "project" to "string", "id" to "string", "query" to "string", required = listOf("action")),
    )
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    override fun ownerAction(args: JsonObject) = args.s("action")?.takeIf { it in setOf("add", "edit", "delete") }
    override fun label(args: JsonObject) = when (args.s("action")) {
        "add" -> "Noting: ${args.s("text") ?: "?"}"
        "edit" -> "Editing a note"
        "delete" -> "Deleting a note"
        else -> "Looking in notes"
    }
    override fun summary(result: JsonObject) = result.s("noted")?.let { "Noted: $it" } ?: result.s("deleted")?.let { "Deleted a note" }
        ?: (result["notes"] as? kotlinx.serialization.json.JsonArray)?.let { if (it.isEmpty()) "No notes found" else "${it.size} found" }

    private fun error(msg: String) = buildJsonObject { put("error", msg) }
    private val unreadable = "notes temporarily unreadable; nothing changed"
    private val notSaved = "not saved: the note could not be stored securely; nothing changed"

    override suspend fun run(args: JsonObject): JsonObject {
        val action = args.s("action") ?: return error("note needs an action: add, find, edit or delete")
        if (notebook.all() == null) return error(unreadable)
        val text = args.s("text")
        if (action in setOf("add", "edit")) {
            if (text == null) return error("note $action needs text")
            if (text.length > NOTE_MAX) return error("text is ${text.length} characters, over the $NOTE_MAX limit: nothing saved. Say it shorter, in at most two sentences.")
        }
        return when (action) {
            "add" -> {
                val via = if (args.s(NOTE_VIA) == "voice") "voice" else "typed"
                val note = notebook.add(text!!, via, args.s("project")?.take(PROJECT_MAX)) ?: return error(if (notebook.all() == null) unreadable else notSaved)
                buildJsonObject { put("noted", note.text); put("id", note.id) }
            }
            "find" -> buildJsonObject {
                put("notes", buildJsonArray { notebook.find(args.s("query").orEmpty()).take(FIND_MAX).forEach { n ->
                    add(buildJsonObject { put("id", n.id); put("text", n.text); n.project?.let { put("project", it) } }) } })
            }
            "edit" -> {
                val id = args.s("id") ?: return error("note edit needs the id")
                if (notebook.all()!!.none { it.id == id }) return error("no note with that id")
                if (!notebook.edit(id, text!!)) return error(notSaved)
                buildJsonObject { put("noted", text); put("id", id) }
            }
            "delete" -> {
                val id = args.s("id") ?: return error("note delete needs the id")
                if (notebook.all()!!.none { it.id == id }) return error("no note with that id")
                if (!notebook.delete(id)) return error(notSaved)
                buildJsonObject { put("deleted", id) }
            }
            else -> error("note action must be add, find, edit or delete")
        }
    }
}
