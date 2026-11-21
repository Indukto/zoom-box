package eu.indukto.zoombox.color

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Runs the same film-effect fragment shader as the live preview over a decoded
 * bitmap, using an offscreen EGL PBuffer context, and returns the graded
 * result as a new [Bitmap].
 *
 * This is the GPU still-capture counterpart to [LutPreviewRenderer]. It reuses
 * the exact shader sources ([LutPreviewRenderer.FRAG_SHADER] /
 * [LutPreviewRenderer.FRAG_SHADER_NO_3D] / [LutPreviewRenderer.EFFECT_VERT_SHADER])
 * so preview and capture can never drift apart. Grain runs in both, but a
 * still is one instant of it: capture keeps the authored strength and seed,
 * while the viewfinder re-keys the field on a film cadence and runs it a
 * little lighter (see [LutPreviewRenderer.drawEffectPass]).
 *
 * EGL setup is amortised across captures: all GL work runs on one dedicated
 * thread ([glThread]) and the EGL display/context are created once and reused,
 * so consecutive shutter taps don't pay eglInitialize/eglCreateContext again.
 * The PBuffer surface is recreated only when the capture dimensions change.
 *
 * Safety contract: [process] returns `null` on *any* EGL/shader/readback
 * failure instead of throwing, so the caller always has the CPU pipeline as a
 * fallback. It is still device-dependent code and should be validated on
 * real Adreno/Mali hardware before being enabled in production.
 */
class GpuCaptureProcessor {

