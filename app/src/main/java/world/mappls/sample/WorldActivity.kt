package world.mappls.sample

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import world.mappls.immersive.AnimateOptions
import world.mappls.immersive.CameraLookAt
import world.mappls.immersive.CameraPose
import world.mappls.immersive.Easing
import world.mappls.immersive.GeoPoint
import world.mappls.immersive.IMMERSIVE_OUT_OF_MEMORY
import world.mappls.immersive.ImmersiveListener
import world.mappls.immersive.ImmersiveOptions
import world.mappls.immersive.ImmersiveView
import world.mappls.immersive.Lighting
import world.mappls.immersive.LineOptions
import world.mappls.immersive.MarkerHandle
import world.mappls.immersive.MarkerKind
import world.mappls.immersive.MarkerOptions
import world.mappls.immersive.NavLane
import world.mappls.immersive.NavLaneDirection
import world.mappls.immersive.NavLaneGuide
import world.mappls.immersive.NavLaneSource
import world.mappls.immersive.NavManeuver
import world.mappls.immersive.NavSide
import world.mappls.immersive.NavView
import world.mappls.immersive.PickKind
import world.mappls.immersive.PickResult
import world.mappls.immersive.Quality
import world.mappls.immersive.QualitySetting
import world.mappls.immersive.RoadStand
import world.mappls.immersive.RouteOptions
import world.mappls.immersive.StandOptions
import world.mappls.immersive.Weather
import world.mappls.navigation.MapplsNavigation
import world.mappls.navigation.MapplsNavigationListener
import world.mappls.navigation.MapplsNavigationOptions
import world.mappls.navigation.RouteProgress
import world.mappls.sdk.LatLng
import java.io.File
import java.util.TimeZone
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt
import world.mappls.immersive.NavigationState as WorldNavigationState

/**
 * The meeting in the real 3D city: the place, both ways to it, the two of you travelling at once,
 * either drive from behind the wheel, and the view from the street as you arrive.
 *
 * One [script] runs at a time and owns the camera. Choosing another scene cancels it; so does a
 * finger on the world, so the camera never fights the person holding it.
 */
class WorldActivity : AppCompatActivity() {
    private enum class Scene(val label: String) {
        PLACE("Place"), ROUTES("Routes"), RACE("Together"), DRIVE("Drive"), ARRIVE("Arrive")
    }

    private lateinit var trip: Trip
    private var world: ImmersiveView? = null
    private var ready = false
    private var retriedLight = false
    private var scene = Scene.PLACE
    private var script: Job? = null
    private var opening: Job? = null
    private var loading: Job? = null
    private var navigation: MapplsNavigation? = null
    private var cameraIsOurs = true

    private var yourLeg: Leg? = null
    private var friendLeg: Leg? = null

    private var driveAsFriend = false
    private var driveView = NavView.CHASE
    private var hour: Double? = null
    private var weather: Weather? = null
    private var liveWeather = Weather.CLEAR
    private var topInset = 0
    private var bottomInset = 0

    private val chosen get() = trip.candidates[trip.selected]
    private val here get() = chosen.spot.location
    private val calm by lazy { Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        // Null when the system ended the process behind this screen: the planner starts over instead.
        val shown = (application as MeetApp).trip
        if (shown == null || shown.selected !in shown.candidates.indices) {
            finish()
            return
        }
        trip = shown
        setContentView(R.layout.activity_world)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setUpControls()
        setUpInsets()
        watchConnection()
        showPlace()
        if (online) createWorld(light = false) else showProblem(OFFLINE)
        loadLegs()
        loadConditions()
    }

    // --- The connection: the city is streamed, so say when it can't be and carry on when it can ---

