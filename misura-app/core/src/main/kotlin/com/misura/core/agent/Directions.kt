package com.misura.core.agent

import java.net.URLEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Without [mode], Maps' route preview (a card's Directions button: the owner is looking). With [mode], Maps starts navigation from where
 * the phone is now, so it speaks the turns and the phone can stay in a pocket; a preview without an origin could start at an old place
 * (owner 1 Dec: route from home while away). Without a place id keep the original Maps link.
 */
fun directionsUrl(place: PlaceFact, mode: String? = null): String? {
    if (place.id.isBlank()) return place.mapsUri
    fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    val go = mode?.let { "&travelmode=${encode(it)}&dir_action=navigate" }.orEmpty()
    return "https://www.google.com/maps/dir/?api=1&destination=${encode(place.label)}&destination_place_id=${encode(place.id)}$go"
}
private val MODES = listOf("walking", "driving", "bicycling", "transit")

/** Only the session's find_places facts can name a navigation destination. */
class Directions(private val open: (String) -> Unit, private val places: Map<String, PlaceFact> = emptyMap()) : Tool {
    override val spec = ToolSpec("directions", "Start navigation in Maps to a place from this session's find_places results. placeId = its returned id. " +
        "mode = walking, driving, bicycling or transit, from what the user said or what you know about them; if you don't know, ask instead of calling.",
        schema("placeId" to "string", "mode" to "string", required = listOf("placeId", "mode")))
    internal fun withPlaces(facts: Map<String, PlaceFact>) = Directions(open, facts)
    private fun place(args: JsonObject) = (args["placeId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { places[it] }
    private fun mode(args: JsonObject) = (args["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()?.takeIf { it in MODES }
    override fun label(args: JsonObject) = "Maps: ${mode(args) ?: "directions"} to ${place(args)?.label ?: "place"}"
    override fun summary(result: JsonObject): String? = null
    override suspend fun run(args: JsonObject): JsonObject = buildJsonObject {
        val mode = mode(args)
        val url = place(args)?.let { directionsUrl(it, mode) }
        if (url == null) put("error", "placeId must come from this session's find_places results")
        else if (mode == null) put("error", "mode is required: walking, driving, bicycling or transit; ask the user if you don't know")
        else runCatching { open(url) }.exceptionOrNull().let { e ->
            // A policy refusal (protected handler) keeps its own line; anything else stays generic.
            if (e == null) put("ok", true) else put("error", (e as? SecurityException)?.message ?: "Maps could not be opened")
        }
    }
}
