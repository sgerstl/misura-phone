package com.misura.phone.hands

import android.content.SharedPreferences
import com.misura.core.exec.HandResult
import com.misura.core.exec.OperationHand
import com.misura.core.task.Payload
import com.misura.phone.hidden.DisplaySession
import com.misura.phone.hidden.HiddenInput
import com.misura.phone.hidden.ScreenReader
import com.misura.phone.hidden.ShizukuBridge
import com.misura.phone.hidden.ShizukuHiddenScreen
import com.misura.phone.hidden.count
import com.misura.phone.hidden.hiddenOperation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The channel of a message typed in an app by [UseApp] and stopped right before its Send tap. */
const val APP_SEND = "app_send"
/** Button words that send a message (the only commit word a prepared message may carry; pay, book, delete keep their own card). */
private val SEND_WORDS = setOf("send", "senden", "absenden")
fun isSendWord(label: String) = commitWord(label) in SEND_WORDS

/**
 * Hidden screens that hold a message typed and stopped right before Send, one per prepared message, until its Send is pressed or it
 * runs out. Kept apart from [UseApp]'s one parked screen, so another run in another app does not close it. A screen is valid only
 * until [deadline] and while nothing else opened its app ([invalid] is set at once, before the screen is closed later): the Send
 * of a task whose screen is gone fails visibly, nothing is sent, and nothing is typed again.
 */
class PreparedScreens(private val hidden: ShizukuHiddenScreen, private val log: (String) -> Unit = {}) {
    /** [typed] = the words the run typed itself (null = it found them there: the owner's, never cleared); [name] at [whoAt] = the chat. */
    class Held(val s: DisplaySession, val pkg: String, val deadline: Long, val typed: String? = null, val name: String = "", val whoAt: List<Int> = emptyList()) { @Volatile var invalid = false; @Volatile var taken = false }
    private val held = HashMap<String, Held>() // under this
    @Synchronized fun add(park: String, h: Held) { held[park] = h }
    @Synchronized fun holds(s: DisplaySession) = held.values.any { it.s === s }
    /** The waiting screen for [park], to look at only (tests read where the chat's title stands). */
    @Synchronized internal fun screenOf(park: String): DisplaySession? = held[park]?.s
    /**
     * Takes the screen for [park] for a send; the caller closes it ([close] lets it go). It stays listed while taken, so the app being
     * opened elsewhere still voids it right up to the tap (Codex P1); only its closing is left to the sender.
     */
    @Synchronized fun take(park: String): Held? = held[park]?.takeIf { !it.taken }?.also { it.taken = true }
    /** A reservation whose task could not be made: forgotten, the run's own ending closes its screen (Codex re-check P2). */
    @Synchronized fun forget(park: String) { held.remove(park) }
    /** Something else needs [pkg] (another run, open_app, a hidden send, the user): its screens are void now, closed when the lease allows. */
    fun invalidate(pkg: String): List<Held> = synchronized(this) { held.filterValues { it.pkg == pkg }.onEach { it.value.invalid = true }.filterValues { !it.taken }.also { m -> m.keys.forEach(held::remove) }.values.toList() }
    /** Screens past their deadline and not being sent from: taken out to be closed. */
    @Synchronized fun expired(now: Long): List<Held> = held.filterValues { it.deadline <= now && !it.taken }.also { m -> m.keys.forEach(held::remove) }.values.toList()
    /**
     * Lets the screen go. Unless the Send was tapped ([sent]), the typed words are taken out of the field first: apps keep a chat's
     * draft, and words left there could go out by accident later (walk 3 Dec). Only words the run typed itself, in the only field holding
     * exactly them, on a screen still showing the app and the same chat, are taken out; anything else is left as it is. Off the caller's
     * thread where the caller is not already on it.
     */
    suspend fun close(h: Held, why: String, sent: Boolean = false) {
        synchronized(this) { held.entries.removeAll { it.value === h } }
        withContext(NonCancellable + Dispatchers.Default) {
            val cleared = !sent && runCatching { clearOurs(h) }.getOrDefault(false)
            log("use_app ${h.pkg}: prepared screen closed why=$why${if (sent) "" else " cleared=$cleared"}")
            runCatching { hidden.close(h.s) }
        }
    }
    private suspend fun clearOurs(h: Held): Boolean {
        val text = h.typed ?: return false
        if (com.misura.phone.access.AppAccess.refusal(h.pkg) != null) return false // a blocked app is not read or touched (Codex re-check)
        if (ScreenReader.root(h.s.displayId)?.packageName?.toString() != h.pkg) return false
        val lines = flatten(ScreenReader.read(h.s) ?: return false, UseApp.W, UseApp.H, max = Int.MAX_VALUE)
        if (lines.none { !it.editable && it.isTitle(h.name, h.whoAt) }) return false
        val field = lines.filter { it.editable && it.text.isNotBlank() }.singleOrNull()?.takeIf { it.text == text } ?: return false
        return HiddenInput.setTextAt(h.s, field.bounds, "")
    }
    internal suspend fun closeAll() = synchronized(this) { held.values.toList().also { held.clear() } }.forEach { close(it, "released") }
}

/**
 * Sends a message [UseApp] typed and stopped before Send: presses that same Send control on that same hidden screen, once. No model
 * call, no hand round, nothing typed again. Right before the tap the screen must still show the app, the chat's name where it stood ([isTitle]),
 * exactly the typed text in its only filled field, and the Send control where it stood; else nothing is pressed. After the tap a short
 * read-only look decides: the text left the field and one more bubble with it showed = sent; anything else = unknown (never pressed
 * again). The screen closes with the tap: the run that typed it is over.
 */
