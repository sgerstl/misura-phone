package com.misura.core.agent

import java.net.URLEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Without [mode], Maps' route preview (a card's Directions button: the owner is looking). With [mode], Maps starts navigation from where
 * the phone is now, but only once the phone is unlocked (1 Dec log: locked, Maps stays on the route); a preview without an origin could start at an old place
 * (owner 1 Dec: route from home while away). Without a place id keep the original Maps link.
 */
fun directionsUrl(place: PlaceFact, mode: String? = null, navigate: Boolean = true): String? {
    if (place.id.isBlank()) return place.mapsUri
    fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    val go = mode?.let { "&travelmode=${encode(it)}" + if (navigate) "&dir_action=navigate" else "" }.orEmpty()
    return "https://www.google.com/maps/dir/?api=1&destination=${encode(place.label)}&destination_place_id=${encode(place.id)}$go"
}
private val MODES = listOf("walking", "driving", "bicycling", "transit")
/** Ways of travel the phone's own navigation guides; transit stays with the Maps app. */
private val GUIDED = setOf("walking", "bicycling", "driving")

/** What the phone's own navigation made of a start. */
sealed interface GuideStart {
    data object Started : GuideStart
    /** Not on this phone or not set up (no key, terms not accepted): Maps takes over. */
    data class Unavailable(val why: String) : GuideStart
    /** It tried and failed (no route, no location): said as it is, never covered by Maps. */
    data class Failed(val why: String) : GuideStart
}

/**
 * Turn-by-turn on the phone itself, with its own voice, running after the conversation ends: Maps only navigates on an unlocked
 * phone (1 Dec log), and the phone stays in the pocket.
 */
interface Guide {
    suspend fun start(place: PlaceFact, mode: String): GuideStart
    /** True when navigation was running. */
    suspend fun stop(): Boolean
    /** Where a running navigation stands (next turn, distance and time left), or null when none runs. */
    suspend fun status(): String? = null
}

/** Only the session's find_places facts can name a navigation destination. */
class Directions(
    private val open: (String) -> Unit, private val places: Map<String, PlaceFact> = emptyMap(), private val guide: Guide? = null,
    /** Minutes from where the phone is now to a place for each way of travel, or null when they can't be had (no location, no Google). */
    private val times: (suspend (PlaceFact) -> Map<String, Int>?)? = null,
) : Tool {
    override val spec = ToolSpec("directions", "Navigate to a place from this session's find_places results. placeId = its returned id. " +
        "mode = walking, driving, bicycling or transit, from what the user said or what you know about them; without mode it returns the travel time for each way instead, so the user can choose. " +
        "preview = true only shows the route in Maps (the user asked to see or look at it), never starts navigation; " +
        "stop = true (no place) ends navigation; status = true (no place) says where a running navigation stands.",
        schema("placeId" to "string", "mode" to "string", "preview" to "boolean", "stop" to "boolean", "status" to "boolean"))
    internal fun withPlaces(facts: Map<String, PlaceFact>) = Directions(open, facts, guide, times)
    private fun place(args: JsonObject) = (args["placeId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { places[it] }
    private fun mode(args: JsonObject) = (args["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()?.takeIf { it in MODES }
    private fun stop(args: JsonObject) = (args["stop"] as? JsonPrimitive)?.content == "true"
    private fun status(args: JsonObject) = (args["status"] as? JsonPrimitive)?.content == "true"
    private fun preview(args: JsonObject) = (args["preview"] as? JsonPrimitive)?.content == "true"
    // The label is written before the outcome is known; the summary says what happened (Codex: never "Navigating" when Maps got it).
    override fun label(args: JsonObject) = if (stop(args)) "Stopping navigation" else if (status(args)) "Checking navigation" else "Directions: ${mode(args) ?: "directions"} to ${place(args)?.label ?: "place"}"
    override fun summary(result: JsonObject): String? = when {
        result.containsKey("navigating") -> "Navigating"
        result.containsKey("sent") -> "Sent to Maps"
        result.containsKey("shown") -> "Route shown in Maps"
        else -> null
    }
    override suspend fun run(args: JsonObject): JsonObject {
        if (stop(args)) return buildJsonObject { put("stopped", if (guide?.stop() == true) "navigation ended" else "no navigation was running") }
        if (status(args)) return buildJsonObject { put("navigation", guide?.status() ?: "no navigation is running") }
        val mode = mode(args)
        val place = place(args)
        val url = place?.let { directionsUrl(it, mode) }
        if (place == null || url == null) return buildJsonObject { put("error", "placeId must come from this session's find_places results") }
        // Seeing a route is not going there (baseline 4 Dec: "show me the walking route" started navigation 3 of 3).
        if (preview(args)) return buildJsonObject {
            runCatching { open(directionsUrl(place, mode, navigate = false)!!) }.exceptionOrNull()
                ?.let { put("error", (it as? SecurityException)?.message ?: "Maps could not be opened") }
                ?: put("shown", "Maps shows the route preview; navigation did not start")
        }
        if (mode == null) {
            // Nobody can choose between walking and the tram without knowing how long each takes (owner, 1 Dec): the times, not an error.
            val t = times?.invoke(place)?.takeIf { it.isNotEmpty() }
            return buildJsonObject {
                if (t == null) put("error", "mode is required: walking, driving, bicycling or transit; ask the user if you don't know")
                else putJsonObject("travelTimes") { MODES.forEach { m -> t[m]?.let { put(m, "$it min") } } }
            }
        }
        val own = if (mode in GUIDED) guide?.start(place, mode) else null
        return buildJsonObject {
            when (own) {
                GuideStart.Started -> put("navigating", "the phone is navigating; its voice says the turns on the headphones and keeps going after this conversation; directions with stop = true ends it")
                is GuideStart.Failed -> put("error", "navigation did not start: ${own.why}")
                // Sent is not navigating: Maps starts navigation only on an unlocked phone, and Misura can't see what it did (1 Dec log).
                is GuideStart.Unavailable, null -> runCatching { open(url) }.exceptionOrNull().let { e ->
                    // A policy refusal (protected handler) keeps its own line; anything else stays generic.
                    // Maps took over: the phone's own guidance to an older place must not keep talking (Codex P2).
                    if (e == null) { guide?.stop(); put("sent", "Maps has the route; Misura cannot see whether navigation started (Maps starts it only on an unlocked phone)") }
                    else put("error", (e as? SecurityException)?.message ?: "Maps could not be opened")
                }
            }
        }
    }
}
