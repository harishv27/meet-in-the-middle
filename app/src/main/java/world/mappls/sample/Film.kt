package world.mappls.sample

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.text.TextPaint
import android.text.TextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import world.mappls.immersive.AnimateOptions
import world.mappls.immersive.CameraLookAt
import world.mappls.immersive.GeoPoint
import world.mappls.immersive.ImmersiveView
import world.mappls.immersive.MarkerHandle
import world.mappls.immersive.NotWhole
import world.mappls.immersive.Quality
import world.mappls.immersive.QualitySetting
import world.mappls.sdk.LatLng
import java.io.File
import kotlin.coroutines.resume

/**
 * A short film of the meeting to send as the invitation: the place, everyone on their way to it on
 * one clock, and the last look before you arrive with the time each has to leave.
 *
 * Every frame is drawn, waited for and written by itself, so the film is as smooth and as sharp
 * from a slow phone as from a fast one. It only takes longer.
 */
class Film(
    private val world: ImmersiveView,
    private val trip: Trip,
    private val legs: List<Leg>,
    /** Puts someone on the road; the film moves them. */
    private val mover: (person: Int, name: String, at: LatLng) -> MarkerHandle,
) {
    private class Words(val small: String, val big: String, val lines: List<Pair<Int, String>>)

    private class Shot(val seconds: Double, val camera: (Double) -> CameraLookAt, val move: (Double) -> Unit, val words: (Double) -> Words)

    private val chosen = trip.candidates[trip.selected]
    private val here = chosen.spot.location
    // Whoever gets the film is not the "You" of the phone that made it.
    private val names = trip.names.mapIndexed { i, name -> if (i == 0) "Me" else name }
    private val whenWords = trip.meetAt?.let(::dayAndTime)?.replaceFirstChar(Char::uppercase)

    /** [shown] gets each finished picture and how much of the film is done; it must not keep the picture. */
    suspend fun make(file: File, shown: (Bitmap, Double) -> Unit) {
        world.setStepped(true)
        // However this ends, the engine goes back to the display. Nothing that suspends may come
        // before these lines: once cancelled, it would throw and they would never run.
        try {
            film(file, shown)
        } finally {
            world.clearCaptureSize()
            world.setStepped(false)
        }
    }

    private suspend fun film(file: File, shown: (Bitmap, Double) -> Unit) {
        val picture = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val shots = listOf(thePlace(), together(), theArrival())
        val total = shots.sumOf { (it.seconds * FPS).toInt() }
        var done = 0
        val writer = withContext(Dispatchers.Default) { VideoWriter(file, WIDTH, HEIGHT, FPS) }
        try {
            sizeTo(WIDTH, HEIGHT)
            look(shots.first().camera(0.0))
            step(100.0)
            capture(picture)
            // Shadows and the like can cost half a second a frame on a weak GPU: minutes for a film.
            val before = System.nanoTime()
            repeat(3) { step(33.0); capture(picture) }
            if (System.nanoTime() - before > 3 * 120_000_000L && world.getQuality() > Quality.MEDIUM) world.setQuality(QualitySetting.MEDIUM)
            for (shot in shots) {
                val frames = (shot.seconds * FPS).toInt()
                shot.move(0.0)
                look(shot.camera(0.0))
                // Names are held back while the camera is fast, so let the world's time pass first.
                repeat(12) { step(100.0) }
                whole(atMostMs = 12_000)
                for (i in 0 until frames) {
                    val t = i / (frames - 1.0)
                    shot.move(t)
                    look(shot.camera(t))
                    step(1000.0 / FPS)
                    drawn(atMostMs = 250)
                    capture(picture)
                    withContext(Dispatchers.Default) {
                        letter(Canvas(picture), shot.words(t))
                        writer.add(picture)
                    }
                    shown(picture, ++done / total.toDouble())
                }
            }
            withContext(Dispatchers.Default) { writer.finish() }
        } finally {
            withContext(NonCancellable + Dispatchers.Default) { writer.release() }
        }
    }

    // --- The shots ---

    private fun thePlace() = Shot(
        4.5,
        camera = { t -> eased(t).let { e -> CameraLookAt(geo(here), 2_600.0 * Math.pow(0.2, e), 330.0 + 55 * e, -52.0 + 22 * e, null, FOV) } },
        move = {},
        words = { Words(if (trip.people.size > 2) "Let's all meet" else "Let's meet", chosen.spot.name, listOfNotNull(whenWords?.let { Color.WHITE to it })) },
    )

    private fun together(): Shot {
        val heading = bearing(trip.people.first().spot.location, trip.people.last().spot.location)
        val markers = arrayOfNulls<MarkerHandle>(legs.size)
        fun places(t: Double) = legs.mapIndexed { i, leg -> leg.track.at(progress(t * chosen.worstS, chosen.times[i], chosen.worstS)) }
        return Shot(
            6.5,
            camera = { t ->
                val f = frame(places(t) + here, WIDTH / (HEIGHT * FREE), heading, -56.0, FOV * FREE, 700.0, room = 1.35)
                CameraLookAt(geo(f.center), f.distanceM, heading, -56.0, null, FOV)
            },
            move = { t -> places(t).forEachIndexed { i, at -> (markers[i] ?: mover(i, names[i], at).also { markers[i] = it }).setPosition(geo(at)) } },
            words = { t ->
                val left = ((1 - t) * chosen.worstS).toInt()
                val clock = trip.meetAt?.let { clockTime(it - left * 1000L) } ?: if (left < 30) "Everyone is there" else "${duration(left)} to go"
                Words("Everyone on their way", clock, names.mapIndexed { i, name ->
                    val waits = left - chosen.times[i]
                    colourOf(i) to when {
                        waits > 30 -> "$name leaves in ${duration(waits)}"
                        left < 30 -> "$name is there"
                        else -> "$name ${duration(left)}"
                    }
                })
            },
        )
    }

    private fun theArrival(): Shot {
        val from = bearing(legs.first().track.let { it.atMetres(it.lengthM - 150) }, here)
        return Shot(
            4.5,
            camera = { t -> eased(t).let { e -> CameraLookAt(geo(here), 330.0 - 150 * e, from - 25 + 45 * e, -30.0 + 9 * e, null, FOV) } },
            // Everyone has arrived: their pins would only stand on top of the place's own.
            move = { t -> if (t == 0.0) world.clearMarkers("person:") },
            words = {
                Words(
                    if (trip.meetAt == null) "How far everyone has" else "When to leave", chosen.spot.name,
                    names.mapIndexed { i, name -> colourOf(i) to "$name ${trip.meetAt?.let { clockTime(leaveAt(it, chosen.times[i])) } ?: duration(chosen.times[i])}" } +
                        listOfNotNull(chosen.spot.pin?.let { Color.WHITE to "Mappls Pin $it" }),
                )
            },
        )
    }

    // --- What is written on them ---

    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)

    private fun letter(canvas: Canvas, words: Words) {
        val room = WIDTH - 2 * SIDE
        val lines = words.lines
        var y = HEIGHT - 72f - lines.size * 40f
        paint.shader = LinearGradient(0f, y - 260, 0f, HEIGHT.toFloat(), intArrayOf(0, 0xE00B0D12.toInt(), 0xF80B0D12.toInt()), floatArrayOf(0f, 0.42f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, y - 260, WIDTH.toFloat(), HEIGHT.toFloat(), paint)
        paint.shader = null
        fun line(text: String, size: Float, bold: Boolean, colour: Int, x: Float, at: Float) {
            paint.textSize = size
            paint.isFakeBoldText = bold
            paint.color = colour
            canvas.drawText(TextUtils.ellipsize(text, paint, WIDTH - SIDE - x, TextUtils.TruncateAt.END).toString(), x, at, paint)
        }
        line(words.small, 28f, false, 0xFFC3C6D1.toInt(), SIDE, y - 92)
        paint.isFakeBoldText = true
        paint.textSize = 56f
        line(words.big, (56f * room / paint.measureText(words.big)).coerceIn(38f, 56f), true, Color.WHITE, SIDE, y - 30)
        for ((colour, text) in lines) {
            y += 40
            val plain = colour == Color.WHITE
            if (!plain) {
                paint.color = colour
                canvas.drawCircle(SIDE + 9, y - 10, 9f, paint)
            }
            line(text, 28f, false, Color.WHITE, if (plain) SIDE else SIDE + 32, y)
        }
        // The engine's picture has no mark in it, and a shared one has to carry it.
        paint.textSize = 22f
        paint.isFakeBoldText = false
        paint.color = 0xFFC3C6D1.toInt()
        canvas.drawText(CREDIT, WIDTH - SIDE - paint.measureText(CREDIT), HEIGHT - 28f, paint)
    }

    // --- The engine, one frame at a time ---

    private fun look(at: CameraLookAt) = world.setCamera(at, AnimateOptions(animate = false))

    private suspend fun step(ms: Double): Boolean =
        suspendCancellableCoroutine { waiting -> world.step(ms) { if (waiting.isActive) waiting.resume(it) } }

    private suspend fun whole(atMostMs: Long) {
        val until = System.nanoTime() + atMostMs * 1_000_000
        while (!world.isWhole && System.nanoTime() < until) {
            step(0.0)
            if (!world.isWhole) delay(15)
        }
    }

    /** Like [whole], for a moving camera: names come and go with it, so they are never all there. */
    private suspend fun drawn(atMostMs: Long) {
        val until = System.nanoTime() + atMostMs * 1_000_000
        while (!world.isWhole && System.nanoTime() < until) {
            val missing = suspendCancellableCoroutine { waiting -> world.whyNotWhole { if (waiting.isActive) waiting.resume(it) } }
            if (missing.all { it in PASSING }) return
            delay(10)
            step(0.0)
        }
    }

    private suspend fun sizeTo(width: Int, height: Int) {
        val refused = suspendCancellableCoroutine { waiting -> world.setCaptureSize(width / 2, height / 2, 2.0) { if (waiting.isActive) waiting.resume(it) } }
        if (refused != null) throw refused
    }

    private suspend fun capture(into: Bitmap) {
        val refused = suspendCancellableCoroutine { waiting -> world.captureFrame(into) { _, e -> if (waiting.isActive) waiting.resume(e) } }
        if (refused != null) throw refused
    }

    private fun geo(p: LatLng) = GeoPoint(p.lng, p.lat)
    private fun eased(t: Double) = t * t * (3 - 2 * t)

    companion object {
        const val WIDTH = 720
        const val HEIGHT = 1280
        private const val FPS = 30
        private const val FOV = 45.0
        private const val SIDE = 44f
        private val PASSING = setOf(NotWhole.NAMES, NotWhole.NAME_TILES, NotWhole.MODELS_TO_ASK, NotWhole.WORKERS)
        private const val CREDIT = "© MAPPLS"

        /** The share of the picture's height that the words leave free, above and below alike. */
        private const val FREE = 0.6
    }
}