class AppSendHand(
    private val useApp: UseApp,
    private val evidence: SharedPreferences? = null,
    private val tap: suspend (DisplaySession, Int, Int) -> Boolean? = HiddenInput::tap,
    private val now: () -> Long = System::nanoTime,
) : OperationHand {
    override val operation get() = hiddenOperation
    override val id = "app_send"
    override val channel = APP_SEND
    override val lock = "hidden_screen"
    /** In-process evidence when no preferences were given (tests); the app passes preferences so a restart keeps it. */
    private val seen = java.util.concurrent.ConcurrentHashMap<String, String>()

    override suspend fun prepare(p: Payload): HandResult = HandResult.Prepared(p)
    override suspend fun cancel(attemptId: String) = HandResult.Unavailable("a sent message can't be recalled")

    override suspend fun commitAdmitted(attemptId: String, p: Payload): HandResult {
        val pkg = p["pkg"] ?: return HandResult.Failed("no app", dispatched = false)
        val park = p["park"] ?: return HandResult.Failed("no prepared screen", dispatched = false)
        val text = p["content"] ?: return HandResult.Failed("no text", dispatched = false)
        val screens = useApp.prepared
        val h = screens.take(park) ?: return HandResult.Failed("the app screen with the typed message closed; nothing was sent", dispatched = false)
        var tapped = false
        try {
            if (h.invalid || h.pkg != pkg) return HandResult.Failed("the app was opened elsewhere; nothing was sent", dispatched = false)
            if (h.deadline <= now()) return HandResult.Failed("the typed message waited too long; nothing was sent", dispatched = false)
            com.misura.phone.access.AppAccess.refusal(pkg)?.let { return HandResult.Failed(it, dispatched = false) }
            if (!ScreenReader.connected() || !ShizukuBridge.ready()) return HandResult.Failed("the hidden screen can't be used now; nothing was sent", dispatched = false)
            if (ScreenReader.userIsInApp(pkg)) return HandResult.Failed("you have the app open; nothing was sent", dispatched = false)
            // The prepared screen went dark with the phone while it waited (the hold is let go then): light it again, dim and still locked,
            // and give the app a moment to draw before reading it (phone, 4 Dec: every Send from the pocket failed here).
            useApp.wake(h.s)
            for (i in 0 until 20) { if (ScreenReader.root(h.s.displayId)?.packageName?.toString() == pkg) break; kotlinx.coroutines.delay(100) }
            if (ScreenReader.root(h.s.displayId)?.packageName?.toString() != pkg) return HandResult.Failed("another app is on the screen; nothing was sent", dispatched = false)
            val tree = ScreenReader.read(h.s) ?: return HandResult.Failed("the app's screen can't be read; nothing was sent", dispatched = false)
            val lines = flatten(tree, UseApp.W, UseApp.H, max = Int.MAX_VALUE)
            fun at(k: String) = p[k].orEmpty().split(',').mapNotNull { it.toIntOrNull() }
            val filled = lines.filter { it.editable && it.text.isNotBlank() }.map { it.text }
            if (filled != listOf(text)) return HandResult.Failed("the typed text changed; nothing was sent", dispatched = false)
            if (lines.none { !it.editable && it.isTitle(p["name"].orEmpty(), at("whoAt")) }) return HandResult.Failed("the chat changed; nothing was sent", dispatched = false)
            val control = lines.firstOrNull { !it.editable && it.words == p["control"] && it.bounds.toList() == at("at") }
                ?: return HandResult.Failed("the Send button moved; nothing was sent", dispatched = false)
            fun ours(n: com.misura.phone.hidden.UiNode) = !n.editable && n.text == text
            val before = tree.count(::ours)
            // The read took time: ownership and access are judged again right before the tap (Codex P1).
            if (h.invalid || ScreenReader.userIsInApp(pkg)) return HandResult.Failed("the app was opened elsewhere; nothing was sent", dispatched = false)
            com.misura.phone.access.AppAccess.refusal(pkg)?.let { return HandResult.Failed(it, dispatched = false) }
            val b = control.bounds
            tapped = true // from here the words may be out: they are never taken back
            when (tap(h.s, (b[0] + b[2]) / 2, (b[1] + b[3]) / 2)) {
                false -> { tapped = false; return HandResult.Failed("the Send tap did not go through; nothing was sent", dispatched = false) }
                null -> return HandResult.Uncertain("the Send tap was not confirmed")
                true -> Unit
            }
            // Read only, about 3 s by the clock (a slow read is not cut, but no new one starts after it; Codex P2): the text left the field and one more bubble shows it.
            val end = now() + LOOK_NS
            while (now() < end) {
                ScreenReader.read(h.s)?.let { t ->
                    val field = flatten(t, UseApp.W, UseApp.H, max = Int.MAX_VALUE).filter { it.editable }.map { it.text }
                    if (text !in field && t.count(::ours) > before) {
                        val e = "message shown in the chat, field empty"
                        evidence?.edit()?.putString(attemptId, e)?.commit() ?: seen.put(attemptId, e)
                        return HandResult.Ok(e)
                    }
                }
                delay(100)
            }
            return HandResult.Uncertain("tapped Send; the message was not seen in the chat")
        } finally { screens.close(h, if (tapped) "sent" else "not sent", sent = tapped) }
    }

    /** The screen closed with the tap, so a later check can only repeat what the tap's own look saw. Never presses anything. */
    private companion object { const val LOOK_NS = 3_000_000_000L }

    override suspend fun checkAdmitted(attemptId: String, p: Payload, dispatchedAt: Long): HandResult =
        (evidence?.getString(attemptId, null) ?: seen[attemptId])?.let { HandResult.Ok(it) } ?: HandResult.Uncertain("the app screen closed after the tap; can't look again")
}
