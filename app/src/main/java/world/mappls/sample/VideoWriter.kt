package world.mappls.sample

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Writes pictures, one after another, into an MP4 at [fps] frames a second. How long a picture took
 * to make does not matter: each gets the time it has in the film. Not for two threads at once.
 *
 * The pictures go to the encoder through the GPU. Writing them into its buffers is simpler, but
 * some encoders describe the layout of those wrongly, and the film comes out as green stripes.
 */
class VideoWriter(file: File, width: Int, height: Int, private val fps: Int) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private var muxer: MediaMuxer? = null
    private var canvas: EncoderCanvas? = null
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var frames = 0
    private var started = false

    init {
        try {
            codec.configure(
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            canvas = EncoderCanvas(codec.createInputSurface(), width, height)
            codec.start()
            started = true
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    fun add(picture: Bitmap) {
        drain(toTheEnd = false) // or a full encoder would keep the next picture waiting for ever
        canvas!!.draw(picture, frames++ * 1_000_000_000L / fps)
    }

    /** Ends the film. Without this the file cannot be played. */
    fun finish() {
        codec.signalEndOfInputStream()
        drain(toTheEnd = true)
        muxer?.stop()
    }

    fun release() {
        if (started) runCatching { codec.stop() }
        codec.release()
        canvas?.release()
        runCatching { muxer?.release() }
    }

    private fun drain(toTheEnd: Boolean) {
        val muxer = muxer ?: return
        var idle = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (toTheEnd) 10_000 else 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                }
                index >= 0 -> {
                    idle = 0
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!toTheEnd) return
                    check(++idle < 500) { "The encoder did not finish" }
                }
            }
        }
    }
}

/** Draws pictures onto an encoder's input [surface], each with its own time. */
private class EncoderCanvas(private val surface: Surface, private val width: Int, private val height: Int) {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0

    // Two triangles over the whole picture. A bitmap starts at the top, GL at the bottom.
    private val corners = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
    }

    init {
        try {
            check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)) { "No EGL" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val wanted = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
            )
            EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, IntArray(1), 0)
            val config = configs[0] ?: error("No way to draw for the encoder")
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            here {
                program = GLES20.glCreateProgram()
                for ((type, code) in listOf(GLES20.GL_VERTEX_SHADER to VERTEX, GLES20.GL_FRAGMENT_SHADER to FRAGMENT)) {
                    val shader = GLES20.glCreateShader(type)
                    GLES20.glShaderSource(shader, code)
                    GLES20.glCompileShader(shader)
                    GLES20.glAttachShader(program, shader)
                }
                GLES20.glLinkProgram(program)
                val linked = IntArray(1)
                GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
                check(linked[0] == GLES20.GL_TRUE) { "The encoder's shader did not link" }
                val texture = IntArray(1)
                GLES20.glGenTextures(1, texture, 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0])
                for (side in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, side, GLES20.GL_NEAREST)
                for (side in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, side, GLES20.GL_CLAMP_TO_EDGE)
            }
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    fun draw(picture: Bitmap, timeNs: Long) = here {
        GLES20.glViewport(0, 0, width, height)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, picture, 0)
        GLES20.glUseProgram(program)
        val at = GLES20.glGetAttribLocation(program, "at")
        GLES20.glEnableVertexAttribArray(at)
        GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, corners)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, window, timeNs)
        check(EGL14.eglSwapBuffers(display, window)) { "The encoder took no picture" }
    }

    /** Coroutines change threads and GL is bound to one, so it is held only while it is used. */
    private inline fun here(block: () -> Unit) {
        check(EGL14.eglMakeCurrent(display, window, window, context)) { "Could not draw for the encoder" }
        try {
            block()
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        }
    }

    // The display is the whole app's, the 3D engine's too: it must not be terminated here.
    fun release() {
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        surface.release()
    }

    private companion object {
        const val VERTEX = "attribute vec2 at; varying vec2 p; void main() { p = vec2(at.x + 1.0, 1.0 - at.y) * 0.5; gl_Position = vec4(at, 0.0, 1.0); }"
        const val FRAGMENT = "precision mediump float; varying vec2 p; uniform sampler2D picture; void main() { gl_FragColor = vec4(texture2D(picture, p).rgb, 1.0); }"
    }
}
