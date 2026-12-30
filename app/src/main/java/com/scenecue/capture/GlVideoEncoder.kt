package com.scenecue.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.util.Log
import android.view.Surface
import java.io.File

/**
 * Hardware H.264 (`video/avc`) MediaCodec + MediaMuxer + EGL14 surface encoder driven directly
 * from the ARCore GLSurfaceView render thread.
 *
 * Reuses the current EGLContext (matching its EGL_CONFIG_ID when possible) so the ARCore
 * `samplerExternalOES` camera texture can be rendered into the encoder surface with zero CPU
 * readback and exact 1:1 frame-to-pose timestamp synchronization via `eglPresentationTimeANDROID`.
 */
internal class GlVideoEncoder(
    private val outputFile: File,
    val width: Int,
    val height: Int,
    val bitrateBps: Int,
    val fps: Int
) {
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var ownsEncoderContext: Boolean = false
    private var trackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private val bufferInfo = MediaCodec.BufferInfo()
    private var started: Boolean = false

    fun isStarted(): Boolean = started

    fun startOnGlThread() {
        check(!started) { "GlVideoEncoder already started" }
        outputFile.parentFile?.mkdirs()

        val currentDisplay = EGL14.eglGetCurrentDisplay()
        val currentContext = EGL14.eglGetCurrentContext()
        if (currentDisplay == EGL14.EGL_NO_DISPLAY || currentContext == EGL14.EGL_NO_CONTEXT) {
            throw IllegalStateException("startOnGlThread must be called with a current EGL display/context")
        }

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val localCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            localCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = localCodec.createInputSurface()
            localCodec.start()

            val localMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val eglConfig = chooseRecordableEglConfig(currentDisplay)
            val curCfgId = IntArray(1)
            val encCfgId = IntArray(1)
            val gotCurId = EGL14.eglQueryContext(currentDisplay, currentContext, EGL14.EGL_CONFIG_ID, curCfgId, 0)
            val gotEncId = EGL14.eglGetConfigAttrib(currentDisplay, eglConfig, EGL14.EGL_CONFIG_ID, encCfgId, 0)
            val sameConfig = gotCurId && gotEncId && curCfgId[0] == encCfgId[0]

            val encCtx: EGLContext
            val ownsCtx: Boolean
            if (sameConfig) {
                encCtx = currentContext
                ownsCtx = false
            } else {
                val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
                val sharedCtx = EGL14.eglCreateContext(currentDisplay, eglConfig, currentContext, ctxAttribs, 0)
                if (sharedCtx == null || sharedCtx == EGL14.EGL_NO_CONTEXT) {
                    runCatching { localMuxer.release() }
                    runCatching { surface.release() }
                    throw IllegalStateException("eglCreateContext(shared) failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                }
                encCtx = sharedCtx
                ownsCtx = true
            }

            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            val eglSurf = EGL14.eglCreateWindowSurface(currentDisplay, eglConfig, surface, surfaceAttribs, 0)
            if (eglSurf == null || eglSurf == EGL14.EGL_NO_SURFACE) {
                if (ownsCtx) {
                    runCatching { EGL14.eglDestroyContext(currentDisplay, encCtx) }
                }
                runCatching { localMuxer.release() }
                runCatching { surface.release() }
                throw IllegalStateException("eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            }

            codec = localCodec
            muxer = localMuxer
            inputSurface = surface
            eglDisplay = currentDisplay
            encoderEglSurface = eglSurf
            encoderEglContext = encCtx
            ownsEncoderContext = ownsCtx
            trackIndex = -1
            muxerStarted = false
            started = true
        } catch (t: Throwable) {
            runCatching { localCodec.stop() }
            runCatching { localCodec.release() }
            throw t
        }
    }

    /**
     * Render one camera frame into the encoder EGLSurface at presentation timestamp [ptsNs]
     * (monotonic nanoseconds starting at 0 for the first frame), then restore the caller's
     * EGL surfaces/context and drain available encoded output buffers.
     */
    fun encodeFrame(ptsNs: Long, drawFrame: () -> Unit) {
        if (!started) return
        val display = eglDisplay
        val encSurf = encoderEglSurface
        val encCtx = encoderEglContext
        if (display == EGL14.EGL_NO_DISPLAY || encSurf == EGL14.EGL_NO_SURFACE || encCtx == EGL14.EGL_NO_CONTEXT) {
            return
        }

        val prevDisplay = EGL14.eglGetCurrentDisplay()
        val prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val prevCtx = EGL14.eglGetCurrentContext()

        var switched = false
        try {
            if (!EGL14.eglMakeCurrent(display, encSurf, encSurf, encCtx)) {
                throw IllegalStateException("eglMakeCurrent(encoder) failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            }
            switched = true
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawFrame()
            GLES20.glFlush()
            EGLExt.eglPresentationTimeANDROID(display, encSurf, ptsNs)
            EGL14.eglSwapBuffers(display, encSurf)
        } finally {
            if (switched && prevDisplay != EGL14.EGL_NO_DISPLAY && prevCtx != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(prevDisplay, prevDraw, prevRead, prevCtx)
            }
        }
        drainEncoder(endOfStream = false)
    }

    /** Signal EOS, flush remaining H.264 packets into MP4, and release all GL/codec/muxer resources. */
    fun stopOnGlThread() {
        if (!started) {
            releaseResources()
            return
        }
        try {
            drainEncoder(endOfStream = true)
        } catch (t: Throwable) {
            Log.w(TAG, "drainEncoder(EOS) warning: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            releaseResources()
            started = false
        }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val localCodec = codec ?: return
        val localMuxer = muxer ?: return

        if (endOfStream) {
            runCatching { localCodec.signalEndOfInputStream() }
        }

        val timeoutUs = if (endOfStream) EOS_TIMEOUT_US else 0L
        val maxIterations = if (endOfStream) MAX_EOS_DRAIN_ITERS else MAX_FRAME_DRAIN_ITERS
        var tryAgainCount = 0

        for (iter in 0 until maxIterations) {
            val outIndex = localCodec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    tryAgainCount++
                    if (tryAgainCount >= MAX_EOS_TRY_AGAIN) {
                        Log.w(TAG, "Timed out waiting for EOS from video encoder")
                        break
                    }
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxerStarted) {
                        Log.w(TAG, "Encoder output format changed twice; ignoring")
                    } else {
                        trackIndex = localMuxer.addTrack(localCodec.outputFormat)
                        localMuxer.start()
                        muxerStarted = true
                    }
                }
                outIndex < 0 -> {
                    // Ignore deprecated/informational status codes.
                }
                else -> {
                    tryAgainCount = 0
                    val encodedData = localCodec.getOutputBuffer(outIndex)
                    if (encodedData != null) {
                        val flags = bufferInfo.flags
                        if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            bufferInfo.size = 0
                        }
                        if (bufferInfo.size > 0) {
                            if (!muxerStarted) {
                                trackIndex = localMuxer.addTrack(localCodec.outputFormat)
                                localMuxer.start()
                                muxerStarted = true
                            }
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            localMuxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                        }
                        localCodec.releaseOutputBuffer(outIndex, false)
                        if ((flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    } else {
                        localCodec.releaseOutputBuffer(outIndex, false)
                    }
                }
            }
        }
    }

    private fun releaseResources() {
        val display = eglDisplay
        val encSurf = encoderEglSurface
        if (display != EGL14.EGL_NO_DISPLAY && encSurf != EGL14.EGL_NO_SURFACE) {
            runCatching { EGL14.eglDestroySurface(display, encSurf) }
        }
        val encCtx = encoderEglContext
        if (ownsEncoderContext && display != EGL14.EGL_NO_DISPLAY && encCtx != EGL14.EGL_NO_CONTEXT) {
            runCatching { EGL14.eglDestroyContext(display, encCtx) }
        }
        encoderEglSurface = EGL14.EGL_NO_SURFACE
        encoderEglContext = EGL14.EGL_NO_CONTEXT
        ownsEncoderContext = false
        eglDisplay = EGL14.EGL_NO_DISPLAY

        codec?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        codec = null

        muxer?.let { m ->
            if (muxerStarted) {
                runCatching { m.stop() }
            }
            runCatching { m.release() }
        }
        muxer = null
        muxerStarted = false
        trackIndex = -1

        inputSurface?.let { s -> runCatching { s.release() } }
        inputSurface = null
    }

    /**
     * Always choose an RGBA8888 window EGLConfig (preferring EGL_RECORDABLE_ANDROID=1) for
     * MediaCodec's input Surface. Never blindly reuse a non-recordable RGB565 GLSurfaceView
     * config, which produces striped/corrupted H.264 output on some Android GPU drivers.
     */
    private fun chooseRecordableEglConfig(display: EGLDisplay): EGLConfig {
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)

        val recordableRgbaAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        if (EGL14.eglChooseConfig(display, recordableRgbaAttribs, 0, configs, 0, 1, numConfigs, 0) &&
            numConfigs[0] > 0 && configs[0] != null
        ) {
            return configs[0]!!
        }

        val rgbaAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        if (EGL14.eglChooseConfig(display, rgbaAttribs, 0, configs, 0, 1, numConfigs, 0) &&
            numConfigs[0] > 0 && configs[0] != null
        ) {
            return configs[0]!!
        }

        val minimalAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        if (EGL14.eglChooseConfig(display, minimalAttribs, 0, configs, 0, 1, numConfigs, 0) &&
            numConfigs[0] > 0 && configs[0] != null
        ) {
            return configs[0]!!
        }

        throw IllegalStateException("No compatible EGLConfig found for video encoder surface")
    }

    companion object {
        private const val TAG = "SceneCueGlEncoder"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EOS_TIMEOUT_US = 10_000L
        private const val MAX_FRAME_DRAIN_ITERS = 64
        private const val MAX_EOS_DRAIN_ITERS = 300
        private const val MAX_EOS_TRY_AGAIN = 40
    }
}