    private var online = true
    private val connection = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread { connected(true) }
        override fun onLost(network: Network) = runOnUiThread { connected(false) }
    }

    private fun watchConnection() {
        val manager = getSystemService(ConnectivityManager::class.java)
        online = manager.activeNetwork != null
        // Refused only when an app has far too many callbacks; the screen works without it.
        watching = runCatching { manager.registerDefaultNetworkCallback(connection) }.isSuccess
    }

    private var watching = false

    private fun connected(now: Boolean) {
        if (isDestroyed || now == online) return
        online = now
        findViewById<View>(R.id.offlineNote).isVisible = !now && ready
        if (!now) return
        if (!ready) createWorld(light = retriedLight)
        if (yourLeg == null) loadLegs()
        loadConditions()
    }

    // --- The engine: made, watched, and made again when it fails ---

    private fun createWorld(light: Boolean) {
        destroyWorld()
        ready = false
        showVeil("Flying to ${chosen.spot.name}…")
        val memory = ActivityManager.MemoryInfo().also { (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        val small = light || memory.totalMem < 4_500_000_000L
        val view = ImmersiveView(this)
        view.setBackgroundColor(Color.BLACK)
        findViewById<FrameLayout>(R.id.immersiveContainer).addView(view)
        world = view
        view.addListener(Watcher(view))
        view.start(
            ImmersiveOptions(
                camera = CameraLookAt(geo(here), distanceM = if (calm) 900.0 else 2_400_000.0, heading = 0.0, pitch = if (calm) -35.0 else -88.0),
                apiKey = BuildConfig.MAPPLS_KEY,
                headers = mapOf("X-Mappls-Bundle-Id" to packageName),
                quality = if (light) QualitySetting.LOW else QualitySetting.AUTO,
                memoryCapMB = if (light) 160 else if (small) 220 else null,
                maxPixelRatio = if (small) 1.5 else 2.0,
                lighting = Lighting.DAY,
            ),
        )
        if (!light) lifecycleScope.launch { keepItRealistic(view) }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onResume()
        view.setAccessibilityLabels("3D view of ${chosen.spot.name}", "Move", "Look around", "Climb")
        applySky()
        layOut()
        opening?.cancel()
        opening = lifecycleScope.launch {
            delay(25_000)
            if (!ready) showProblem(if (online) "The 3D city is taking too long. Check your connection and try again." else OFFLINE)
        }
    }

    /**
     * Left to itself the engine answers slow frames by dropping to its lowest tier, where the city
     * turns into white blocks in the middle of a scene. Only a restart after running out of memory may use it.
     */
    private suspend fun keepItRealistic(view: ImmersiveView) {
        while (view === world) {
            if (ready && view.getQuality() == Quality.LOW) {
                view.setQuality(QualitySetting.MEDIUM)
                return
            }
            delay(250)
        }
    }

    private fun destroyWorld() {
        script?.cancel()
        endDrive()
        val old = world ?: return
        world = null
        old.onPause()
        old.onDestroy()
        (old.parent as? ViewGroup)?.removeView(old)
    }

    private inner class Watcher(private val view: ImmersiveView) : ImmersiveListener {
        private val current get() = view === world && !isDestroyed

        override fun onLoad() {
            if (!current) return
            ready = true
            opening?.cancel()
            findViewById<View>(R.id.offlineNote).isVisible = !online
            findViewById<View>(R.id.veil).animate().alpha(0f).setDuration(500).withEndAction {
                if (ready) findViewById<View>(R.id.veil).isVisible = false
            }
            drawTrip()
            play(scene, fromSpace = true)
        }

        override fun onMove(camera: CameraPose, userInitiated: Boolean) {
            if (!current || !userInitiated || !cameraIsOurs) return
            cameraIsOurs = false
            // The race and the drive go on; only their camera is let go.
            if (scene != Scene.RACE && scene != Scene.DRIVE) script?.cancel()
        }

        override fun onClick(x: Float, y: Float, pick: PickResult?) {
            if (current) tapped(pick)
        }

        override fun onError(message: String, layer: String?) {
            if (!current) return
            Log.w(TAG, "3D world: $message (${layer ?: "engine"})")
            if (message != IMMERSIVE_OUT_OF_MEMORY) return // a layer that failed; the engine asks again by itself
            if (retriedLight) {
                destroyWorld()
                showProblem("This phone is low on memory. Close some apps and try again.")
            } else {
                retriedLight = true
                view.post { if (current) createWorld(light = true) }
            }
        }
    }

    private fun showVeil(message: String) {
        findViewById<View>(R.id.veil).apply { animate().cancel(); alpha = 1f; isVisible = true }
        findViewById<View>(R.id.veilSpinner).isVisible = true
        findViewById<View>(R.id.veilRetry).isVisible = false
        findViewById<TextView>(R.id.veilText).text = message
    }

    private fun showProblem(message: String) {
        showVeil(message)
        findViewById<View>(R.id.veilSpinner).isVisible = false
        findViewById<View>(R.id.veilRetry).isVisible = true
    }

    // --- What stands in the world ---

    private fun loadLegs() {
        loading?.cancel()
        yourLeg = null
        friendLeg = null
        val to = here
        loading = lifecycleScope.launch {
            val meet = application as MeetApp
            attempt {
                coroutineScope {
                    val yours = async { meet.leg(trip.you.location, to) }
                    val theirs = async { meet.leg(trip.friend.location, to) }
                    yours.await() to theirs.await()
                }
            }.onSuccess { (yours, theirs) ->
                yourLeg = yours
                friendLeg = theirs
                if (ready) drawTrip()
            }.onFailure { toast(it.friendly()) }
        }
    }

    /** [moving]: the two of you are drawn on your way instead of at your starts. */
    private fun drawTrip(moving: Boolean = false) {
        val world = world ?: return
        world.clearMarkers()
        if (!moving) {
            world.addMarker(MarkerOptions(geo(trip.you.location), id = "you", label = "You", kind = MarkerKind.PIN, color = YOU, glyph = "Y"))
            world.addMarker(MarkerOptions(geo(trip.friend.location), id = "friend", label = "Friend", kind = MarkerKind.PIN, color = FRIEND, glyph = "F"))
        }
        trip.candidates.forEachIndexed { i, c ->
            if (i == trip.selected) {
                world.addMarker(MarkerOptions(geo(c.spot.location), id = "place:$i", label = c.spot.name, kind = MarkerKind.DESTINATION, rank = 0))
            } else if (!moving) {
                world.addMarker(MarkerOptions(geo(c.spot.location), id = "place:$i", title = c.spot.name, kind = MarkerKind.PIN, color = OTHER, glyph = "${i + 1}"))
            }
        }
        // Lines, not the engine's route: that one is thin and pale from as high up as a whole trip needs.
        world.setRoute(null)
        world.line("you", yourLeg, YOU)
        world.line("friend", friendLeg, FRIEND)
    }

    private fun ImmersiveView.line(id: String, leg: Leg?, colour: Int) {
        val points = leg?.track?.points.orEmpty().map(::geo)
        if (points.size > 1) addLine(id, points, LineOptions(color = colour, widthPx = 6.0, casingColor = CASING)) else removeLine(id)
    }

    private fun tapped(pick: PickResult?) {
        val world = world ?: return
        val place = pick?.id?.takeIf { it.startsWith("place:") }?.substringAfter(':')?.toIntOrNull()
        if (place != null) {
            if (place != trip.selected) choose(place)
            return
        }
        val named = pick?.name?.takeIf { it.isNotBlank() && pick.kind != PickKind.MARKER }
        val feature = pick?.mid?.takeIf { pick.kind in setOf(PickKind.BUILDING, PickKind.LANDMARK, PickKind.MESH, PickKind.LABEL) }
        world.setHighlight(feature)
        if (named != null && scene != Scene.DRIVE) {
            say("$named · ${distance(metresBetween(here, LatLng(pick.coordinate.lat, pick.coordinate.lng)))} from ${chosen.spot.name}")
        }
    }

    private fun choose(index: Int) {
        if (index !in trip.candidates.indices) return
        trip.selected = index
        world?.setHighlight(null)
        showPlace()
        loadLegs()
        loadConditions()
        if (ready) {
            drawTrip()
            play(if (scene == Scene.ROUTES) Scene.ROUTES else Scene.PLACE)
        }
    }

    // --- Scenes ---

    private fun play(next: Scene, fromSpace: Boolean = false) {
        script?.cancel()
        endDrive()
        scene = next
        cameraIsOurs = true
        findViewById<ChipGroup>(R.id.sceneChips).let { group ->
            val chip = group.getChildAt(next.ordinal) as Chip
            chip.isChecked = true
            // With large text the row is wider than the screen.
            group.post { chip.requestRectangleOnScreen(android.graphics.Rect(0, 0, chip.width, chip.height)) }
        }
        findViewById<View>(R.id.driveOptions).isVisible = next == Scene.DRIVE
        say(leaveAdvice(chosen))
        val world = world ?: return
        if (!ready) return
        drawTrip(moving = next == Scene.RACE)
        script = lifecycleScope.launch {
            when (next) {
                Scene.PLACE -> thePlace(world, fromSpace)
                Scene.ROUTES -> bothRoutes(world)
                Scene.RACE -> race(world)
                Scene.DRIVE -> drive(world)
                Scene.ARRIVE -> arrive(world)
            }
        }
    }

    private suspend fun thePlace(world: ImmersiveView, fromSpace: Boolean) {
        if (fromSpace && !calm) {
            // Down through the air, waiting at each height until that height is drawn.
            settle(world, 2_500)
            fly(world, CameraLookAt(geo(here), 9_000.0, 0.0, -62.0), 4_200.0)
            settle(world, 5_000)
        }
        fly(world, CameraLookAt(geo(here), 620.0, 25.0, -34.0), 2_800.0)
        settle(world, 6_000)
        if (!calm) world.orbit(70.0, geo(here), 520.0, -28.0)
    }

    private suspend fun bothRoutes(world: ImmersiveView) {
        val legs = awaitLegs()
        val points = legs?.let { it.first.track.points + it.second.track.points } ?: listOf(trip.you.location, trip.friend.location, here)
        fly(world, overview(world, points + here), 2_600.0)
    }

    /** Both of you set off at once, on the same clock; the camera closes in as you converge. */
    private suspend fun race(world: ImmersiveView) {
        val legs = awaitLegs() ?: return
        val (yours, theirs) = legs
        val c = chosen
        fly(world, overview(world, listOf(yours.track.at(0.0), theirs.track.at(0.0), here)), 2_400.0)
        settle(world, 4_000)
        val you = world.mover("mover:you", yours.track.at(0.0), YOU, "Y", "You")
        val friend = world.mover("mover:friend", theirs.track.at(0.0), FRIEND, "F", "Friend")
        val total = c.worstS.coerceAtLeast(1)
        val lengthMs = if (calm) 6_000.0 else 18_000.0
        val heading = overviewHeading()
        val start = awaitFrame()
        var saidAt = -1L
        while (true) {
            val share = ((awaitFrame() - start) / 1e6 / lengthMs).coerceIn(0.0, 1.0)
            val clock = share * total
            val a = yours.track.at(clock / c.youS.coerceAtLeast(1))
            val b = theirs.track.at(clock / c.friendS.coerceAtLeast(1))
            you.setPosition(geo(a))
            friend.setPosition(geo(b))
            if (cameraIsOurs && !calm) {
                world.setCamera(overview(world, listOf(a, b, here), heading, closest = 650.0), AnimateOptions(animate = false))
            }
            val minute = (clock / 60).toLong()
            if (minute != saidAt) {
                saidAt = minute
                say("After $minute min\n${whereIs("You", clock, c.youS)} · ${whereIs("Friend", clock, c.friendS)}")
            }
            if (share >= 1.0) break
        }
        say(if (c.gapMin == 0) "You arrive together." else "${if (c.youS < c.friendS) "You wait" else "Your friend waits"} ${duration(c.gapMin * 60)}. ${leaveAdvice(c)}")
        if (cameraIsOurs && !calm) world.orbit(60.0, geo(here), 650.0, -38.0)
    }

    private fun whereIs(who: String, clock: Double, wholeS: Int): String {
        val left = wholeS - clock
        return if (left <= 0) "$who arrived" else "$who ${duration(left.roundToInt())} left"
    }

    private suspend fun drive(world: ImmersiveView) {
        val legs = awaitLegs() ?: return
        val leg = if (driveAsFriend) legs.second else legs.first
        val line = leg.track.points.map(::geo)
        if (line.size < 2) {
            say("You're already there.")
            return
        }
        val lanes = leg.route.legs.flatMap { it.steps }.flatMap { it.laneGuidance.orEmpty() }.map { guide ->
            NavLaneGuide(
                at = guide.at.takeIf { it.size >= 2 }?.let { GeoPoint(it[0], it[1]) },
                lanes = guide.lanes.map { l -> NavLane(l.directions.mapNotNull { NavLaneDirection.of(it) }, l.valid, l.preferred) },
                source = if (guide.source == "inferred") NavLaneSource.INFERRED else NavLaneSource.MAPPED,
                confidence = guide.confidence,
                keep = when (guide.keep) { "left" -> NavSide.LEFT; "right" -> NavSide.RIGHT; else -> null },
                alongM = guide.alongM,
            )
        }
        world.clearLines()
        world.setRoute(line, RouteOptions(color = if (driveAsFriend) FRIEND else YOU))
        say("Starting the drive…")
        fly(world, CameraLookAt(line.first(), 260.0, bearing(leg.track.at(0.0), leg.track.atMetres(80.0)), -30.0), 2_600.0)
        settle(world, 5_000)

        val nav = MapplsNavigation(
            this, leg.route,
            MapplsNavigationOptions(simulate = true, simulationSpeed = DRIVE_SPEED, voice = false, foregroundService = false),
        )
        navigation = nav
        nav.listener = object : MapplsNavigationListener {
            override fun onProgress(progress: RouteProgress) {
                if (navigation !== nav || this@WorldActivity.world !== world) return
                val next = progress.upcomingStep
                val roadMps = progress.speedKmh / 3.6
                world.setNavigation(
                    WorldNavigationState(
                        position = geo(progress.location),
                        heading = progress.bearing,
                        speedMps = roadMps,
                        route = line,
                        progressM = progress.distanceTraveledM,
                        next = next?.let {
                            NavManeuver(
                                it.maneuver.type, it.maneuver.modifier, progress.distanceToManeuverM,
                                geo(it.maneuver.location), it.maneuver.exitToShow, it.name.ifBlank { null },
                            )
                        },
                        lanes = lanes,
                        drivingSide = if (leg.route.drivingSideAt(progress.distanceTraveledM) == "right") NavSide.RIGHT else NavSide.LEFT,
                        view = driveView,
                        simulated = true,
                    ),
                )
                showTurn(
                    "${distance(progress.distanceToManeuverM)} · ${(next ?: progress.currentStep).maneuver.instruction}",
                    "${duration(progress.durationRemainingS.roundToInt())} · ${distance(progress.distanceRemainingM)} to go",
                )
            }

            override fun onArrive() {
                if (navigation === nav) arrivedByCar()
            }
        }
        nav.start()
    }

    private fun arrivedByCar() {
        play(Scene.PLACE)
        say("Arrived at ${chosen.spot.name}.")
    }

    private fun endDrive() {
        findViewById<View?>(R.id.turnBanner)?.isVisible = false
        val nav = navigation ?: return
        navigation = null
        nav.listener = null
        nav.stop()
        world?.setNavigation(null)
        if (ready) drawTrip()
        layOut()
    }

    /** At eye level on the last stretch of your way in: what you will see just before you're there. */
    private suspend fun arrive(world: ImmersiveView) {
        val track = awaitLegs()?.first?.track
        val before = track?.let { it.atMetres(max(0.0, it.lengthM - 45.0)) } ?: here
        // Close first, so that the street is loaded before anyone stands in it.
        fly(world, CameraLookAt(geo(here), 160.0, bearing(before, here), -28.0), 2_600.0)
        settle(world, 5_000)
        val stand = withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine<RoadStand?> { waiting ->
                world.standOnRoad(geo(before), StandOptions(eyeM = 1.7, toward = geo(here), reachM = 120.0)) {
                    if (waiting.isActive) waiting.resume(it)
                }
            }
        }
        if (stand == null) {
            fly(world, CameraLookAt(geo(here), 70.0, bearing(before, here), -9.0), 1_600.0)
            say("${chosen.spot.name}, from the way you come in. Drag to look around.")
            return
        }
        // The road rarely points at the door: turn from the way you drive to the place itself.
        delay(900)
        val eye = LatLng(stand.camera.position.lat, stand.camera.position.lng)
        val toward = bearing(eye, here)
        val side = (toward - stand.camera.heading + 540) % 360 - 180
        world.setCamera(
            CameraPose(stand.camera.position, toward, 3.0, 0.0, stand.camera.fovDeg, null),
            AnimateOptions(!calm, 1_400.0, Easing.EASE_IN_OUT),
        )
        say(
            "${chosen.spot.name} is ${distance(metresBetween(eye, here))} away, " + when {
                side > 25 -> "on your right."
                side < -25 -> "on your left."
                else -> "straight ahead."
            } + " Drag to look around.",
        )
    }

    private suspend fun awaitLegs(): Pair<Leg, Leg>? {
        loading?.join()
        val yours = yourLeg
        val theirs = friendLeg
        if (yours != null && theirs != null) return yours to theirs
        say("Couldn't load the routes. Check your connection and choose this again.")
        loadLegs()
        return null
    }

    // --- Camera ---

    private suspend fun fly(world: ImmersiveView, to: CameraLookAt, ms: Double) {
        if (calm) {
            world.setCamera(to, AnimateOptions(animate = false))
            delay(300)
        } else {
            world.flyTo(to, ms, Easing.EASE_IN_OUT)
            delay(ms.toLong() + 60)
        }
    }

    /** Waits until what is in view is drawn, but never longer than [atMostMs]. */
    private suspend fun settle(world: ImmersiveView, atMostMs: Long) {
        withTimeoutOrNull(atMostMs) {
            delay(200)
            while (!world.isSettled) delay(120)
        }
    }

    /** Your friend at the top of a tall picture and you at the foot of it. */
    private fun overviewHeading() = bearing(trip.you.location, trip.friend.location)

    private fun overview(world: ImmersiveView, points: List<LatLng>, heading: Double = overviewHeading(), closest: Double = 900.0): CameraLookAt {
        val free = (world.height - topCover() - bottomCover()).coerceAtLeast(1)
        val fit = frame(points, world.width.coerceAtLeast(1) / free.toDouble(), heading, -56.0, FOV * free / world.height.coerceAtLeast(1), closest, room = 1.3)
        return CameraLookAt(geo(fit.center), fit.distanceM, heading, -56.0, null, FOV)
    }

    private fun ImmersiveView.mover(id: String, at: LatLng, colour: Int, glyph: String, label: String): MarkerHandle =
        addMarker(MarkerOptions(geo(at), id = id, label = label, kind = MarkerKind.PIN, color = colour, glyph = glyph, rank = 0))

    // --- Light and weather ---

    private fun loadConditions() {
        val at = here
        val line = findViewById<TextView>(R.id.conditions)
        line.isVisible = false
        lifecycleScope.launch {
            attempt { (application as MeetApp).client.live.conditions(at) }.onSuccess { now ->
                if (at != here) return@onSuccess
                liveWeather = weatherOf(now.weather?.code)
                applySky()
                val words = listOfNotNull(
                    now.weather?.tempC?.let { "${it.roundToInt()}°" },
                    now.weather?.summary,
                    now.aqi?.let { "Air ${it.band?.lowercase()}" },
                )
                line.text = words.joinToString(" · ")
                line.isVisible = words.isNotEmpty()
            }
        }
    }

    private fun weatherOf(code: String?): Weather = when (code) {
        "mostly_clear" -> Weather.FAIR
        "partly_cloudy" -> Weather.CLOUDY
        "overcast" -> Weather.OVERCAST
        "fog" -> Weather.FOG
        "drizzle", "rain", "heavy_rain", "showers" -> Weather.RAIN
        "thunderstorm" -> Weather.STORM
        "snow" -> Weather.SNOW
        else -> Weather.CLEAR
    }

    private fun applySky() {
        val world = world ?: return
        val at = hour
        if (at == null) {
            world.setLighting(Lighting.DAY)
        } else {
            // The slider is the clock on the wall; the engine counts from the sun over this longitude.
            val zone = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 3_600_000.0
            world.setSolarHour(((at - zone + here.lng / 15.0) % 24 + 24) % 24)
        }
        world.setWeather(weather ?: liveWeather)
    }

    // --- Controls ---

    private fun setUpControls() {
        findViewById<View>(R.id.close3dButton).setOnClickListener { finish() }
        findViewById<View>(R.id.veilClose).setOnClickListener { finish() }
        findViewById<View>(R.id.veilRetry).setOnClickListener { createWorld(light = retriedLight) }
        findViewById<View>(R.id.previousPlace).setOnClickListener { choose(trip.selected - 1) }
        findViewById<View>(R.id.nextPlace).setOnClickListener { choose(trip.selected + 1) }
        findViewById<View>(R.id.shareButton).setOnClickListener { sharePostcard() }
        findViewById<View>(R.id.skyButton).setOnClickListener {
            val panel = findViewById<View>(R.id.skyPanel)
            panel.isVisible = !panel.isVisible
        }

        val scenes = findViewById<ChipGroup>(R.id.sceneChips)
        Scene.entries.forEach { s -> scenes.addChoice(s.label, s == scene) { play(s) } }

        val drive = findViewById<ChipGroup>(R.id.driveViews)
        listOf("Behind" to NavView.CHASE, "Driver" to NavView.COCKPIT, "Above" to NavView.TOP).forEach { (label, view) ->
            drive.addChoice(label, view == driveView) {
                driveView = view
                cameraIsOurs = true
                world?.recenterNavigation()
            }
        }
        val who = findViewById<ChipGroup>(R.id.driveWho)
        listOf("You" to false, "Friend" to true).forEach { (label, friend) ->
            who.addChoice(label, friend == driveAsFriend) {
                if (driveAsFriend != friend) {
                    driveAsFriend = friend
                    play(Scene.DRIVE)
                }
            }
        }

        val skies = findViewById<ChipGroup>(R.id.weatherChips)
        val choices = listOf("Live" to null, "Clear" to Weather.CLEAR, "Cloudy" to Weather.CLOUDY, "Rain" to Weather.RAIN, "Storm" to Weather.STORM, "Fog" to Weather.FOG)
        choices.forEach { (label, w) -> skies.addChoice(label, w == weather) { weather = w; applySky() } }

        val hourText = findViewById<TextView>(R.id.hourText)
        val slider = findViewById<Slider>(R.id.hourSlider)
        slider.setLabelFormatter(::clock)
        slider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                hour = value.toDouble()
                hourText.text = "Light at ${clock(value)}"
                applySky()
            }
        }
    }

    private fun clock(value: Float): String {
        val m = (value * 60).roundToInt().coerceIn(0, 1439)
        return "%02d:%02d".format(m / 60, m % 60)
    }

    private fun ChipGroup.addChoice(label: String, checked: Boolean, chosen: () -> Unit) {
        val chip = layoutInflater.inflate(R.layout.chip_world, this, false) as Chip
        chip.id = View.generateViewId()
        chip.text = label
        chip.isChecked = checked
        chip.setOnClickListener { chosen() }
        addView(chip)
    }

    private fun showPlace() {
        findViewById<TextView>(R.id.overlayPlaceName).text = chosen.spot.name
        findViewById<TextView>(R.id.overlayTimes).text = "You ${duration(chosen.youS)} · Friend ${duration(chosen.friendS)}"
        findViewById<View>(R.id.previousPlace).isEnabled = trip.selected > 0
        findViewById<View>(R.id.nextPlace).isEnabled = trip.selected < trip.candidates.lastIndex
        val several = trip.candidates.size > 1
        findViewById<View>(R.id.previousPlace).isVisible = several
        findViewById<View>(R.id.nextPlace).isVisible = several
    }

    private fun say(text: String) {
        findViewById<TextView>(R.id.caption).text = text
    }

    private fun showTurn(turn: String, left: String) {
        findViewById<TextView>(R.id.turnText).text = turn
        findViewById<View>(R.id.turnBanner).isVisible = true
        say(left)
    }

    // --- Room for the controls, so that the world is centred in what they leave free ---

    private fun setUpInsets() {
        val root = findViewById<View>(R.id.worldRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topInset = bars.top
            bottomInset = bars.bottom
            findViewById<View>(R.id.topPanel).updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = bars.top + 8.dp(); leftMargin = bars.left + 16.dp(); rightMargin = bars.right + 16.dp()
            }
            findViewById<View>(R.id.bottomPanel).updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = bars.bottom + 8.dp(); leftMargin = bars.left + 16.dp(); rightMargin = bars.right + 16.dp()
            }
            insets
        }
        val again = View.OnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob -> if (b - t != ob - ot) root.post { layOut() } }
        findViewById<View>(R.id.topPanel).addOnLayoutChangeListener(again)
        findViewById<View>(R.id.bottomPanel).addOnLayoutChangeListener(again)
        root.addOnLayoutChangeListener(again)
    }

    private fun topCover() = findViewById<View>(R.id.topPanel).height + topInset + 8.dp()
    private fun bottomCover() = findViewById<View>(R.id.bottomPanel).height + bottomInset + 8.dp()

    private fun layOut() {
        val world = world ?: return
        val mark = bottomCover() + 8.dp()
        world.setCreditPosition(Gravity.BOTTOM or Gravity.START, 16.dp(), mark)
        world.setViewInsets(topCover(), 0, bottomCover(), 0, !calm)
        world.setNavigationInsets(topCover().toFloat(), bottomCover().toFloat())
    }

    // --- A picture of the place to send to your friend ---

    private fun sharePostcard() {
        val world = world?.takeIf { ready } ?: return
        val c = chosen
        lifecycleScope.launch {
            val picture = withTimeoutOrNull(5_000) {
                suspendCancellableCoroutine<Bitmap?> { waiting -> world.capture { if (waiting.isActive) waiting.resume(it) } }
            }
            val message = buildString {
                append("Let's meet at ${c.spot.name}. ")
                append("I'm ${duration(c.youS)} away, you're ${duration(c.friendS)}.")
                c.spot.pin?.let { append(" Mappls Pin: $it") }
            }
            val send = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, message)
            val file = picture?.let { attempt { withContext(Dispatchers.IO) { postcard(it, c) } }.getOrNull() }
            if (file == null) {
                send.type = "text/plain"
            } else {
                val uri = FileProvider.getUriForFile(this@WorldActivity, "$packageName.files", file)
                send.setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                send.clipData = android.content.ClipData.newRawUri(null, uri)
            }
            startActivity(Intent.createChooser(send, "Send this place"))
        }
    }

    /** The engine's picture has no mark in it, and a shared one has to carry it. */
    private fun postcard(world: Bitmap, c: Candidate): File {
        val picture = world.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(picture)
        val unit = picture.width / 24f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = 0xCC14161C.toInt()
        canvas.drawRect(0f, picture.height - unit * 4.6f, picture.width.toFloat(), picture.height.toFloat(), paint)
        paint.color = Color.WHITE
        paint.isFakeBoldText = true
        paint.textSize = unit * 1.3f
        val name = android.text.TextUtils.ellipsize(c.spot.name, android.text.TextPaint(paint), picture.width - unit * 2, android.text.TextUtils.TruncateAt.END)
        canvas.drawText(name.toString(), unit, picture.height - unit * 2.7f, paint)
        paint.isFakeBoldText = false
        paint.textSize = unit * 0.9f
        canvas.drawText("${duration(c.youS)} and ${duration(c.friendS)} away", unit, picture.height - unit * 1.2f, paint)
        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText("© MAPPLS", picture.width - unit, picture.height - unit * 1.2f, paint)
        val file = File(File(cacheDir, "shared").apply { mkdirs() }, "meeting-place.jpg")
        file.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        return file
    }

    // --- Lifecycle ---

    override fun onResume() {
        super.onResume()
        world?.onResume()
    }

    override fun onPause() {
        world?.onPause()
        super.onPause()
    }

    override fun onStop() {
        // Nothing is simulated or animated for a screen nobody sees.
        if (scene == Scene.DRIVE || scene == Scene.RACE) {
            script?.cancel()
            endDrive()
            resumeWith = scene
        }
        super.onStop()
    }

    private var resumeWith: Scene? = null

    override fun onStart() {
        super.onStart()
        resumeWith?.let { resumeWith = null; play(it) }
    }

    @Deprecated("Deprecated in Java")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        world?.onTrimMemory(level)
    }

    override fun onDestroy() {
        if (watching) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(connection)
        destroyWorld()
        super.onDestroy()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun geo(p: LatLng) = GeoPoint(p.lng, p.lat)
    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "MeetWorld"
        private const val OFFLINE = "You're offline. The 3D city opens as soon as you're connected."
        private const val YOU = 0x4F7CFF
        private const val FRIEND = 0xF5A524
        private const val CASING = 0x101A3A
        private const val OTHER = 0x6B6D76
        private const val FOV = 45.0
        private const val DRIVE_SPEED = 3.0

        /** The engine draws with OpenGL ES 3. */
        fun isSupported(context: Context): Boolean =
            (context.getSystemService(ACTIVITY_SERVICE) as ActivityManager).deviceConfigurationInfo.reqGlEsVersion >= 0x30000
    }
}
