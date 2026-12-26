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
import android.widget.ImageView
import android.widget.Toast
import android.widget.VideoView
import android.os.Handler
import android.view.PixelCopy
import kotlin.math.abs
import android.os.HandlerThread
import androidx.core.view.isInvisible
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.media.MediaPlayer
import androidx.core.view.children
import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.activity.OnBackPressedCallback
import com.google.android.material.progressindicator.LinearProgressIndicator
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
import world.mappls.immersive.QualityReason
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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt
import world.mappls.immersive.NavigationState as WorldNavigationState

/**
 * The meeting in the real 3D city: the place, every way to it, all of you travelling at once,
 * any drive from behind the wheel, and the view from the street as you arrive.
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

    /** Everyone's way to the place on show, in the trip's order; empty until loaded. */
    private var legs: List<Leg> = emptyList()

    private var driver = 0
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
        // The light you will meet in. After dark there is little to see of the city, so then it
        // opens in daylight, and the slider still goes to that hour.
        hour = meetingHour()?.takeIf { it in 6.75..17.75 }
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

    private fun meetingHour() = trip.meetAt?.let { at -> Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).run { hour + minute / 60.0 } }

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
        if (legs.isEmpty()) loadLegs()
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
        view.addListener(Watcher(view, light))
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
        // There is no surface before start().
        cover = surfaceIn(view)?.let { surface -> Cover(view, surface).also { surface.holder.addCallback(it) } }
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
     * Left to itself the engine answers slow frames by dropping tier after tier, down to one where the
     * city turns into white blocks. A tier that was chosen is kept, so once it comes down to the last
     * one that looks real, that is chosen. It can still draw fewer pixels to keep up.
     */
    private fun keepItRealistic(view: ImmersiveView, quality: Quality) {
        if (quality == Quality.LOW || quality == Quality.MEDIUM && ready) view.setQuality(QualitySetting.MEDIUM)
    }

    /**
     * To keep up, the engine now and then draws fewer pixels. For the first frames after such a change
     * Android shows them at the wrong size, with a black strip at the edge. The change is announced just
     * before that, so the last good picture is held on top until it is over.
     */
    private inner class Cover(private val view: ImmersiveView, private val surface: SurfaceView) : SurfaceHolder.Callback {
        private var size = 0 to 0
        private var hiding: Job? = null
        private var framesSince = 0

        fun framePresented() {
            framesSince++
        }

        override fun surfaceCreated(holder: SurfaceHolder) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            val before = size
            size = width to height
            // Turning the phone changes the shape too, and then the old picture would not fit.
            val sameShape = abs(before.first * height - before.second * width) < width * height / 50
            if (view !== world || !ready || film != null || before == size || before.first == 0 || !sameShape) return
            // This runs while the window prepares its next picture. The copy is waited for, so that it is
            // part of that one: a picture later, the strip has been seen.
            val picture = Bitmap.createBitmap(before.first, before.second, Bitmap.Config.ARGB_8888)
            val copied = CountDownLatch(1)
            var good = false
            runCatching { PixelCopy.request(surface, picture, { good = it == PixelCopy.SUCCESS; copied.countDown() }, Handler(copier.looper)) }
                .onFailure { return }
            if (copied.await(100, TimeUnit.MILLISECONDS) && good) hold(picture)
        }

        private fun hold(picture: Bitmap) {
            framesSince = 0
            val cover = findViewById<ImageView>(R.id.worldCover)
            cover.animate().cancel()
            cover.setImageBitmap(picture)
            cover.alpha = 1f
            cover.isInvisible = false
            hiding?.cancel()
            hiding = lifecycleScope.launch {
                withTimeoutOrNull(700) { while (framesSince < 6) awaitFrame() }
                cover.animate().alpha(0f).setDuration(150).withEndAction {
                    cover.isInvisible = true
                    cover.setImageDrawable(null)
                }
            }
        }
    }

    private var cover: Cover? = null
    private val copier by lazy { HandlerThread("cover").apply { start() } }

    private fun surfaceIn(view: View): SurfaceView? =
        view as? SurfaceView ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::surfaceIn)

    private fun destroyWorld() {
        script?.cancel()
        endDrive()
        val old = world ?: return
        world = null
        old.onPause()
        old.onDestroy()
        (old.parent as? ViewGroup)?.removeView(old)
    }

    private inner class Watcher(private val view: ImmersiveView, private val light: Boolean) : ImmersiveListener {
        private val current get() = view === world && !isDestroyed

        override fun onFramePresented(camera: CameraPose, firstOnSurface: Boolean, surface: Int) {
            if (current) cover?.framePresented()
        }

        override fun onQuality(quality: Quality, reason: QualityReason) {
            // MANUAL is the answer to our own choice.
            if (current && !light && reason != QualityReason.MANUAL) keepItRealistic(view, quality)
        }

        override fun onLoad() {
            if (!current) return
            ready = true
            if (!light) keepItRealistic(view, view.getQuality())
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
        legs = emptyList()
        val to = here
        loading = lifecycleScope.launch {
            attempt { (application as MeetApp).legs(trip.people, to, trip.meetAt) }.onSuccess {
                legs = it
                if (ready && film == null) drawTrip()
            }.onFailure { toast(it.friendly()) }
        }
    }

    /** [moving]: everyone is drawn on their way instead of at their start. */
    private fun drawTrip(moving: Boolean = false) {
        val world = world ?: return
        world.clearMarkers()
        if (!moving) {
            trip.people.forEachIndexed { i, person -> world.stand(i, person.spot.location) }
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
        trip.people.indices.forEach { i -> world.line("person:$i", legs.getOrNull(i), PEOPLE[i]) }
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
        say(advice(chosen, trip.names, trip.meetAt))
        val world = world ?: return
        if (!ready) return
        aloft = next == Scene.ROUTES || next == Scene.RACE || fromSpace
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
        aloft = false
        settle(world, 6_000)
        if (!calm) world.orbit(70.0, geo(here), 520.0, -28.0)
    }

    private suspend fun bothRoutes(world: ImmersiveView) {
        val points = awaitLegs()?.flatMap { it.track.points } ?: trip.people.map { it.spot.location }
        fly(world, overview(world, points + here), 2_600.0)
    }

    /** Everyone leaves in time to arrive together, on one clock; the camera closes in as they converge. */
    private suspend fun race(world: ImmersiveView) {
        val legs = awaitLegs() ?: return
        val c = chosen
        val worst = c.worstS.coerceAtLeast(1)
        fun places(clock: Double) = legs.mapIndexed { i, leg -> leg.track.at(progress(clock, c.times[i], worst)) }
        fly(world, overview(world, places(0.0) + here), 2_400.0)
        settle(world, 4_000)
        val movers = places(0.0).mapIndexed { i, at -> world.stand(i, at) }
        val lengthMs = if (calm) 6_000.0 else 18_000.0
        val heading = overviewHeading()
        val start = awaitFrame()
        var saidAt = -1L
        while (true) {
            val share = ((awaitFrame() - start) / 1e6 / lengthMs).coerceIn(0.0, 1.0)
            val clock = share * worst
            val now = places(clock)
            now.forEachIndexed { i, at -> movers[i].setPosition(geo(at)) }
            if (cameraIsOurs && !calm) {
                world.setCamera(overview(world, now + here, heading, closest = 650.0), AnimateOptions(animate = false))
            }
            val minute = (clock / 60).toLong()
            if (minute != saidAt) {
                saidAt = minute
                val left = worst - clock.toInt()
                val time = trip.meetAt?.let { clockTime(it - left * 1000L) } ?: "${duration(left)} to go"
                say(time + "\n" + trip.names.mapIndexed { i, name ->
                    val waits = left - c.times[i]
                    if (waits > 30) "$name in ${duration(waits)}" else "$name on the way"
                }.joinToString(" · "))
            }
            if (share >= 1.0) break
        }
        say("You arrive together. ${advice(c, trip.names, trip.meetAt)}")
        if (cameraIsOurs && !calm) world.orbit(60.0, geo(here), 650.0, -38.0)
    }

    private suspend fun drive(world: ImmersiveView) {
        val legs = awaitLegs() ?: return
        val leg = legs[driver]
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
        world.setRoute(line, RouteOptions(color = PEOPLE[driver]))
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
        val track = awaitLegs()?.first()?.track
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

    private suspend fun awaitLegs(): List<Leg>? {
        loading?.join()
        if (legs.isNotEmpty()) return legs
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

    /** You at the foot of a tall picture, and the friend who starts farthest from you at the top. */
    private fun overviewHeading(): Double {
        val you = trip.people.first().spot.location
        return bearing(you, trip.people.map { it.spot.location }.maxBy { metresBetween(you, it) })
    }

    private fun overview(world: ImmersiveView, points: List<LatLng>, heading: Double = overviewHeading(), closest: Double = 900.0): CameraLookAt {
        val free = (world.height - topCover() - bottomCover()).coerceAtLeast(1)
        val fit = frame(points, world.width.coerceAtLeast(1) / free.toDouble(), heading, -56.0, FOV * free / world.height.coerceAtLeast(1), closest, room = 1.3)
        return CameraLookAt(geo(fit.center), fit.distanceM, heading, -56.0, null, FOV)
    }

    private fun ImmersiveView.stand(person: Int, at: LatLng, name: String = trip.names[person]): MarkerHandle {
        return addMarker(MarkerOptions(geo(at), id = "person:$person", label = name, kind = MarkerKind.PIN, color = PEOPLE[person], glyph = name.take(1).uppercase(), rank = 0))
    }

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

    /** True while the camera is above where clouds would be: a live overcast sky would hide the whole city. */
    private var aloft = false
        set(value) {
            if (field == value) return
            field = value
            applySky()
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
        world.setWeather(weather ?: if (aloft) Weather.CLEAR else liveWeather)
    }

    // --- Controls ---

    private fun setUpControls() {
        findViewById<View>(R.id.close3dButton).setOnClickListener { finish() }
        findViewById<View>(R.id.veilClose).setOnClickListener { finish() }
        findViewById<View>(R.id.veilRetry).setOnClickListener { createWorld(light = retriedLight) }
        findViewById<View>(R.id.previousPlace).setOnClickListener { choose(trip.selected - 1) }
        findViewById<View>(R.id.nextPlace).setOnClickListener { choose(trip.selected + 1) }
        findViewById<View>(R.id.shareButton).setOnClickListener { sharePostcard() }
        findViewById<View>(R.id.filmButton).setOnClickListener { makeFilm() }
        findViewById<View>(R.id.filmClose).setOnClickListener { closeFilm() }
        findViewById<View>(R.id.filmSend).setOnClickListener { filmFile().let { send(it, "video/mp4") } }
        findViewById<View>(R.id.filmSave).setOnClickListener { saveFilm() }
        onBackPressedDispatcher.addCallback(this, leaveFilm)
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
        trip.names.forEachIndexed { i, name ->
            who.addChoice(name, i == driver) {
                if (driver != i) {
                    driver = i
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
        meetingHour()?.toFloat()?.let {
            if (hour != null) slider.value = it
            hourText.text = if (hour != null) "Light when you meet, ${clock(it)}" else "You meet after dark, at ${clock(it)}. Slide to see it."
        }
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
        return clockTime(LocalDate.now().atTime(m / 60, m % 60).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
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
        findViewById<TextView>(R.id.overlayTimes).text = trip.names.zip(chosen.times).joinToString(" · ") { (name, s) -> "$name ${duration(s)}" }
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
            findViewById<View>(R.id.filmPanel).setPadding(bars.left + 24.dp(), bars.top, bars.right + 24.dp(), bars.bottom)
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
            val message = invitation()
            val file = picture?.let { attempt { withContext(Dispatchers.IO) { postcard(it, c) } }.getOrNull() }
            send(file, "image/jpeg", message)
        }
    }

    private fun send(file: File?, type: String, message: String = invitation()) {
        val send = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, message)
        if (file == null) {
            send.type = "text/plain"
        } else {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            send.setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = android.content.ClipData.newRawUri(null, uri)
        }
        startActivity(Intent.createChooser(send, "Send this place"))
    }

    private fun invitation() = buildString {
        val c = chosen
        append("Let's meet at ${c.spot.name}")
        trip.meetAt?.let { append(", ${dayAndTime(it)}") }
        append(". ")
        // Whoever reads this is not the "You" of this phone.
        val names = listOf("Me") + trip.names.drop(1)
        append(trip.meetAt?.let { at -> "When to leave: " + names.zip(c.times).joinToString { (name, s) -> "$name ${clockTime(leaveAt(at, s))}" } }
            ?: ("Travel times: " + names.zip(c.times).joinToString { (name, s) -> "$name ${duration(s)}" }))
        append(".")
        c.spot.pin?.let { append(" Mappls Pin: $it") }
    }

    // --- A film of it ---

    private var film: Job? = null
    private fun filmFile() = File(File(cacheDir, "shared").apply { mkdirs() }, "meeting.mp4")

    private val leaveFilm = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeFilm()
    }

    private fun makeFilm() {
        val world = world?.takeIf { ready } ?: return
        if (film != null) return
        script?.cancel()
        endDrive()
        showFilm(making = true)
        film = lifecycleScope.launch {
            val legs = awaitLegs()
            if (legs == null) {
                closeFilm()
                return@launch
            }
            drawTrip(moving = true)
            aloft = true
            world.setHighlight(null)
            world.setViewInsets(0, 0, 0, 0, false)
            val preview = findViewById<ImageView>(R.id.filmPreview)
            val bar = findViewById<LinearProgressIndicator>(R.id.filmProgress)
            val made = attempt {
                Film(world, trip, legs) { person, name, at -> world.stand(person, at, name) }.make(filmFile()) { picture, share ->
                    // The film goes on drawing into its picture, so the preview is a small copy.
                    val percent = (share * 100).toInt()
                    if (percent != bar.progress || percent == 0) {
                        bar.progress = percent
                        preview.setImageBitmap(Bitmap.createScaledBitmap(picture, picture.width / 2, picture.height / 2, true))
                    }
                }
            }
            made.onSuccess { showFilm(making = false) }.onFailure {
                Log.w(TAG, "No film", it)
                toast("Couldn't make the film on this phone.")
                closeFilm()
            }
        }
    }

    private fun showFilm(making: Boolean) {
        leaveFilm.isEnabled = true
        findViewById<View>(R.id.filmPanel).isVisible = true
        findViewById<TextView>(R.id.filmTitle).text = if (making) "Making your film…" else "Your film is ready"
        findViewById<LinearProgressIndicator>(R.id.filmProgress).apply { if (making) progress = 0; isVisible = making }
        findViewById<ImageView>(R.id.filmPreview).apply { if (making) setImageDrawable(null) }
        findViewById<View>(R.id.filmButtons).isVisible = !making
        findViewById<View>(R.id.filmSave).isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        // One of its own: a drawable shared by two views is drawn at the size of either.
        val lastPicture = findViewById<ImageView>(R.id.filmPreview).drawable?.constantState?.newDrawable(resources)
        findViewById<VideoView>(R.id.filmPlayer).apply {
            isVisible = !making
            if (!making) {
                // Until its first frame is there a player is a hole, with the 3D city behind it.
                background = lastPicture
                setOnInfoListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) background = null
                    false
                }
                setOnPreparedListener { it.isLooping = true; start() }
                setOnErrorListener { _, _, _ -> isVisible = false; true } // the last frame stays; it can still be sent
                setVideoPath(filmFile().path)
            }
        }
    }

    /** Also the way to stop one that is being made. */
    private fun closeFilm() {
        val making = film
        film = null
        leaveFilm.isEnabled = false
        findViewById<VideoView>(R.id.filmPlayer).apply { stopPlayback(); isVisible = false }
        findViewById<View>(R.id.filmPanel).isVisible = false
        making?.cancel()
        // The engine is handed back to the display only once the film has let go of it.
        lifecycleScope.launch {
            making?.join()
            if (film != null) return@launch
            layOut()
            val next = if (scene == Scene.DRIVE) Scene.PLACE else scene
            // Flown while nobody sees it, a scene comes back looking at the ground.
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) play(next) else resumeWith = next
        }
    }

    private fun saveFilm() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        lifecycleScope.launch {
            attempt {
                withContext(Dispatchers.IO) {
                    val about = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, "Meet at ${chosen.spot.name}.mp4")
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Meet in the Middle")
                    }
                    val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, about) ?: error("No place for the film")
                    contentResolver.openOutputStream(uri)!!.use { out -> filmFile().inputStream().use { it.copyTo(out) } }
                }
            }.onSuccess { toast("Saved to Movies.") }.onFailure { toast("Couldn't save the film.") }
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
        canvas.drawText(trip.meetAt?.let { dayAndTime(it).replaceFirstChar(Char::uppercase) } ?: c.times.map(::duration).joined().plus(" away"), unit, picture.height - unit * 1.2f, paint)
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
        if (findViewById<View?>(R.id.filmProgress)?.isShown == true) {
            toast("The film stopped because you left. Start it again to make it.")
            closeFilm()
        } else if (ready && film == null) {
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
        // Out of sight for a moment, to send the invitation say, is no reason to load the city again.
        // Once Android really wants the memory it asks with a higher level.
        if (level != TRIM_MEMORY_UI_HIDDEN) world?.onTrimMemory(level)
    }

    override fun onDestroy() {
        if (watching) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(connection)
        destroyWorld()
        copier.quitSafely()
        super.onDestroy()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun geo(p: LatLng) = GeoPoint(p.lng, p.lat)
    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "MeetWorld"
        private const val OFFLINE = "You're offline. The 3D city opens as soon as you're connected."
        private const val CASING = 0x101A3A
        private const val OTHER = 0x6B6D76
        private const val FOV = 45.0
        private const val DRIVE_SPEED = 3.0

        /** The engine draws with OpenGL ES 3. */
        fun isSupported(context: Context): Boolean =
            (context.getSystemService(ACTIVITY_SERVICE) as ActivityManager).deviceConfigurationInfo.reqGlEsVersion >= 0x30000
    }
}
