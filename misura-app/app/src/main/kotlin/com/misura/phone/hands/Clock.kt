package com.misura.phone.hands

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.AlarmClock
import com.misura.core.agent.Tool
import com.misura.core.agent.ToolSpec
import com.misura.core.agent.schema
import com.misura.phone.access.AppAccess
import com.misura.phone.hidden.hiddenOperation
import com.misura.phone.notify.SessionAlerts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.Calendar
import kotlin.coroutines.coroutineContext

/** A checked request: what goes into the intent, nothing the model wrote unchecked. */
internal sealed interface ClockRequest {
    val label: String?
    data class Timer(val seconds: Int, override val label: String?) : ClockRequest
    /** [days] empty = once, at the next time the clock shows it; else repeats weekly ([Calendar] day numbers). */
    data class Alarm(val hour: Int, val minute: Int, val days: List<Int>, override val label: String?) : ClockRequest
}

private val DAYS = mapOf("SUN" to Calendar.SUNDAY, "MON" to Calendar.MONDAY, "TUE" to Calendar.TUESDAY, "WED" to Calendar.WEDNESDAY,
    "THU" to Calendar.THURSDAY, "FRI" to Calendar.FRIDAY, "SAT" to Calendar.SATURDAY)

/** Throws [IllegalArgumentException] with a line for the model when anything is off: numbers as text, mixed or unknown fields, out of range. */
internal fun parseClock(args: JsonObject): ClockRequest {
    fun int(key: String, range: IntRange): Int {
        val n = (args[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        require(n != null && n in range) { "$key must be a whole number from ${range.first} to ${range.last}" }
        return n
    }
    fun text(key: String): String? = args[key]?.let { requireNotNull((it as? JsonPrimitive)?.takeIf { p -> p.isString }) { "$key must be text" }.content }
    fun only(vararg keys: String) = (args.keys - keys.toSet() - setOf("action", "label", "more")).let { require(it.isEmpty()) { "fields that don't belong to this action: ${it.joinToString { k -> k.take(20) }}" } }
    args["more"]?.let { require((it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.booleanOrNull != null) { "more must be true or false" } }
    val label = text("label")?.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }?.trim()?.take(60)?.takeIf { it.isNotEmpty() }
    return when (text("action")) {
        "timer" -> { only("seconds"); ClockRequest.Timer(int("seconds", 1..86_400), label) }
        "alarm" -> {
            only("hour", "minute", "days")
            val days = text("days")?.let { d ->
                val names = d.split(',').map { it.trim().uppercase() }
                require(names.all { it in DAYS } && names.toSet().size == names.size) { "days must be different names out of MON,TUE,WED,THU,FRI,SAT,SUN" }
                names.map { DAYS.getValue(it) }.sorted()
            }.orEmpty()
            ClockRequest.Alarm(int("hour", 0..23), int("minute", 0..59), days, label)
        }
        else -> throw IllegalArgumentException("action must be timer or alarm")
    }
}

internal fun ClockRequest.intent(): Intent = when (this) {
    is ClockRequest.Timer -> Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds)
    is ClockRequest.Alarm -> Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute)
        .also { if (days.isNotEmpty()) it.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(days)) }
}.putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).also { i -> label?.let { i.putExtra(AlarmClock.EXTRA_MESSAGE, it) } }

/** The activity that handles [intent]: your default, else the only one. Null = none; an error line = several and no default. */
internal fun clockHandler(pm: PackageManager, intent: Intent): Result<ComponentName?> {
    val all = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).mapNotNull { it.activityInfo }.filter { it.exported }
        .map { ComponentName(it.packageName, it.name) }.distinct()
    if (all.isEmpty()) return Result.success(null)
    if (all.size == 1) return Result.success(all.single())
    // With several and no default the system answers with its own chooser, which is not one of them.
    val chosen = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.let { ComponentName(it.packageName, it.name) }
    return if (chosen in all) Result.success(chosen) else Result.failure(IllegalStateException("several clock apps can do this and none is the default"))
}

/**
 * Timers and alarms through Android's own AlarmClock contract, in any clock app, without driving its screen.
 * Android reports nothing back, so a hand-over is never called "set": code words the outcome ([doneLine]) and the agent refuses a second try in the same turn.
 * Only while you look at Misura: Android may silently drop a start from the background.
 */
