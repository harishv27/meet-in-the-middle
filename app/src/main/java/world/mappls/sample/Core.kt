package world.mappls.sample

import world.mappls.sdk.LatLng
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// The app's logic with no Android in it, so it can be unit tested on the JVM.

data class Spot(val name: String, val location: LatLng, val pin: String? = null)

enum class PlaceKind(val label: String, val plural: String, val category: String) {
    CAFE("Cafe", "cafes", "food.cafe"),
    RESTAURANT("Restaurant", "restaurants", "food.restaurant"),
    PARK("Park", "parks", "leisure.park"),
    MALL("Mall", "malls", "shop.mall"),
    CINEMA("Cinema", "cinemas", "leisure.cinema"),
}

/** Someone on their way. The first person of a trip is always the one holding the phone. */
data class Person(val name: String, val spot: Spot)

const val YOU = "You"
const val MAX_FRIENDS = 4

/** What to call the next friend: by their name, by "Friend" without one, and numbered if that is taken. */
fun nameFor(taken: List<String>, wanted: String = ""): String {
    val name = wanted.trim().take(16).trim().ifEmpty { "Friend" }
    return (listOf(name) + (2..taken.size + 2).map { "$name $it" }).first { it !in taken }
}

/** [times] holds one travel time in seconds for each person, in the trip's order. */
data class Candidate(val spot: Spot, val times: List<Int>) {
    val worstS get() = times.max()
    val gapMin get() = minutes(times.max()) - minutes(times.min())
}

/** Fairest first: the lowest worst-case trip, then the smaller gap between the people. */
fun rankByFairness(candidates: List<Candidate>): List<Candidate> =
    candidates.sortedWith(compareBy({ it.worstS }, { it.times.max() - it.times.min() }))

fun minutes(seconds: Int): Int = max(1, (seconds / 60.0).roundToInt())

fun duration(seconds: Int): String {
    val m = minutes(seconds)
    return if (m < 60) "$m min" else if (m % 60 == 0) "${m / 60} h" else "${m / 60} h ${m % 60} min"
}

fun distance(metres: Double): String = when {
    metres < 1000 -> "${(metres / 10).roundToInt() * 10} m"
    metres < 10_000 -> "${(metres / 100).roundToInt() / 10.0} km"
    else -> "${(metres / 1000).roundToInt()} km"
}

fun gapLine(c: Candidate): String = when {
    c.gapMin > 0 -> "${duration(c.gapMin * 60)} apart"
    c.times.size > 2 -> "Same travel time for everyone"
    else -> "Same travel time for both"
}

private fun spoken(name: String) = when (name) { YOU -> "you"; "Friend" -> "your friend"; else -> name }

/** Who sets off when, so that everyone walks in together. */
fun leaveAdvice(c: Candidate, names: List<String>): String {
    if (c.gapMin == 0) return "Leave at the same time and you'll arrive together."
    val order = names.zip(c.times).sortedByDescending { it.second }
    val longest = minutes(order.first().second)
    if (order.size == 2) {
        val gap = duration(c.gapMin * 60)
        val other = spoken(order.last().first)
        return if (order.first().first == YOU) "Leave $gap before $other to arrive together."
        else "${spoken(order.first().first).replaceFirstChar(Char::uppercase)} should leave $gap before $other to arrive together."
    }
    val rest = order.drop(1).groupBy({ longest - minutes(it.second) }, { spoken(it.first) })
    val together = listOf(spoken(order.first().first)) + rest[0].orEmpty()
    val first = together.joined().replaceFirstChar(Char::uppercase) + if (together.size > 1 || order.first().first == YOU) " set off first" else " sets off first"
    val later = rest.filterKeys { it > 0 }.map { (min, who) -> "${who.joined()} ${duration(min * 60)} later" }
    return "$first, then ${later.joined()}."
}

fun List<String>.joined(): String = if (size < 2) joinToString() else dropLast(1).joinToString(", ") + " and " + last()

/** When this person has to leave, in milliseconds, to be there at [meetAt]. */
fun leaveAt(meetAt: Long, travelS: Int): Long = meetAt - minutes(travelS) * 60_000L

/**
 * How far along their way someone is, from 0 to 1, when everyone leaves in time to arrive together.
 * [clockS] counts from the moment the first of them sets off.
 */
fun progress(clockS: Double, travelS: Int, worstS: Int): Double =
    if (travelS <= 0) 1.0 else ((clockS - (worstS - travelS)) / travelS).coerceIn(0.0, 1.0)

private const val EARTH_M = 6_371_008.8

