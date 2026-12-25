package world.mappls.sample

import android.app.Application
import kotlinx.coroutines.CancellationException
import world.mappls.sdk.LatLng
import world.mappls.sdk.MapplsClient
import world.mappls.sdk.MapplsConfig
import world.mappls.sdk.MapplsException
import world.mappls.sdk.Polyline6
import world.mappls.sdk.Route
import world.mappls.sdk.RouteRequest

class MeetApp : Application() {
    val client by lazy { MapplsClient(MapplsConfig(apiKey = BuildConfig.MAPPLS_KEY, bundleId = packageName)) }

    /** What the 3D screen shows. Null after the system ended the process: that screen then closes itself. */
    var trip: Trip? = null

    private val legs = object : LinkedHashMap<Pair<LatLng, LatLng>, Leg>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Pair<LatLng, LatLng>, Leg>) = size > 24
    }

    /** One person's way to a place, asked for once: flicking between places repeats no request. */
    suspend fun leg(from: LatLng, to: LatLng): Leg {
        legs[from to to]?.let { return it }
        val route = client.routes.directions(RouteRequest(origin = from, destination = to)).routes.firstOrNull()
            ?: throw MapplsException(code = "no_route", message = "No route between these points")
        val points = Polyline6.decode(route.geometry)
        val leg = Leg(route, Track(points.ifEmpty { listOf(from, to) }))
        legs[from to to] = leg
        return leg
    }
}

/** A route together with its decoded line. */
class Leg(val route: Route, val track: Track)

class Trip(val you: Spot, val friend: Spot, val candidates: List<Candidate>, var selected: Int)

/** Runs [block] and hands back what went wrong instead of throwing. A cancelled coroutine still ends. */
suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

/** What a person can do about it, in one sentence. */
fun Throwable.friendly(): String {
    val e = this as? MapplsException ?: return "Something went wrong. Please try again."
    return when {
        e.isNetwork -> "You're offline. Check your connection and try again."
        e.code == "no_route" || e.code == "out_of_coverage" -> "There's no road between these places."
        e.code == "rate_limited" && e.details?.get("period") == "month" -> "This app has used up its map requests for the month."
        e.code == "rate_limited" -> "Too many requests at once. Try again in ${e.retryAfterS ?: 5} seconds."
        e.code == "unauthorized" || e.code == "forbidden" -> "The Mappls key was refused. Check MAPPLS_KEY in gradle.properties."
        e.code == "unavailable" || e.code == "internal" -> "Mappls World is busy right now. Try again in a moment."
        e.code == "not_found" || e.code == "bad_request" -> "Couldn't find that place."
        else -> e.message
    }
}
