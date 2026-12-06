package com.misura.phone.nav

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import com.google.android.libraries.navigation.ArrivalEvent
import com.google.android.libraries.navigation.NavigationApi
import com.google.android.libraries.navigation.Navigator
import com.google.android.libraries.navigation.RoutingOptions
import com.google.android.libraries.navigation.Waypoint
import com.misura.core.agent.Guide
import com.misura.core.agent.GuideStart
import com.misura.core.agent.NextStep
import com.misura.core.agent.PlaceFact
import com.misura.core.agent.TurnNarrator
import com.misura.core.agent.spokenDistance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Turn-by-turn with Google's Navigation SDK, headless: no map, running in the SDK's own foreground service after the conversation ends.
 * Misura says the turns itself (the SDK's step feed through [TurnNarrator] and [NavVoice]; Google's voice is off): Google's voice was
 * silent while standing (1 Dec phone test) and the owner wants one voice. The conversation pauses while a turn is said (audio focus).
 */
class PocketGuide(private val app: Application) : Guide {
    private var nav: Navigator? = null
    /** Main thread only. Every start and stop moves it on, so a start that finishes after a newer start or a stop does nothing (Codex P1). */
    private var gen = 0
    private val voice by lazy { NavVoice(app) }
    private var narrator: TurnNarrator? = null
    private var going: String? = null
    private var mode = "walking"
    private var last: com.google.android.libraries.mapsplatform.turnbyturn.model.NavInfo? = null
    private val arrived = Navigator.ArrivalListener { e: ArrivalEvent ->
        if (e.isFinalDestination) { log("arrived"); val to = going; end(); to?.let { voice.say("You've arrived at $it.") } }
    }

    /** Main thread: the feed's handler. Speaks what the narrator says; keeps the latest for [status]. */
    fun onNavInfo(info: com.google.android.libraries.mapsplatform.turnbyturn.model.NavInfo) {
        last = info
        if (info.navState != com.google.android.libraries.mapsplatform.turnbyturn.model.NavState.ENROUTE) return
        // A new route may reuse step numbers: its turns are new (Codex P2). What waits to be said is dropped; what plays is not cut, and a
        // new route that goes on the same way is not said again (2 Dec walk: a reroute seconds after the start cut the first line off).
        if (info.routeChanged && going != null) narrator?.reroute(lastUnheard = voice.dropWaiting())
        val step = info.currentStep ?: return
        val after = info.remainingSteps?.firstOrNull { it.stepNumber != step.stepNumber }?.let { s -> s.stepNumber?.let { NextStep(it, s.fullInstructionText.orEmpty(), s.distanceFromPrevStepMeters) } }
        narrator?.next(step.stepNumber ?: return, step.fullInstructionText.orEmpty(), info.distanceToCurrentStepMeters,
            depart = step.maneuver == com.google.android.libraries.mapsplatform.turnbyturn.model.Maneuver.DEPART, road = step.fullRoadName, after = after)?.let { voice.say(it) }
    }

    private fun end() {
        nav?.let { it.stopGuidance(); it.clearDestinations(); runCatching { it.unregisterServiceForNavUpdates() } }
        narrator = null; going = null; last = null
        voice.clear()
    }

