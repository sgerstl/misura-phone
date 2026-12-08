package com.misura.core.nextup

import com.misura.core.shortcut.LinkTemplate
import com.misura.core.shortcut.Target
import com.misura.core.shortcut.callHost
import com.misura.core.shortcut.uri
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.ceil

/** A calendar event as the reader hands it over (all-day, declined and others' calendars already dropped). */
data class CalEvent(val id: Long, val title: String, val location: String, val description: String, val begin: Long, val end: Long)

enum class NextKind { TRAIN, FLIGHT, CAR, CALL, PLACE }

sealed interface NextOpen {
    data class Link(val target: Target) : NextOpen
    data class Event(val id: Long) : NextOpen
}

/** What the tile shows. [progress] is 0..1 and only set while [onTheWay]. */
data class NextUp(
    val eventId: Long, val begin: Long, val kind: NextKind, val onTheWay: Boolean,
    val label: String, val title: String, val detail: String, val progress: Float?,
    val action: String, val open: NextOpen, val fallbackPkg: String?,
)

const val LOOK_BACK_MS = 12 * 3_600_000L
const val LOOK_AHEAD_MS = 24 * 3_600_000L

private const val MIN = 60_000L
private const val DB_PKG = "de.hafas.android.db"
private const val BROKEN_END_MS = 30 * MIN

private val TRAIN_PHRASES = listOf("train to ", "zug nach ")
private val FLIGHT_PHRASES = listOf("flight to ", "flug nach ")
private val CAR_PHRASES = listOf("car rental", "rental car", "mietwagen")
private val TRAIN_NUMBER = Regex("\\b(ICE|IC|EC|EN|RE|RB|IR|RJ|NJ|TGV|FR|EST)\\s?\\d{1,5}\\b")
private val TRAIN_BRAND = Regex("\\b(ICE|TGV|EST)\\s?\\d{1,5}\\b")
private val FLIGHT_NUMBER = Regex("\\b([A-Z]{2}|[A-Z][0-9]|[0-9][A-Z])\\s?\\d{1,4}\\b")
private val TRAIN_WORD = Regex("\\b(train|zug)\\b", RegexOption.IGNORE_CASE)
private val FLIGHT_WORD = Regex("\\b(flight|flug)\\b", RegexOption.IGNORE_CASE)
private val URL = Regex("https?://[^\\s<>\"]+")
private val ARROW = Regex("→|->")

private fun String.startsWithAny(phrases: List<String>) = phrases.firstOrNull { trimStart().startsWith(it, ignoreCase = true) }

private fun trainNumber(e: CalEvent) = TRAIN_NUMBER.find(e.title)?.value ?: TRAIN_NUMBER.find(e.location)?.value
private fun trainBrand(e: CalEvent) = TRAIN_BRAND.containsMatchIn(e.title) || TRAIN_BRAND.containsMatchIn(e.location)
private fun flightNumber(e: CalEvent) = FLIGHT_NUMBER.find(e.title)?.value

private fun callUrl(e: CalEvent): String? =
    listOf(e.location, e.description).asSequence()
        .flatMap { text -> URL.findAll(text).map { it.value.trimEnd('.', ',', ';', ')', ']', '>') } }
        .firstOrNull { callHost(it) != null }

private fun isPlace(e: CalEvent): Boolean {
    val l = e.location.trim()
    return !l.startsWith("http://", true) && !l.startsWith("https://", true) && l.any { it.isLetter() } && l.any { it.isDigit() }
}

/** The kind of thing this event is, or null when it is nothing the tile helps with. Trip words/phrasings (train or a 3-letter rail brand + number, flight, car), then call, place. A 2-letter code + number never makes a trip alone. */
fun classify(e: CalEvent): NextKind? = when {
    e.title.startsWithAny(TRAIN_PHRASES) != null || TRAIN_WORD.containsMatchIn(e.title) || trainBrand(e) -> NextKind.TRAIN
    e.title.startsWithAny(FLIGHT_PHRASES) != null || FLIGHT_WORD.containsMatchIn(e.title) -> NextKind.FLIGHT
    e.title.startsWithAny(CAR_PHRASES) != null -> NextKind.CAR
    callUrl(e) != null -> NextKind.CALL
    isPlace(e) -> NextKind.PLACE
    else -> null
}

private fun NextKind.isTrip() = this == NextKind.TRAIN || this == NextKind.FLIGHT || this == NextKind.CAR
private fun NextKind.leadMs() = when (this) {
    NextKind.TRAIN -> 120 * MIN; NextKind.FLIGHT -> 180 * MIN; NextKind.CAR -> 60 * MIN; NextKind.CALL -> 10 * MIN; NextKind.PLACE -> 60 * MIN
}
private fun NextKind.rank() = if (isTrip()) 0 else if (this == NextKind.CALL) 1 else 2

