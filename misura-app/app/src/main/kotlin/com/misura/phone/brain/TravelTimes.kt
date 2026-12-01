package com.misura.phone.brain

import android.content.Context
import com.misura.core.agent.PlaceFact
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

/** Misura's ways of travel and the Routes API's names for them. */
private val ROUTES_MODES = mapOf("walking" to "WALK", "bicycling" to "BICYCLE", "transit" to "TRANSIT", "driving" to "DRIVE")

/**
 * Minutes from where the phone is now to a found place for each way of travel: one Routes API request per way, in parallel, through
 * the turn's own Google route (as find_places). Null without a location or Google access; a way with no route is left out.
 */
internal fun routedTravelTimes(app: Context, routesBase: String = "https://routes.googleapis.com"): suspend (PlaceFact) -> Map<String, Int>? = times@{ place ->
    val ctx = coroutineContext[ModelRouteContext] ?: return@times null
    if (!ctx.route.googleAvailable || place.id.isBlank()) return@times null
    val (lat, lng) = PhoneLocation.now(app) ?: return@times null
    val token = ctx.google.tokens.token() ?: return@times null
    val headers = googleHeaders(token, ctx.google.project) + ("X-Goog-FieldMask" to "routes.duration")
    coroutineScope {
        ROUTES_MODES.map { (mode, api) ->
            async {
                val body = buildJsonObject {
                    putJsonObject("origin") { putJsonObject("location") { putJsonObject("latLng") { put("latitude", lat); put("longitude", lng) } } }
                    putJsonObject("destination") { put("placeId", place.id) }
                    put("travelMode", api)
                }
                val (code, text) = runCatching { http("POST", "$routesBase/directions/v2:computeRoutes", headers, body.toString(), timeoutMs = 10_000) }.getOrNull() ?: return@async null
                if (code >= 400) null else routeMinutes(text)?.let { mode to it }
            }
        }.awaitAll().filterNotNull().toMap().ifEmpty { null }
    }
}

/** The first route's duration ("2198s") in whole minutes, rounded up; null when there is no route. */
internal fun routeMinutes(response: String): Int? = runCatching {
    val route = (Json.parseToJsonElement(response).jsonObject["routes"] as? JsonArray)?.firstOrNull() as? JsonObject
    val seconds = (route?.get("duration") as? JsonPrimitive)?.content?.removeSuffix("s")?.toDoubleOrNull()
    seconds?.let { maxOf(1, ceil(it / 60).toInt()) }
}.getOrNull()