    private fun key() = runCatching {
        app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA).metaData?.getString("com.google.android.geo.API_KEY")
    }.getOrNull().orEmpty()

    /** The Navigator, or the reason there is none. Main thread: the SDK wants it there. */
    private suspend fun navigator(): Pair<Navigator?, String?> = nav?.let { it to null } ?: suspendCancellableCoroutine { c ->
        NavigationApi.getNavigator(app, object : NavigationApi.NavigatorListener {
            override fun onNavigatorReady(n: Navigator) { nav = n; n.addArrivalListener(arrived); if (c.isActive) c.resume(n to null) }
            override fun onError(code: Int) { if (c.isActive) c.resume(null to error(code)) }
        })
    }

    override suspend fun start(place: PlaceFact, mode: String): GuideStart = withContext(Dispatchers.Main) {
        if (key().isEmpty()) return@withContext GuideStart.Unavailable("no navigation key in this build")
        if (!NavigationApi.areTermsAccepted(app)) return@withContext GuideStart.Unavailable(TERMS)
        val g = ++gen
        val cached = nav != null
        val (n, why) = navigator()
        if (g != gen) return@withContext GuideStart.Failed("cancelled by a newer request")
        // Not set up (terms, key) falls back to Maps; anything else is a failure the owner hears about.
        if (n == null) log("navigator failed: ${why ?: "unknown"} (${conditions()})")
        if (n == null) return@withContext if (why == TERMS || why == KEY) GuideStart.Unavailable(why) else GuideStart.Failed(why ?: "navigation unavailable")
        n.setAudioGuidance(Navigator.AudioGuidance.SILENT)
        // Place ids only: a blank id, and on 7.9.1 even a lat/lng waypoint, comes back as NETWORK_ERROR (1 Dec, emulator and phone).
        val to = place.id.takeIf { it.isNotBlank() }?.let { id -> runCatching { Waypoint.builder().setPlaceIdString(id).setTitle(place.label).build() }.getOrNull() }
            ?: return@withContext GuideStart.Failed("this place has no Google place id")
        val travel = when (mode) { "bicycling" -> RoutingOptions.TravelMode.CYCLING; "driving" -> RoutingOptions.TravelMode.DRIVING; else -> RoutingOptions.TravelMode.WALKING }
        // ponytail: 30 s for a route; the agent's own call limit is the outer bound.
        val status = withTimeoutOrNull(30_000) {
            suspendCancellableCoroutine { c -> n.setDestination(to, RoutingOptions().travelMode(travel)).setOnResultListener { s -> if (c.isActive) c.resume(s) } }
        }
        // 5 Dec: two NETWORK_ERRORs on good Wi-Fi never reached Google; the next one says at which stage and under what (Astra review).
        log("route $status ($mode, ${if (cached) "cached" else "new"} navigator, place …${place.id.takeLast(6)}, ${conditions()})")
        if (g != gen) return@withContext GuideStart.Failed("cancelled by a newer request")
        when (status) {
            Navigator.RouteStatus.OK -> {
                voice.clear(); this@PocketGuide.mode = mode
                narrator = TurnNarrator.forMode(mode); going = place.label; last = null
                runCatching { n.registerServiceForNavUpdates(app.packageName, NavFeedService::class.java.name, 1) }
                n.startGuidance()
                if (n.isGuidanceRunning) GuideStart.Started else { end(); GuideStart.Failed("guidance did not start") }
            }
            null -> GuideStart.Failed("no route within 30 seconds; the phone may not know where it is yet")
            Navigator.RouteStatus.NO_ROUTE_FOUND -> GuideStart.Failed("no $mode route found")
            Navigator.RouteStatus.NETWORK_ERROR -> GuideStart.Failed("no connection")
            Navigator.RouteStatus.LOCATION_DISABLED, Navigator.RouteStatus.LOCATION_UNKNOWN -> GuideStart.Failed("the phone doesn't know where it is")
            else -> GuideStart.Failed("route ${status.name.lowercase()}")
        }
    }

    override suspend fun stop(): Boolean = withContext(Dispatchers.Main) {
        gen++
        val n = nav ?: return@withContext false
        val was = n.isGuidanceRunning
        end()
        log("stopped (was running: $was)")
        was
    }

    override suspend fun status(): String? = withContext(Dispatchers.Main) {
        val n = nav?.takeIf { it.isGuidanceRunning } ?: return@withContext null
        val info = last
        val next = info?.currentStep?.fullInstructionText?.takeIf { it.isNotBlank() }?.let { t -> "Next: $t" + (info.distanceToCurrentStepMeters?.let { " in ${spokenDistance(it)}" } ?: "") + "." }
        val left = n.currentTimeAndDistance?.let { td -> "${spokenDistance(td.meters)} and about ${maxOf(1, (td.seconds + 59) / 60)} minutes to ${going ?: "the destination"}." }
        listOfNotNull(next, left).joinToString(" ").ifEmpty { "Navigating to ${going ?: "the destination"}." }
    }

    /** Debug: one line in the navigation voice. */
    fun say(line: String) = voice.say(line)

    /** One line on the headphones only (never the phone's speaker), ducking whatever plays there. */
    fun sayOnHeadphones(line: String) = voice.say(line, headphonesOnly = true)

    /** Debug: puts the SDK's own position at [lat],[lng] (emulator), returning why not when there is no Navigator. */
    suspend fun simulateAt(lat: Double, lng: Double): String? = withContext(Dispatchers.Main) {
        val (n, why) = navigator()
        n?.simulator?.setUserLocation(com.google.android.gms.maps.model.LatLng(lat, lng)); why
    }

    /** Debug: walks the current route at [speed]x on the emulator. */
    fun simulate(speed: Float) {
        nav?.simulator?.simulateLocationsAlongExistingRoute(com.google.android.libraries.navigation.SimulationOptions().speedMultiplier(speed))
    }

    private fun error(code: Int) = when (code) {
        NavigationApi.ErrorCode.NOT_AUTHORIZED -> KEY
        NavigationApi.ErrorCode.TERMS_NOT_ACCEPTED -> TERMS
        NavigationApi.ErrorCode.NETWORK_ERROR -> "no connection"
        NavigationApi.ErrorCode.LOCATION_PERMISSION_MISSING -> "no location permission"
        else -> "navigation error $code"
    }

    private fun log(s: String) = Log.i("MisuraNav", s)
    /** Screen, network and location as the phone sees them now: no place, no position. */
    private fun conditions(): String {
        val screen = runCatching { (app.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).isInteractive }.getOrNull()
        val net = runCatching { (app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).let { cm ->
            cm.getNetworkCapabilities(cm.activeNetwork)?.let { c -> (if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) "wifi" else if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) "cellular" else "other") +
                (if (c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) " validated" else " not validated") } ?: "none" } }.getOrNull()
        val location = runCatching { (app.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager).isLocationEnabled }.getOrNull()
        return "screen ${if (screen == true) "on" else "off"}, network $net, location ${if (location == true) "on" else "off"}"
    }

    companion object {
        @Volatile var instance: PocketGuide? = null
        private const val TERMS = "Google's navigation terms not accepted on this phone yet"
        private const val KEY = "the navigation key is not allowed"
    }
}

/** Installs [PocketGuide] when the app starts (debug builds only; the provider has no data). */
class PocketGuideInit : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext as? Application ?: return false
        Guides.engine = PocketGuide(app).also { PocketGuide.instance = it }
        return true
    }
    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(u: Uri) = null
    override fun insert(u: Uri, v: ContentValues?) = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}

/** Shows Google's navigation terms once (debug; opened over adb with DUMP). The SDK starts no navigation before they are accepted. */
class NavTermsActivity : android.app.Activity() {
    override fun onCreate(b: android.os.Bundle?) {
        super.onCreate(b)
        if (NavigationApi.areTermsAccepted(application)) { Log.i("MisuraNav", "terms already accepted"); finish(); return }
        NavigationApi.showTermsAndConditionsDialog(this, "Misura", null) { accepted -> Log.i("MisuraNav", "terms accepted: $accepted"); finish() }
    }
}