class Clock(
    private val ctx: Context,
    /** Closes a hidden screen parked on the clock app; runs under the hidden operation lease. */
    private val closeParked: suspend (String) -> Unit = {},
    private val looking: () -> Boolean = { SessionAlerts.userIsLooking(ctx) },
    private val refusal: (String) -> String? = { AppAccess.refusal(it) },
    private val start: (Intent) -> Unit = ctx::startActivity,
    private val leaseMs: Long = 5_000,
) : Tool {
    override val spec = ToolSpec("clock",
        "Hand a new timer or alarm to the phone's clock app. action=timer: seconds (1-86400). action=alarm: hour (0-23) and minute; it rings the next time the clock shows that time. " +
            "days (like \"MON,WED\") only when the user wants it repeated every week. Optional label. Not for an alarm on a date, tomorrow or a single weekday, for \"in 20 minutes\" alarms, " +
            "or for changing, listing or removing: use use_app for those. Set more=true when anything else of the user's request is left to do or to tell. Never call it twice for the same thing; nobody confirms it was set.",
        schema("action" to "string", "seconds" to "integer", "hour" to "integer", "minute" to "integer", "days" to "string", "label" to "string", "more" to "boolean", required = listOf("action")))

    override fun label(args: JsonObject) = when (val r = runCatching { parseClock(args) }.getOrNull()) {
        is ClockRequest.Timer -> "Timer, " + listOf(r.seconds / 3600 to "h", r.seconds / 60 % 60 to "min", r.seconds % 60 to "s").filter { it.first > 0 }.joinToString(" ") { "${it.first} ${it.second}" }
        is ClockRequest.Alarm -> "Alarm, %02d:%02d".format(java.util.Locale.ROOT, r.hour, r.minute)
        null -> "Asking Clock"
    }
    /** Null: the step keeps its label; the outcome is the line under it, so it isn't said twice. */
    override fun summary(result: JsonObject): String? = null
    override fun appFor(args: JsonObject): String? = runCatching { clockHandler(ctx.packageManager, parseClock(args).intent()).getOrNull()?.packageName }.getOrNull()
    override val handsOver get() = true
    override fun doneLine(result: JsonObject): String? = if (handed(result)) "Sent to Clock." else null
    override fun effectKey(args: JsonObject): String = runCatching { parseClock(args).toString() }.getOrDefault(args.toString())
    override fun effectApp(result: JsonObject): String? = (result["app"] as? JsonPrimitive)?.content?.takeIf { handed(result) }
    private fun handed(r: JsonObject) = (r["status"] as? JsonPrimitive)?.content == "attempted_unverified"
    private fun notStarted(why: String) = buildJsonObject { put("error", "not started: $why") }

    override suspend fun run(args: JsonObject): JsonObject {
        val request = try { parseClock(args) } catch (e: IllegalArgumentException) { return notStarted(e.message ?: "invalid arguments") }
        AppAccess.init(ctx)
        val intent = request.intent()
        val handler = clockHandler(ctx.packageManager, intent).getOrElse { return notStarted("${it.message}; ask the user to set a default clock app") }
            ?: return notStarted("no clock app takes this; use use_app")
        val pkg = handler.packageName
        refusal(pkg)?.let { return notStarted(it) }
        // The wait for another hand's lease is bounded. Taken inside the try: a cancellation can land after the lock is ours but before this call returns.
        val owner = Any()
        try {
            if (withTimeoutOrNull(leaseMs) { hiddenOperation.lock(owner) } == null && !hiddenOperation.holdsLock(owner)) return notStarted("another app task is running")
            closeParked(pkg)
            return withContext(Dispatchers.Main.immediate) {
                coroutineContext.ensureActive()
                refusal(pkg)?.let { return@withContext notStarted(it) }
                if (!looking()) return@withContext notStarted("Misura is not in front")
                try { start(intent.setComponent(handler)) }
                catch (e: ActivityNotFoundException) { return@withContext notStarted("the clock app did not take it") }
                catch (e: SecurityException) { return@withContext notStarted("the clock app refused it") }
                buildJsonObject { put("status", "attempted_unverified"); put("app", pkg); put("note", "Handed to the clock app. Not confirmed. Do not repeat it, not through use_app either.") }
            }
        } finally { if (hiddenOperation.holdsLock(owner)) hiddenOperation.unlock(owner) }
    }
}
