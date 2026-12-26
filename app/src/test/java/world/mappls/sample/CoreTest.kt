package world.mappls.sample

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import world.mappls.sdk.LatLng
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

class CoreTest {
    private val whitefield = LatLng(12.9698, 77.7500)
    private val koramangala = LatLng(12.9352, 77.6245)

    private fun candidate(name: String, you: Int, friend: Int) = Candidate(Spot(name, whitefield), listOf(you, friend))

    @Test fun `ranks by the worse trip, then by the smaller gap`() {
        val ranked = rankByFairness(
            listOf(candidate("lopsided", 300, 2400), candidate("wide", 600, 1200), candidate("even", 1200, 1190)),
        )
        assertEquals(listOf("even", "wide", "lopsided"), ranked.map { it.spot.name })
    }

    private val two = listOf(YOU, "Friend")

    @Test fun `advice names the person with the longer trip`() {
        assertEquals("Leave 10 min before your friend to arrive together.", leaveAdvice(candidate("a", 1800, 1200), two))
        assertEquals("Your friend should leave 10 min before you to arrive together.", leaveAdvice(candidate("a", 1200, 1800), two))
        assertEquals("Asha should leave 10 min before you to arrive together.", leaveAdvice(candidate("a", 1200, 1800), listOf(YOU, "Asha")))
        assertTrue(leaveAdvice(candidate("a", 1200, 1210), two).contains("same time"))
    }

    @Test fun `advice for a group says who follows whom`() {
        fun say(vararg times: Int) = leaveAdvice(Candidate(Spot("a", whitefield), times.toList()), listOf(YOU, "Asha", "Ravi"))
        assertEquals("Asha sets off first, then you 5 min later and Ravi 10 min later.", say(1500, 1800, 1200))
        assertEquals("You set off first, then Asha and Ravi 10 min later.", say(1800, 1200, 1200))
        assertEquals("You and Asha set off first, then Ravi 10 min later.", say(1800, 1800, 1200))
        assertTrue(say(1200, 1200, 1200).contains("same time"))
    }

    @Test fun `a group is ranked by whoever has it worst`() {
        val ranked = rankByFairness(listOf(Candidate(Spot("near two", whitefield), listOf(300, 300, 2400)), Candidate(Spot("fair", whitefield), listOf(1200, 1300, 1100))))
        assertEquals("fair", ranked.first().spot.name)
    }

    @Test fun `everyone leaves in time and arrives together`() {
        assertEquals(0.0, progress(300.0, 600, 1200), 1e-9)
        assertEquals(0.5, progress(900.0, 600, 1200), 1e-9)
        for (travel in listOf(0, 60, 600, 1200)) assertEquals(1.0, progress(1200.0, travel, 1200), 1e-9)
        assertEquals(1_000_000_000L - 20 * 60_000, leaveAt(1_000_000_000L, 1200))
    }

    @Test fun `the centre is as near as can be to the farthest person`() {
        val square = listOf(LatLng(0.0, 0.0), LatLng(0.0, 1.0), LatLng(1.0, 0.0), LatLng(0.9, 0.9))
        val c = centreOf(square)
        assertEquals(0.5, c.lat, 0.01)
        assertEquals(0.5, c.lng, 0.01)
        assertEquals(whitefield, centreOf(listOf(whitefield)))
        // Two people close together do not pull the middle away from the third.
        assertEquals(0.5, centreOf(listOf(LatLng(0.0, 0.0), LatLng(0.0, 0.01), LatLng(0.0, 1.0))).lng, 0.01)
    }

    @Test fun `friends without a name still differ`() {
        assertEquals("Friend", nameFor(listOf(YOU)))
        assertEquals("Friend 2", nameFor(listOf(YOU, "Friend")))
        assertEquals("Friend", nameFor(listOf(YOU, "Friend 2")))
        assertEquals("Asha 2", nameFor(listOf(YOU, "Asha"), " Asha "))
    }

    @Test fun `durations and distances read well`() {
        assertEquals("1 min", duration(5))
        assertEquals("59 min", duration(59 * 60))
        assertEquals("1 h", duration(3600))
        assertEquals("1 h 26 min", duration(86 * 60))
        assertEquals("250 m", distance(251.0))
        assertEquals("3.4 km", distance(3390.0))
        assertEquals("14 km", distance(14_200.0))
    }

    @Test fun `distance and bearing match known values`() {
        assertEquals(111_195.0, metresBetween(LatLng(0.0, 0.0), LatLng(1.0, 0.0)), 5.0)
        assertEquals(90.0, bearing(LatLng(0.0, 0.0), LatLng(0.0, 1.0)), 1e-6)
        assertEquals(180.0, bearing(LatLng(1.0, 0.0), LatLng(0.0, 0.0)), 1e-6)
    }

    @Test fun `a track is walked evenly from end to end`() {
        val track = Track(listOf(LatLng(0.0, 0.0), LatLng(0.0, 0.01), LatLng(0.0, 0.04)))
        assertEquals(LatLng(0.0, 0.0), track.at(-1.0))
        assertEquals(0.02, track.at(0.5).lng, 1e-9)
        assertEquals(LatLng(0.0, 0.04), track.at(2.0))
    }

    @Test fun `degenerate tracks do not fail`() {
        assertEquals(whitefield, Track(listOf(whitefield)).at(0.7))
        assertEquals(whitefield, Track(listOf(whitefield, whitefield, whitefield)).at(0.5))
    }

    /** Projects each point through the camera that [frame] chose and checks it lands in the picture. */
    @Test fun `framing keeps every point in the picture`() {
        val points = listOf(whitefield, koramangala, LatLng(12.99, 77.66))
        for (heading in listOf(0.0, 75.0, 200.0)) for (aspect in listOf(0.45, 1.0, 2.0)) {
            val pitch = -52.0
            val fov = 45.0
            val f = frame(points, aspect, heading, pitch, fov)
            val h = Math.toRadians(heading)
            val tilt = Math.toRadians(-pitch)
            for (p in points) {
                val east = (p.lng - f.center.lng) * 111_195 * cos(Math.toRadians(f.center.lat))
                val north = (p.lat - f.center.lat) * 111_195
                val right = east * cos(h) - north * sin(h)
                val away = east * sin(h) + north * cos(h)
                val depth = f.distanceM + away * cos(tilt)
                val up = away * sin(tilt)
                val tanV = tan(Math.toRadians(fov / 2))
                assertTrue("off the side at $heading/$aspect", abs(right / depth) <= tanV * aspect)
                assertTrue("off the top at $heading/$aspect", abs(up / depth) <= tanV)
            }
        }
    }

    @Test fun `framing one point uses the closest distance allowed`() {
        val f = frame(listOf(whitefield), 0.5, 0.0, -50.0, 45.0, minDistanceM = 700.0)
        assertEquals(700.0, f.distanceM, 1e-6)
        assertEquals(whitefield.lat, f.center.lat, 1e-9)
    }
}
