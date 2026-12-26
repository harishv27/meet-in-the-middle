package world.mappls.sample

import android.app.Application
import android.text.format.DateFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import world.mappls.sdk.LatLng
import world.mappls.sdk.MapplsClient
import world.mappls.sdk.MapplsConfig
import world.mappls.sdk.MapplsException
import world.mappls.sdk.Polyline6
import world.mappls.sdk.Route
import world.mappls.sdk.RouteRequest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

class MeetApp : Application() {
    val client by lazy { MapplsClient(MapplsConfig(apiKey = BuildConfig.MAPPLS_KEY, bundleId = packageName)) }

    /** What the 3D screen shows. Null after the system ended the process: that screen then closes itself. */
    var trip: Trip? = null

    override fun onCreate() {
        super.onCreate()
        clock24 = DateFormat.is24HourFormat(this)
    }

    private val legs = object : LinkedHashMap<Triple<LatLng, LatLng, Long?>, Leg>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Triple<LatLng, LatLng, Long?>, Leg>) = size > 48
    }

    /**
     * One person's way to a place, asked for once: flicking between places repeats no request.
     * With [arriveBy] it is the drive in that hour's traffic instead of now's.
     */
    suspend fun leg(from: LatLng, to: LatLng, arriveBy: Long? = null): Leg {
        val key = Triple(from, to, arriveBy)
        legs[key]?.let { return it }
        val route = client.routes.directions(RouteRequest(origin = from, destination = to, arriveBy = arriveBy?.let(::isoTime))).routes.firstOrNull()
            ?: throw MapplsException(code = "no_route", message = "No route between these points")
        val points = Polyline6.decode(route.geometry)
        val leg = Leg(route, Track(points.ifEmpty { listOf(from, to) }))
        legs[key] = leg
        return leg
    }
}

/** Everyone's way to one place, in the trip's order. */
suspend fun MeetApp.legs(people: List<Person>, to: LatLng, arriveBy: Long?): List<Leg> = coroutineScope {
    people.map { async { leg(it.spot.location, to, arriveBy) } }.awaitAll()
}

/** A route together with its decoded line. */
class Leg(val route: Route, val track: Track)

class Trip(val people: List<Person>, val candidates: List<Candidate>, var selected: Int, val meetAt: Long?) {
    val names get() = people.map { it.name }
}

/** 2026-12-28T18:30:00+05:30, on this phone's clock. */
fun isoTime(ms: Long): String =
    DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(ms).truncatedTo(ChronoUnit.SECONDS).atZone(ZoneId.systemDefault()))

/** Whether this phone writes 18:30 or 6:30 pm. */
var clock24 = true

fun clockTime(ms: Long): String = DateTimeFormatter.ofPattern(if (clock24) "HH:mm" else "h:mm a").format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

/** "today 18:30", "tomorrow 09:00". */
fun dayAndTime(ms: Long): String {
    val days = ChronoUnit.DAYS.between(LocalDate.now(), Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate())
    return (if (days <= 0L) "today " else if (days == 1L) "tomorrow " else "") + clockTime(ms)
}

/** The advice for a trip: clock times when there is a meeting time, else who leaves before whom. */
fun advice(c: Candidate, names: List<String>, meetAt: Long?): String {
    if (meetAt == null) return leaveAdvice(c, names)
    if (leaveAt(meetAt, c.worstS) < System.currentTimeMillis() - 60_000) {
        return "Too soon: the longest trip takes ${duration(c.worstS)}. Pick a later time."
    }
    return "Leave at: " + names.zip(c.times).joinToString(" · ") { (name, s) -> "$name ${clockTime(leaveAt(meetAt, s))}" }
}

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

/** Everyone's colour, in lists, on both maps and in films: you first. */
val PEOPLE = intArrayOf(0x4F7CFF, 0xF5A524, 0x1FB88A, 0xE0569B, 0x9B6BFF)
fun colourOf(person: Int): Int = PEOPLE[person % PEOPLE.size] or (0xFF shl 24)