    // A GL context can only be current on one thread at a time, and the capture
    // pipeline runs on Dispatchers.IO whose worker thread may change between
    // shots. Pinning all EGL work to this single thread is what makes context
    // reuse safe; it also serialises captures, which is already guaranteed by
    // the caller's single-capture guard.
    private val glThread = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GpuCaptureThread").apply { isDaemon = true }
    }

    // EGL objects below are only ever touched from [glThread], so no extra
    // synchronisation is needed.
    private var display: EGLDisplay? = null
    private var config: EGLConfig? = null
    private var context: EGLContext? = null
    private var surface: EGLSurface? = null
    private var surfaceW = 0
    private var surfaceH = 0

    /**
     * Grades [source] on the GL thread and returns the result, or `null` on
     * any failure (the caller falls back to the CPU filter). Blocks the
     * calling thread until the GPU work completes.
     */
    fun process(
        source: Bitmap,
        params: RetroRenderParams,
        lut: CubeLut? = null,
        grainSeed: Int = 0
    ): Bitmap? {
        val w = source.width
        val h = source.height
        if (w <= 0 || h <= 0) return null

        return try {
            glThread.submit(Callable<Bitmap?> {
                if (!ensureContext()) return@Callable null
                if (!ensureSurface(w, h)) return@Callable null
                if (!EGL14.eglMakeCurrent(display!!, surface!!, surface!!, context!!)) {
                    // Cached EGL handles can outlive their validity: a GPU
                    // reset, or another component terminating the shared
                    // default display, leaves them dangling but non-null —
                    // ensureContext() then keeps "succeeding" forever and
                    // every capture fails (or renders into a zombie context
                    // that reads back black). Drop the dead objects and
                    // rebuild once before deferring to the CPU filter.
                    Log.w(TAG, "eglMakeCurrent failed; rebuilding EGL context once")
                    invalidateContext()
                    if (!ensureContext() || !ensureSurface(w, h)) return@Callable null
                    if (!EGL14.eglMakeCurrent(display!!, surface!!, surface!!, context!!)) {
                        Log.e(TAG, "eglMakeCurrent failed after rebuild")
                        return@Callable null
                    }
                }
                render(source, params, lut, grainSeed)
            }).get()
        } catch (e: Exception) {
            Log.e(TAG, "GPU capture failed; CPU fallback will be used", e)
            null
        }
    }

    /**
     * Creates (once) and returns the shared EGL display + context. Returns
     * false on any failure; a failed attempt is not cached, so a later call
     * retries from scratch.
     */
    private fun ensureContext(): Boolean {
        if (display != null && context != null) return true
        return try {
            val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY) ?: return false
            if (d == EGL14.EGL_NO_DISPLAY) return false
            val version = IntArray(2)
            if (!EGL14.eglInitialize(d, version, 0, version, 1)) return false

            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(d, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0
            ) return false
            val cfg = configs[0] ?: return false

            val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            val c = EGL14.eglCreateContext(d, cfg, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            if (c == null || c == EGL14.EGL_NO_CONTEXT) return false

            display = d
            config = cfg
            context = c
            true
        } catch (e: Exception) {
            Log.e(TAG, "EGL context setup failed", e)
            false
        }
    }

    /**
     * Ensures a PBuffer surface of exactly [w] x [h] is current; recreates it
     * when the previous capture had different dimensions. Returns false on
     * failure.
     */
    private fun ensureSurface(w: Int, h: Int): Boolean {
        if (surface != null && surfaceW == w && surfaceH == h) return true
        destroySurface()
        val d = display ?: return false
        val cfg = config ?: return false
        val surfaceAttribs = intArrayOf(
            EGL14.EGL_WIDTH, w,
            EGL14.EGL_HEIGHT, h,
            EGL14.EGL_NONE
        )
        val s = EGL14.eglCreatePbufferSurface(d, cfg, surfaceAttribs, 0)
        if (s == null || s == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreatePbufferSurface failed")
            return false
        }
        surface = s
        surfaceW = w
        surfaceH = h
        return true
    }

    private fun destroySurface() {
        val d = display ?: return
        val s = surface ?: return
        try {
            // A surface must not be destroyed while it is current.
            EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(d, s)
        } catch (_: Exception) {
            // Best-effort teardown; a leaked PBuffer is preferable to a crash.
        }
        surface = null
    }

    /**
     * Destroys our context + surface and forgets the display handle. GL-thread
     * only. Deliberately never calls eglTerminate: the default display is
     * process-global and shared with the live preview renderer
     * (LutPreviewView), and on non-refcounted drivers eglTerminate tears down
     * EVERY context on the display — killing the viewfinder along with it.
     */
    private fun invalidateContext() {
        destroySurface()
        val d = display
        val c = context
        if (d != null && c != null) {
            try {
                EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroyContext(d, c)
            } catch (_: Exception) {
                // Best-effort teardown; a leaked context is preferable to a crash.
            }
        }
        display = null
        config = null
        context = null
    }

    /**
     * Releases the GL thread and shared EGL resources. Idempotent; safe to
     * call after a final [process]. Any capture in flight is drained first.
     */
    fun release() {
        try {
            glThread.submit { invalidateContext() }
            glThread.shutdown()
        } catch (_: Exception) {
            // Executor already shut down or rejected; nothing left to do.
        }
    }

    private fun render(
        source: Bitmap,
        params: RetroRenderParams,
        lut: CubeLut?,
        grainSeed: Int = 0
    ): Bitmap? {
        val w = source.width
        val h = source.height

        var program = compileProgram(LutPreviewRenderer.EFFECT_VERT_SHADER, LutPreviewRenderer.FRAG_SHADER)
        val has3d = program != 0
        if (!has3d) {
            Log.w(TAG, "GL_OES_texture_3D unsupported; GPU capture uses the no-LUT shader")
            program = compileProgram(LutPreviewRenderer.EFFECT_VERT_SHADER, LutPreviewRenderer.FRAG_SHADER_NO_3D)
        }
        if (program == 0) return null

        val aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        val aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        if (aPosition < 0 || aTexCoord < 0) return null

        val uTexture = GLES20.glGetUniformLocation(program, "uTexture")
        val uViewSize = GLES20.glGetUniformLocation(program, "uViewSize")
        val uLut = GLES20.glGetUniformLocation(program, "uLut")
        val uLutEnabled = GLES20.glGetUniformLocation(program, "uLutEnabled")

        // ── Input texture (manual upload so orientation is deterministic) ──
        // The bitmap is converted top-down into RGBA and uploaded so buffer
        // row 0 becomes texture row 0 (the GL bottom-left). Drawing the quad
        // with identity texcoords then puts the image upright in the FBO, and
        // glReadPixels returns rows top-down — no extra flip is required.
        val inputTex = IntArray(1)
        GLES20.glGenTextures(1, inputTex, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTex[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)

        // ── Input texture (bulk ARGB→RGBA swizzle) ──
        // See uploadSourceTexture for the swizzle itself and why it lives in
        // its own function; all we need back is the source's channel range for
        // the silent-failure guards below.
        val sourceRange = uploadSourceTexture(source, w, h)

        // ── Optional 3D LUT ──
        var lutTexture = 0
        if (has3d && lut != null) {
            lutTexture = uploadLut(lut)
        }

        // ── Spatial halation pre-pass ──
        // Quarter-res gather over the uploaded frame, composited by the effect
        // shader — the same split the preview uses, built here because a still
        // has no render loop to reuse it from. Most looks leave the knob at 0,
        // and an extra full-frame draw on a 24 MP capture is not free, so the
        // whole pass is skipped then.
        var halationProgram = 0
        var halationFbo = 0
        var halationTexture = 0
        var halationTargetW = 0
        var halationTargetH = 0
        if (params.halationStrength > 0f && params.halationRadius > 0f) {
            halationProgram = compileProgram(
                LutPreviewRenderer.EFFECT_VERT_SHADER,
                LutPreviewRenderer.HALATION_FRAGMENT_SHADER
            )
            if (halationProgram != 0) {
                halationTargetW = (w / 4).coerceAtLeast(1)
                halationTargetH = (h / 4).coerceAtLeast(1)
                val haloIds = IntArray(2)
                GLES20.glGenTextures(1, haloIds, 0)
                GLES20.glGenFramebuffers(1, haloIds, 1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, haloIds[0])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                    halationTargetW, halationTargetH, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
                )
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, haloIds[1])
                GLES20.glFramebufferTexture2D(
                    GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, haloIds[0], 0
                )
                if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    halationFbo = haloIds[1]
                    halationTexture = haloIds[0]
                    GLES20.glViewport(0, 0, halationTargetW, halationTargetH)
                    GLES20.glClearColor(0f, 0f, 0f, 0f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    GLES20.glUseProgram(halationProgram)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTex[0])
                    setIntUniform(halationProgram, "uTexture", 0)
                    val uTexel = GLES20.glGetUniformLocation(halationProgram, "uTexel")
                    if (uTexel >= 0) {
                        GLES20.glUniform2f(
                            uTexel,
                            1f / halationTargetW.toFloat(),
                            1f / halationTargetH.toFloat()
                        )
                    }
                    // Radius is authored in 1080p pixels, then converted to
                    // target texels so the glow keeps its physical size on a
                    // 24 MP frame instead of shrinking.
                    val radiusTexels = params.halationRadius * (h.toFloat() / 1080f) / 4f
                    setFloatUniform(halationProgram, "uRadius", radiusTexels.coerceAtLeast(0.5f))
                    val haloPosition = GLES20.glGetAttribLocation(halationProgram, "aPosition")
                    val haloTexCoord = GLES20.glGetAttribLocation(halationProgram, "aTexCoord")
                    drawQuad(haloPosition, haloTexCoord)
                } else {
                    Log.e(TAG, "Halation FBO incomplete; capture renders without halation")
                    GLES20.glDeleteTextures(1, intArrayOf(haloIds[0]), 0)
                    GLES20.glDeleteFramebuffers(1, intArrayOf(haloIds[1]), 0)
                    GLES20.glDeleteProgram(halationProgram)
                    halationProgram = 0
                }
            }
        }

        // ── Output FBO ──
        val fbo = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        val outputTex = IntArray(1)
        GLES20.glGenTextures(1, outputTex, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outputTex[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, outputTex[0], 0
        )
        // Declared before the draw so every early-out below can release the
        // per-capture GL objects (the EGL display/context/surface are kept and
        // reused by [process] / [ensureSurface]).
        fun cleanupCaptureGl() {
            GLES20.glDeleteFramebuffers(1, fbo, 0)
            GLES20.glDeleteTextures(1, outputTex, 0)
            GLES20.glDeleteTextures(1, inputTex, 0)
            if (lutTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(lutTexture), 0)
            if (halationFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(halationFbo), 0)
            if (halationTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(halationTexture), 0)
            if (halationProgram != 0) GLES20.glDeleteProgram(halationProgram)
            GLES20.glDeleteProgram(program)
        }

        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "GPU capture FBO incomplete")
            cleanupCaptureGl()
            return null
        }

        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTex[0])
        if (uTexture >= 0) GLES20.glUniform1i(uTexture, 0)
        if (uViewSize >= 0) GLES20.glUniform2f(uViewSize, w.toFloat(), h.toFloat())

        setFloatUniform(program, "uTemperature", params.temperature)
        setFloatUniform(program, "uTint", params.tint)
        setFloatUniform(program, "uExposure", params.exposure)
        setFloatUniform(program, "uFilmCurve", params.filmCurve)
        setFloatUniform(program, "uContrast", params.contrast)
        setFloatUniform(program, "uSaturation", params.saturation)
        setFloatUniform(program, "uVibrance", params.vibrance)
        setFloatUniform(program, "uBloomStrength", params.bloom)
        setFloatUniform(program, "uFringing", params.fringing)
        setFloatUniform(program, "uShadowTintR", params.shadowTintR)
        setFloatUniform(program, "uShadowTintG", params.shadowTintG)
        setFloatUniform(program, "uShadowTintB", params.shadowTintB)
        setFloatUniform(program, "uShadowTintStrength", params.shadowTintStrength)
        setFloatUniform(program, "uHighlightTintR", params.highlightTintR)
        setFloatUniform(program, "uHighlightTintG", params.highlightTintG)
        setFloatUniform(program, "uHighlightTintB", params.highlightTintB)
        setFloatUniform(program, "uHighlightTintStrength", params.highlightTintStrength)
        setFloatUniform(program, "uSoftFocus", params.softFocus)
        setFloatUniform(program, "uMilkyMix", params.milkyMix)
        setFloatUniform(program, "uMilkyTintR", params.milkyTintR)
        setFloatUniform(program, "uMilkyTintG", params.milkyTintG)
        setFloatUniform(program, "uMilkyTintB", params.milkyTintB)
        setFloatUniform(program, "uHighlightRolloff", params.highlightRolloff)
        setFloatUniform(program, "uFade", params.fade)
        // A capture is one instant of grain: full authored strength, the
        // deterministic capture seed and no temporal salt (the live preview
        // re-keys uGrainTime on a film cadence; see LutPreviewRenderer).
        setFloatUniform(program, "uGrainStrength", params.grainStrength)
        setFloatUniform(program, "uGrainChroma", params.grainChroma)
        setFloatUniform(program, "uGrainSeed", grainSeed.toFloat())
        setFloatUniform(program, "uGrainTime", 0f)
        // Base lattice cell, identical formula to RetroFilter's CPU path and
        // the preview shader so capture, preview and CPU all agree on grain
        // size. Scales with min(w,h); coerced to ≥1px like imageonline.
        val grainCell = ((1f + params.grainSize * 9f) * minOf(w, h) / 1800f).coerceAtLeast(1f)
        setFloatUniform(program, "uGrainCell", grainCell)
        setFloatUniform(program, "uVignette", params.vignette)
        setFloatUniform(program, "uDust", params.dust)
        setFloatUniform(program, "uScratch", params.scratch)
        setFloatUniform(program, "uLightLeak", params.lightLeak)

        // ── Spatial halation composite ──
        // Unit 4 keeps the LUT slots (1, 2) and the input (0) clear.
        if (halationTexture != 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE4)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, halationTexture)
            setIntUniform(program, "uHalationTex", 4)
            setIntUniform(program, "uHalationOn", 1)
            setFloatUniform(program, "uHalationStrength", params.halationStrength)
        } else {
            setIntUniform(program, "uHalationOn", 0)
        }

        if (has3d && lutTexture != 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexture)
            if (uLut >= 0) GLES20.glUniform1i(uLut, 1)
            if (uLutEnabled >= 0) GLES20.glUniform1i(uLutEnabled, 1)
            // Full-strength grade here: the still path has no crossfade, so
            // slot A is the only LUT bound and uLutMix stays at its default 0.
            setFloatUniform(program, "uLutStrength", params.lutStrength)
        } else if (uLutEnabled >= 0) {
            GLES20.glUniform1i(uLutEnabled, 0)
        }

        // ── Sentinel clear ──
        // glTexImage2D(.., null) leaves the attachment undefined, so a draw
        // the driver drops (lost context, a shader the GPU refused) reads back
        // whatever the allocator left there. Paint the attachment first: a
        // dropped draw then reads back as ONE flat value, which the flat-
        // readback guard below rejects instead of shipping it.
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        drawQuad(aPosition, aTexCoord)

        // ── Readback ──
        // (Deliberately per-pixel: Bitmap has no byte[]-backed creation API —
        // the array-based overloads all take ARGB ints — so an in-place byte
        // swizzle can't feed createBitmap. The upload path above is the bulk
        // win; this loop stays as the correct, well-tested decode.)
        GLES20.glFinish()
        // Drain whatever the setup left in the error queue (bounded: a driver
        // that always reports an error must not spin here) so the check after
        // the readback can only be reporting the readback itself.
        var drained = 0
        while (GLES20.glGetError() != GLES20.GL_NO_ERROR && drained < MAX_GL_ERROR_DRAIN) drained++
        val readback = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readback)
        // The readback can fail WITHOUT raising a Java exception: the driver
        // runs out of memory staging a full-sensor RGBA copy, sets
        // GL_OUT_OF_MEMORY, and leaves `readback` untouched. Android does not
        // zero direct ByteBuffers, so the next line copies recycled heap —
        // fine RGB speckle, which is exactly what a burst capture saved
        // (shutter released while the previous shot was still processing, so
        // several multi-hundred-megabyte grade passes overlapped). Reject on
        // any error and let the CPU filter produce the photo instead.
        val readbackError = GLES20.glGetError()
        if (readbackError != GLES20.GL_NO_ERROR) {
            Log.e(TAG, "glReadPixels failed (0x${Integer.toHexString(readbackError)}); rejecting capture")
            cleanupCaptureGl()
            return null
        }
        readback.position(0)
        val bytes = ByteArray(w * h * 4)
        readback.get(bytes)

        val out = IntArray(w * h)
        var outMin = 255
        var outMax = 0
        for (i in 0 until w * h) {
            val r = bytes[i * 4].toInt() and 0xFF
            val g = bytes[i * 4 + 1].toInt() and 0xFF
            val b = bytes[i * 4 + 2].toInt() and 0xFF
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            if (r < outMin) outMin = r
            if (g < outMin) outMin = g
            if (b < outMin) outMin = b
            if (r > outMax) outMax = r
            if (g > outMax) outMax = g
            if (b > outMax) outMax = b
        }

        // ── Silent-failure guard ──
        // A driver that lost the context or dropped the draw does not have to
        // raise a GL error: glReadPixels can simply hand back zeros, which
        // used to be encoded straight into the saved JPEG — the reported
        // "photo comes out completely black". When the graded output collapses
        // to ONE flat value while the source carried real content, treat the
        // readback as garbage and let the caller fall back to the CPU filter.
        // A genuinely flat scene (lens covered) is preserved: only the
        // source-not-flat/output-flat mismatch is rejected. Grain alone makes
        // any real capture non-uniform, so a flat grainy output is always
        // failure.
        if (outMin == outMax && sourceRange.min != sourceRange.max) {
            Log.e(TAG, "GPU readback is flat (0x${Integer.toHexString(outMin)}) over a non-flat source; rejecting")
            cleanupCaptureGl()
            return null
        }

        cleanupCaptureGl()

        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Per-channel range of the graded source, carried back from
     * [uploadSourceTexture] so the silent-failure guards can tell a genuinely
     * flat scene (lens covered) apart from a failed readback.
     */
    private class SourceRange(val min: Int, val max: Int)

    /**
     * Uploads [source] as an RGBA texture and returns its per-channel range.
     *
     * The upload is deliberately its own function rather than inline in
     * [render]. The swizzle needs three full-frame buffers — an IntArray, a
     * ByteArray and a direct ByteBuffer, ≈3×4 bytes/pixel, so ~144 MB at
     * 12 MP — and all three are dead the instant `glTexImage2D` has copied
     * them. Scoping them here means they are unreachable before [render]
     * allocates the equally large readback buffers instead of both sets being
     * live at once, which is the difference between fitting in the heap and
     * not when captures overlap.
     *
     * Row 0 of the upload is still row 0 of the bitmap, so the identity-
     * texcoord draw and the top-down glReadPixels readback are unchanged.
     *
     * The swizzle used to run a per-pixel Java loop with four
     * ByteBuffer.put calls per pixel — measurable JIT work per shot at full
     * sensor resolution, on top of the getPixels copy. It now does the same
     * channel reordering with one bulk array pass and one bulk buffer put:
     * getPixels (native), an unrolled ARGB→RGBA pass with sign-safe channel
     * extraction, then ByteBuffer.put(byte[]) (a single native bulk copy into
     * the direct buffer).
     */
    private fun uploadSourceTexture(source: Bitmap, w: Int, h: Int): SourceRange {
        val pixelCount = w * h
        val srcPixels = IntArray(pixelCount)
        source.getPixels(srcPixels, 0, w, 0, 0, w, h)
        val rgba = ByteBuffer.allocateDirect(pixelCount * 4).order(ByteOrder.nativeOrder())
        val rgbaArr = ByteArray(pixelCount * 4)
        var srcMin = 255
        var srcMax = 0
        var q = 0
        while (q < pixelCount) {
            val p = srcPixels[q]
            val o = q * 4
            val sr = (p shr 16) and 0xFF
            val sg = (p shr 8) and 0xFF
            val sb = p and 0xFF
            rgbaArr[o]     = sr.toByte() // R
            rgbaArr[o + 1] = sg.toByte() // G
            rgbaArr[o + 2] = sb.toByte() // B
            rgbaArr[o + 3] = (p ushr 24).toByte()           // A (sign-safe)
            if (sr < srcMin) srcMin = sr
            if (sg < srcMin) srcMin = sg
            if (sb < srcMin) srcMin = sb
            if (sr > srcMax) srcMax = sr
            if (sg > srcMax) srcMax = sg
            if (sb > srcMax) srcMax = sb
            q++
        }
        rgba.put(rgbaArr)
        rgba.position(0)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgba
        )
        return SourceRange(srcMin, srcMax)
    }

    /**
     * Uploads a [CubeLut] as an 8-bit RGB 3D texture (mirrors the preview
     * upload). Quantizes into a ByteArray with one bulk `put` instead of a
     * per-element `ByteBuffer.put` (≈107k virtual calls for a 33³ LUT),
     * then the GL driver memcpys the buffer into the texture.
     */
    private fun uploadLut(lut: CubeLut): Int {
        val n = lut.size
        val lutBytes = ByteArray(n * n * n * 3)
        var li = 0
        for (v in lut.data) {
            lutBytes[li++] = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        }
        val buf = ByteBuffer.allocateDirect(n * n * n * 3).order(ByteOrder.nativeOrder())
        buf.put(lutBytes)
        buf.position(0)

        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, id[0])
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES20.GL_RGB,
            n, n, n, 0, GLES20.GL_RGB, GLES20.GL_UNSIGNED_BYTE, buf
        )
        return id[0]
    }

    private fun setIntUniform(program: Int, name: String, value: Int) {
        val location = GLES20.glGetUniformLocation(program, name)
        if (location >= 0) GLES20.glUniform1i(location, value)
    }

    private fun setFloatUniform(program: Int, name: String, value: Float) {
        val loc = GLES20.glGetUniformLocation(program, name)
        if (loc >= 0) GLES20.glUniform1f(loc, value)
    }

    private fun drawQuad(aPosition: Int, aTexCoord: Int) {
        val positions = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )
        // Identity texcoords: bottom-left = (0,0), top-right = (1,1).
        val texCoords = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
        val posBuf = ByteBuffer.allocateDirect(positions.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().put(positions)
        val texBuf = ByteBuffer.allocateDirect(texCoords.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().put(texCoords)
        posBuf.position(0)
        texBuf.position(0)

        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, posBuf)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, texBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            Log.e(TAG, "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun compileProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return 0
        }
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            Log.e(TAG, "Program link failed: ${GLES20.glGetProgramInfoLog(program)}")
            GLES20.glDeleteProgram(program)
            return 0
        }
        return program
    }

    companion object {
        private const val TAG = "GpuCaptureProcessor"

        /**
         * Cap on the pre-readback `glGetError` drain loop. A driver that
         * reports an error for every call would otherwise spin here forever;
         * anything left in the queue after this many reads is stale setup
         * noise, not the readback we care about.
         */
        private const val MAX_GL_ERROR_DRAIN = 16
    }
}