fun metresBetween(a: LatLng, b: LatLng): Double {
    val dLat = Math.toRadians(b.lat - a.lat)
    val dLng = Math.toRadians(b.lng - a.lng)
    val h = sin(dLat / 2).let { it * it } +
        cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLng / 2).let { it * it }
    return 2 * EARTH_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
}

fun bearing(a: LatLng, b: LatLng): Double {
    val dLng = Math.toRadians(b.lng - a.lng)
    val la = Math.toRadians(a.lat)
    val lb = Math.toRadians(b.lat)
    val deg = Math.toDegrees(atan2(sin(dLng) * cos(lb), cos(la) * sin(lb) - sin(la) * cos(lb) * cos(dLng)))
    return (deg + 360) % 360
}

fun midpoint(a: LatLng, b: LatLng) = LatLng((a.lat + b.lat) / 2, (a.lng + b.lng) / 2)

/** The point whose farthest person is as near as can be: the centre of the smallest circle round them all. */
fun centreOf(points: List<LatLng>): LatLng {
    require(points.isNotEmpty())
    val mLng = cos(Math.toRadians(points.sumOf { it.lat } / points.size)).coerceAtLeast(1e-6)
    fun far(lat: Double, lng: Double, p: LatLng) = (p.lat - lat).let { it * it } + ((p.lng - lng) * mLng).let { it * it }
    var lat = points.first().lat
    var lng = points.first().lng
    // Steps towards the farthest point, each smaller than the last, close in on the centre.
    for (i in 1..2_000) {
        val p = points.maxBy { far(lat, lng, it) }
        lat += (p.lat - lat) / (i + 1)
        lng += (p.lng - lng) / (i + 1)
    }
    return LatLng(lat, lng)
}

/** A line you can ask "where am I after this share of it?" in O(log n). */
class Track(val points: List<LatLng>) {
    private val along = DoubleArray(points.size)

    init {
        require(points.isNotEmpty()) { "A track needs at least one point" }
        for (i in 1 until points.size) along[i] = along[i - 1] + metresBetween(points[i - 1], points[i])
    }

    val lengthM: Double get() = along.last()

    fun at(fraction: Double): LatLng = atMetres(lengthM * fraction.coerceIn(0.0, 1.0))

    fun atMetres(metres: Double): LatLng {
        if (metres <= 0.0 || points.size == 1) return points.first()
        if (metres >= lengthM) return points.last()
        val found = along.binarySearch(metres)
        if (found >= 0) return points[found]
        val hi = (-found - 1).coerceIn(1, points.size - 1)
        val span = along[hi] - along[hi - 1]
        val t = if (span <= 0.0) 0.0 else (metres - along[hi - 1]) / span
        val a = points[hi - 1]
        val b = points[hi]
        return LatLng(a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t)
    }
}

data class Framing(val center: LatLng, val distanceM: Double)

/**
 * The point to look at and how far back to stand so that every one of [points] is in the picture.
 * [aspect] is width / height of the part of the screen nothing covers.
 */
fun frame(
    points: List<LatLng>,
    aspect: Double,
    headingDeg: Double,
    pitchDeg: Double,
    fovDeg: Double,
    minDistanceM: Double = 500.0,
    room: Double = 1.25,
): Framing {
    require(points.isNotEmpty())
    val lat0 = points.sumOf { it.lat } / points.size
    val lng0 = points.sumOf { it.lng } / points.size
    val mLat = Math.toRadians(1.0) * EARTH_M
    val mLng = mLat * cos(Math.toRadians(lat0)).coerceAtLeast(1e-6)
    val h = Math.toRadians(headingDeg)
    // The ground as the camera sees it: x to the right of the picture, y away from the eye.
    val xs = points.map { (it.lng - lng0) * mLng * cos(h) - (it.lat - lat0) * mLat * sin(h) }
    val ys = points.map { (it.lng - lng0) * mLng * sin(h) + (it.lat - lat0) * mLat * cos(h) }
    val cx = (xs.min() + xs.max()) / 2
    val cy = (ys.min() + ys.max()) / 2
    val halfX = (xs.max() - xs.min()) / 2
    val halfY = (ys.max() - ys.min()) / 2
    val tilt = Math.toRadians(abs(pitchDeg))
    val tanV = tan(Math.toRadians(fovDeg) / 2)
    val tanH = tan(atan(tanV * aspect.coerceIn(0.2, 5.0)))
    // The near edge is closer to the eye than the centre is, so step back by that much as well.
    val need = max(halfX / tanH, halfY * sin(tilt) / tanV) * room + halfY * cos(tilt)
    return Framing(
        center = LatLng(
            lat0 + (cy * cos(h) - cx * sin(h)) / mLat,
            lng0 + (cx * cos(h) + cy * sin(h)) / mLng,
        ),
        distanceM = max(minDistanceM, need),
    )
}