private fun CalEvent.validEnd() = end > begin

/** Window end: trips and calls until their end, car and place until start; an invalid end counts as start + 30 min. */
private fun until(e: CalEvent, kind: NextKind): Long = when (kind) {
    NextKind.CAR, NextKind.PLACE -> e.begin
    else -> if (e.validEnd()) e.end else e.begin + BROKEN_END_MS
}

private fun fmt(ms: Long, zone: ZoneId) = DateTimeFormatter.ofPattern("HH:mm").withZone(zone).format(Instant.ofEpochMilli(ms))
private fun minutesCeil(ms: Long) = ceil(ms / MIN.toDouble()).toLong()
private fun inMin(begin: Long, now: Long) = if (begin <= now) "now" else "in ${minutesCeil(begin - now)} min"

private fun destination(e: CalEvent, kind: NextKind): String {
    val phrases = when (kind) { NextKind.TRAIN -> TRAIN_PHRASES; NextKind.FLIGHT -> FLIGHT_PHRASES; else -> emptyList() }
    e.title.startsWithAny(phrases)?.let { return e.title.trimStart().drop(it.length).trim() }
    ARROW.find(e.title)?.let { return e.title.substring(it.range.last + 1).trim() }
    return e.title.trim()
}

private fun timeLeft(ms: Long): String {
    val m = minutesCeil(ms); val h = m / 60; val r = m % 60
    return when { h == 0L -> "$m min left"; r == 0L -> "$h h left"; else -> "$h h $r min left" }
}

private fun build(e: CalEvent, kind: NextKind, now: Long, installed: Set<String>, zone: ZoneId): NextUp {
    val onTheWay = kind.isTrip() && kind != NextKind.CAR && e.validEnd() && now >= e.begin && now < e.end
    val location = e.location.trim()
    val navigate = Target.Link(LinkTemplate.MAPS_NAV, location).takeIf { LinkTemplate.MAPS_NAV.uri(location) != null }
    val eventOpen = "Open event" to NextOpen.Event(e.id)
    var fallback: String? = null

    val (action, open) = when (kind) {
        NextKind.TRAIN -> if (DB_PKG in installed) {
            fallback = DB_PKG; "Open trip" to NextOpen.Link(Target.Link(LinkTemplate.DB_JOURNEYS, ""))
        } else eventOpen
        NextKind.FLIGHT -> eventOpen
        NextKind.CAR, NextKind.PLACE -> if (navigate != null) "Navigate" to NextOpen.Link(navigate) else eventOpen
        NextKind.CALL -> "Join" to NextOpen.Link(Target.Link(LinkTemplate.CALL_JOIN, callUrl(e)!!))
    }

    val label = when {
        onTheWay -> "On the way"
        kind.isTrip() -> "Next · " + kind.name.lowercase()
        else -> "Next · " + fmt(e.begin, zone)
    }
    val title = if (kind.isTrip()) {
        val number = when (kind) { NextKind.TRAIN -> trainNumber(e); NextKind.FLIGHT -> flightNumber(e); else -> null }
        (if (number != null) "$number " else "") + fmt(e.begin, zone) + " → " + (if (kind == NextKind.CAR) e.title.trim() else destination(e, kind))
    } else e.title
    val detail = when {
        onTheWay -> "arrives ${fmt(e.end, zone)} · ${timeLeft(e.end - now)}"
        kind == NextKind.TRAIN || kind == NextKind.FLIGHT ->
            if (location.isEmpty()) inMin(e.begin, now) else "$location · ${inMin(e.begin, now)}"
        kind == NextKind.CALL -> "${callHost(callUrl(e)!!)} · ${inMin(e.begin, now)}"
        else -> location
    }
    val progress = if (onTheWay) ((now - e.begin).toDouble() / (e.end - e.begin)).toFloat() else null
    return NextUp(e.id, e.begin, kind, onTheWay, label, title, detail, progress, action, open, fallback)
}

/** The one event to show now, or null. Open windows only; the earliest upcoming wins (same minute: trip, then call, then place), else the latest-started ongoing one. */
fun nextUp(events: List<CalEvent>, now: Long, installed: Set<String>, zone: ZoneId): NextUp? {
    val open = events.mapNotNull { e ->
        val kind = classify(e) ?: return@mapNotNull null
        if (now >= e.begin - kind.leadMs() && now < until(e, kind)) e to kind else null
    }
    val upcoming = open.filter { it.first.begin > now }
    val pick = if (upcoming.isNotEmpty()) upcoming.minWithOrNull(compareBy({ it.first.begin / MIN }, { it.second.rank() }, { it.first.begin }))
    else open.maxByOrNull { it.first.begin }
    return pick?.let { build(it.first, it.second, now, installed, zone) }
}
