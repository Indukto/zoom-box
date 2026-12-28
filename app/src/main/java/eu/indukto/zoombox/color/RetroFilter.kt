package eu.indukto.zoombox.color

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * CPU film-processing pipeline: applies a [RetroRenderParams] snapshot (plus
 * an optional `.cube` [CubeLut]) to a [Bitmap].
 *
 * This is the capture-time counterpart to the live GL preview
 * ([LutPreviewRenderer]) and the GPU still processor
 * ([GpuCaptureProcessor]); all three consume the same parameter snapshot so
 * the saved JPEG can never drift from what the viewfinder showed.
 *
 * Extracted from `CameraViewModel` so the riskiest pixel code is a standalone,
 * unit-testable module. It is intentionally pure bitmap math with no ViewModel
 * state: the only shared mutable state is the [filterBuffers] thread-local
 * pixel-buffer cache, which avoids re-allocating multi-megapixel IntArrays on
 * every capture.
 */

// Retained pixel buffers stay deliberately small: 4 MP covers the default
// 3 MP capture while a full-resolution pass drops its arrays when it ends.
// A single FULL-resolution pass used to pin ~48 MB per array (pixels plus the
// soft-focus snapshot) on a pooled thread, so the next capture had less heap
// to allocate against and died with OutOfMemoryError.
private const val MAX_RETAINED_FILTER_PIXELS = 4_000_000

/** Reusable ARGB pixel buffers for one grading pass. */
private class FilterBuffers {
    var pixels = IntArray(0)
    var rowDistanceSquared = FloatArray(0)

    /**
     * Pre-capture snapshot of [pixels] used by the optional soft-focus
     * pre-pass so neighbor reads see unmodified input (in-place mutation +
     * parallel chunks otherwise corrupts a same-frame blur). Lazily grown to
     * match the largest [pixelCount] we have ever processed; cuts GC pressure
     * on repeated captures with the same resolution. Null when soft-focus is
     * not active for the current preset — in which case the per-pixel loop's
     * blur read short-circuits.
     */
    var softFocusSnapshot: IntArray? = null
}

// One shared cache slot instead of a ThreadLocal: Dispatchers.IO can run each
// capture on a different thread, and a per-thread cache spread retained
// multi-megabyte arrays across every thread that happened to grade a shot.
// Only one pass owns the buffers at a time; overlapping passes allocate
// private arrays and drop them when they finish.
private val filterBuffersLock = Any()
private var cachedFilterBuffers: FilterBuffers? = null

private fun acquireFilterBuffers(): FilterBuffers = synchronized(filterBuffersLock) {
    val cached = cachedFilterBuffers
    cachedFilterBuffers = null
    cached ?: FilterBuffers()
}

private fun releaseFilterBuffers(buffers: FilterBuffers, completed: Boolean) {
    if (!completed || buffers.pixels.size > MAX_RETAINED_FILTER_PIXELS) {
        // A failed pass (OOM) or an outlier resolution must not keep its
        // large arrays alive for the next capture to allocate against.
        buffers.pixels = IntArray(0)
        buffers.rowDistanceSquared = FloatArray(0)
        buffers.softFocusSnapshot = null
    } else {
        val snapshot = buffers.softFocusSnapshot
        if (snapshot != null && snapshot.size > MAX_RETAINED_FILTER_PIXELS) {
            buffers.softFocusSnapshot = null
        }
    }
    synchronized(filterBuffersLock) {
        if (cachedFilterBuffers == null) cachedFilterBuffers = buffers
    }
}

/**
 * Applies the shared retro render chain (WB, exposure, fringing, film curve,
 * bloom, roll-off, vignette, contrast/sat, split toning, fade, grain, LUT,
 * milky haze, dust/scratches/light-leak overlays) to this bitmap and returns
 * the graded result. Returns the receiver unchanged when it is empty.
 */
suspend fun Bitmap.applyRetroFilter(
    params: RetroRenderParams,
    lut: CubeLut? = null,
    grainSeed: Int = 0
): Bitmap {
    // Destructure the shared snapshot into locals so the existing
    // per-pixel body stays untouched (and stays in the same order as the
    // GL shader's stages).
    val tempVal = params.temperature
    val tintVal = params.tint
    val expVal = params.exposure
    val grainStrength = params.grainStrength
    val grainChroma = params.grainChroma
    val grainSize = params.grainSize
    val filmCurve = params.filmCurve
    val contrast = params.contrast
    val saturation = params.saturation
    val vibrance = params.vibrance
    val bloomStrength = params.bloom
    val shadowTintStrength = params.shadowTintStrength
    val shadowTintR = params.shadowTintR
    val shadowTintG = params.shadowTintG
    val shadowTintB = params.shadowTintB
    val highlightTintStrength = params.highlightTintStrength
    val highlightTintR = params.highlightTintR
    val highlightTintG = params.highlightTintG
    val highlightTintB = params.highlightTintB
    val fringing = params.fringing
    val softFocus = params.softFocus
    val milkyMix = params.milkyMix
    val milkyTintR = params.milkyTintR
    val milkyTintG = params.milkyTintG
    val milkyTintB = params.milkyTintB
    val highlightRolloff = params.highlightRolloff
    val fade = params.fade
    val vignette = params.vignette
    val dust = params.dust
    val scratch = params.scratch
    val lightLeak = params.lightLeak
    val lutStrength = params.lutStrength
    val halationStrength = params.halationStrength
    val halationRadius = params.halationRadius

    val w = this.width
    val h = this.height
    if (w <= 0 || h <= 0) return this

    // ── Procedural fBm grain setup ──
    // The base lattice cell scales with min(w,h) so grain keeps a constant
    // apparent size across sensors: a 12 MP capture gets coarser cells than
    // the 1080p preview, matching their pixel densities (the same intent the
    // old plate's 1080f/h scale had). grainSize [0,1] maps to imageonline's
    // slider range [1,10] so the 0.25 default ≈ its default size of 3.
    // Coerced to ≥1px like imageonline; the finer octaves below (cell/2,
    // cell/4) are allowed to go sub-pixel as the speckle layer.
    val grainCell = ((1f + grainSize * 9f) * minOf(w, h) / 1800f).coerceAtLeast(1f)
    // imageonline salts the field as 4*seed + channel; channel 0 is the
    // shared mono field, 1/2/3 the independent R/G/B dye-cloud fields.
    val grainSeed4 = grainSeed * 4

    val target = if (this.isMutable) this else this.copy(this.config ?: Bitmap.Config.ARGB_8888, true)

    val hasExp = expVal != 0f
    val hasTemp = tempVal != 0f
    val hasTint = tintVal != 0f

    // GPU-matched WB formulas (matching FRAG_SHADER in LutPreviewRenderer):
    //   temp:  c.r += temp*0.04; c.b -= temp*0.04
    //   tint:  c.g -= tint*0.04; c.r += tint*0.02; c.b += tint*0.02
    // Precompute combined per-channel deltas in normalised [0,1] space
    // so the per-pixel loop only does float add + multiply.
    val wbActive = hasTemp || hasTint
    val wbDeltaR = tempVal * 0.04f + tintVal * 0.02f
    val wbDeltaG = -tintVal * 0.04f
    val wbDeltaB = -tempVal * 0.04f + tintVal * 0.02f

    val expScale = if (hasExp) java.lang.Math.pow(2.0, expVal * 0.4).toFloat() else 1f

    // ── Precompute bloom look-up table ──
    // For the CPU path we use a simplified bloom that works on the
    // quantized 255 values: a luminance-based warm glow added at the end.
    val bloomActive = bloomStrength > 0f

    // ── Vignette precomputations ──
    val cx = w * 0.5f
    val cy = h * 0.5f
    val maxRadius = kotlin.math.max(w, h).toFloat() * 0.72f
    val maxRadiusInv = 1f / maxRadius
    val vigInner = 0.55f
    val vigRange = 0.45f
    // Keep the film-frame falloff subtle so corners stay readable.
    // This mirrors the live GLSurface shader's reduced vignette strength.
    val vigFadeMax = 95f / 255f
    val cornerRgb = 8f
    val innerRadiusSq = (vigInner * maxRadius) * (vigInner * maxRadius)

    val buffers = acquireFilterBuffers()
    var completed = false

    try {
        val rowDy2 = buffers.rowDistanceSquared.let { buffer ->
            if (buffer.size < h) {
                FloatArray(h).also { buffers.rowDistanceSquared = it }
            } else {
                buffer
            }
        }
        for (y in 0 until h) {
            val dy = y - cy
            rowDy2[y] = dy * dy
        }

        val pixelCount = w * h
        val pixels = buffers.pixels.let { buffer ->
            if (buffer.size < pixelCount) {
                IntArray(pixelCount).also { buffers.pixels = it }
            } else {
                buffer
            }
        }
        target.getPixels(pixels, 0, w, 0, 0, w, h)

        // ── Spatial halation field ──
        // Built from the ungraded input, before the soft-focus pass rewrites
        // `pixels` in place — the GL paths gather from the copied camera frame
        // for the same reason. Null when the look leaves halation off, so
        // every existing preset pays nothing.
        val halation = if (halationStrength > 0f && halationRadius > 0f) {
            HalationField.from(pixels, w, h, halationRadius)
        } else {
            null
        }

        // Precompute LUT params so each parallel chunk can do its
        // trilinear blend inline (one pixel pass total) instead of relying
        // on the previous separate LutColorFilter.applyInPlace call. That
        // call did a SECOND full-bitmap getPixels + per-pixel trilinear
        // blend + setPixels which was responsible for ~3–4 s of capture
        // latency on full sensor resolution JPEGs (single-threaded, even when the retro
        // chunks above finished quickly on quad-core devices).
        val lutActive = lut != null
        val lutData: FloatArray? = lut?.data
        val lutN: Int = lut?.size ?: 0
        val lutMaxIdx: Int = if (lutN > 1) lutN - 1 else 0
        val lutMaxIdxF: Float = lutMaxIdx.toFloat()
        val lutScaleF: Float = if (lutN > 1) (1f / 255f) * (lutN - 1).toFloat() else 0f
        val lutSz: Int = if (lutN > 1) lutN * lutN else 0

        // ── Precompute Film S-Curve table ──
        // Before this table existed, every per-pixel film-curve call ran
        // StrictMath.exp twice with no hardware acceleration (~50–100 ns
        // each). At three channels per pixel that was 6 exp() per pixel —
        // ~3 s of post-processing on a 12 MP bitmap. Quantising the input
        // to 256 buckets and keying a FloatArray lookup replaces the
        // per-pixel transcendental with one array read. The quantisation
        // step (1/255 ≈ 0.0039 in the unit interval) is well below one
        // 8-bit LSB after the downstream `(value * 255f + 0.5f).toInt()`
        // rounding, so JPEG output bytes are identical for every
        // practical input.
        val filmCurveLut: FloatArray? = if (filmCurve > 0f) {
            FloatArray(256).also { tbl ->
                val s = filmCurve * 0.5f
                for (i in 0..255) {
                    val x = i / 255f
                    val toe = (1f - kotlin.math.exp(-x * 5.0f)) * s * 0.12f
                    val shoulder = (1f - kotlin.math.exp(-(1f - x) * 5.0f)) * s * 0.20f
                    var r = x + toe - shoulder
                    r += (x - 0.5f) * s * 0.15f
                    tbl[i] = r.coerceIn(0f, 1f)
                }
            }
        } else null

        val numChunks = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val total = w * h
        val chunkSize = (total + numChunks - 1) / numChunks

        // ── Ungraded source snapshot (soft-focus + fringing) ──
        // A frozen copy of the input, taken before any stage rewrites
        // `pixels` in place. Soft focus reads it as the pre-blur window
        // (parallel chunks would otherwise see neighbours another chunk
        // already blurred); fringing reads it as the ungraded tap source,
        // mirroring the shader's `texture2D(uTexture, ±fringingOff)`, which
        // samples the copied camera frame rather than the graded pixel.
        // One shared array serves both, so a look using the two together pays
        // a single copy. Memory cost is one extra IntArray
        // (≈12 MB for a 3 MP capture); only allocated when either stage is
        // on, so other presets pay nothing.
        val softFocusActive = softFocus > 0f
        val fringingActive = fringing > 0f
        val sourceSnap: IntArray? = if (softFocusActive || fringingActive) {
            val snap = buffers.softFocusSnapshot?.let { if (it.size >= pixelCount) it else null }
                ?: IntArray(pixelCount).also { buffers.softFocusSnapshot = it }
            System.arraycopy(pixels, 0, snap, 0, pixelCount)
            snap
        } else {
            null
        }
        // ── Soft-focus pre-pass (dreamcore) ──
        // Reads the frozen copy above, averages a
        // 3x3 box neighbourhood for each pixel, and writes the blurred
        // mix BACK INTO `pixels` (in-place). After this pass the rest of
        // the pipeline sees blurred pixels as its input — the WB, exposure,
        // S-curve and toning stages then operate on the soft signal so
        // the entire downstream image has the dreamy, smoothed look.
        if (softFocusActive) {
            // Guaranteed by the allocation above, which snapshots whenever
            // soft focus (or fringing) is on.
            val snap = sourceSnap!!

            val blursChunks = numChunks
            val blurChunkSize = (total + blursChunks - 1) / blursChunks
            coroutineScope {
                (0 until blursChunks).map { chunk ->
                    async(Dispatchers.Default) {
                        val a = chunk * blurChunkSize
                        val b = (a + blurChunkSize).coerceAtMost(total)
                        var p = a
                        var x = a % w
                        var y = a / w
                        while (p < b) {
                            var sumR = 0
                            var sumG = 0
                            var sumB = 0
                            // 3x3 box read with edge-clamping so the
                            // blur doesn't produce darker outer pixels
                            // (the blur kernel spreads the missing
                            // contributions into the boundary).
                            val yTop = if (y > 0) y - 1 else 0
                            val yBot = if (y < h - 1) y + 1 else h - 1
                            val xLft = if (x > 0) x - 1 else 0
                            val xRgt = if (x < w - 1) x + 1 else w - 1
                            val rowT = yTop * w
                            val rowM = y * w
                            val rowB = yBot * w
                            val s_tl = snap[rowT + xLft]
                            val s_tc = snap[rowT + x]
                            val s_tr = snap[rowT + xRgt]
                            val s_ml = snap[rowM + xLft]
                            val s_mc = snap[rowM + x]
                            val s_mr = snap[rowM + xRgt]
                            val s_bl = snap[rowB + xLft]
                            val s_bc = snap[rowB + x]
                            val s_br = snap[rowB + xRgt]
                            sumR = (s_tl ushr 16 and 0xFF) +
                                   (s_tc ushr 16 and 0xFF) +
                                   (s_tr ushr 16 and 0xFF) +
                                   (s_ml ushr 16 and 0xFF) +
                                   (s_mc ushr 16 and 0xFF) +
                                   (s_mr ushr 16 and 0xFF) +
                                   (s_bl ushr 16 and 0xFF) +
                                   (s_bc ushr 16 and 0xFF) +
                                   (s_br ushr 16 and 0xFF)
                            sumG = (s_tl ushr 8 and 0xFF) +
                                   (s_tc ushr 8 and 0xFF) +
                                   (s_tr ushr 8 and 0xFF) +
                                   (s_ml ushr 8 and 0xFF) +
                                   (s_mc ushr 8 and 0xFF) +
                                   (s_mr ushr 8 and 0xFF) +
                                   (s_bl ushr 8 and 0xFF) +
                                   (s_bc ushr 8 and 0xFF) +
                                   (s_br ushr 8 and 0xFF)
                            sumB = (s_tl and 0xFF) +
                                   (s_tc and 0xFF) +
                                   (s_tr and 0xFF) +
                                   (s_ml and 0xFF) +
                                   (s_mc and 0xFF) +
                                   (s_mr and 0xFF) +
                                   (s_bl and 0xFF) +
                                   (s_bc and 0xFF) +
                                   (s_br and 0xFF)
                            val bR = sumR / 9
                            val bG = sumG / 9
                            val bB = sumB / 9

                            val orig = pixels[p]
                            val alphaMask = orig and 0xFF000000.toInt()
                            val origR = (orig ushr 16) and 0xFF
                            val origG = (orig ushr 8) and 0xFF
                            val origB = orig and 0xFF
                            // mix(original, blurred, softFocus) — preserves
                            // original sharpness when softFocus approaches 0
                            // and is a pure 3x3 average when softFocus=1.
                            val mixR = (origR + (bR - origR) * softFocus).toInt().coerceIn(0, 255)
                            val mixG = (origG + (bG - origG) * softFocus).toInt().coerceIn(0, 255)
                            val mixB = (origB + (bB - origB) * softFocus).toInt().coerceIn(0, 255)
                            pixels[p] = alphaMask or (mixR shl 16) or (mixG shl 8) or mixB
                            p++
                            x++
                            if (x == w) { x = 0; y++ }
                        }
                    }
                }
            }
        }

        // Precompute the milky haze parameters (constants for this run,
        // computed once instead of per-pixel). Inert unless the preset
        // asked for any milky amount.
        val milkyActive = milkyMix > 0f
        val milkyStrengthShade = milkyMix * 1.2f  // weight on shadow side
        val milkyStrengthBase = milkyMix * 0.25f // baseline wash even at luma=1
        val milkyR = milkyTintR.coerceIn(0f, 1f)
        val milkyG = milkyTintG.coerceIn(0f, 1f)
        val milkyB = milkyTintB.coerceIn(0f, 1f)

        coroutineScope {
            (0 until numChunks).map { chunk ->
                val start = chunk * chunkSize
                val end = (start + chunkSize).coerceAtMost(total)
                async(Dispatchers.Default) {
                    var p = start
                    var x = start % w
                    var y = start / w
                    while (p < end) {
                        val dx = x - cx

                        val c = pixels[p]
                        val a = (c ushr 24) and 0xFF
                        var r8 = (c ushr 16) and 0xFF
                        var g8 = (c ushr 8) and 0xFF
                        var b8 = c and 0xFF

                        // Convert to float for processing
                        var rf = r8 / 255f
                        var gf = g8 / 255f
                        var bf = b8 / 255f

                        // ── 1. White Balance ──
                        if (wbActive) {
                            rf += wbDeltaR
                            gf += wbDeltaG
                            bf += wbDeltaB
                            rf = rf.coerceIn(0f, 1f)
                            gf = gf.coerceIn(0f, 1f)
                            bf = bf.coerceIn(0f, 1f)
                        }

                        // ── 2. Exposure ──
                        if (hasExp) {
                            rf = (rf * expScale).coerceIn(0f, 1f)
                            gf = (gf * expScale).coerceIn(0f, 1f)
                            bf = (bf * expScale).coerceIn(0f, 1f)
                        }

                        // ── 3. Chromatic Fringing ──
                        // True spatial misregistration, mirroring the shader's
                        // `texture2D(uTexture, vTexCoord ± fringingOff)`: R is
                        // tapped right of the pixel and B left of it in the
                        // *ungraded* source snapshot, then mixed toward the
                        // graded pixel. Sampling the snapshot (never written
                        // after creation) is race-free across the parallel
                        // chunks; the bilinear tap reproduces the GL target's
                        // linear filtering, so a sub-pixel offset still shifts
                        // colour instead of vanishing into integer rounding.
                        if (fringingActive) {
                            val mixK = (fringing * 5f).coerceIn(0f, 1f)
                            val offPx = fringing * 0.004f * w
                            if (mixK > 0f && offPx > 0f && sourceSnap != null) {
                                val rowBase = y * w
                                val xR = (x + offPx).coerceIn(0f, (w - 1).toFloat())
                                val xB = (x - offPx).coerceIn(0f, (w - 1).toFloat())
                                val r0 = xR.toInt()
                                val r1 = (r0 + 1).coerceAtMost(w - 1)
                                val rF = xR - r0
                                val b0 = xB.toInt()
                                val b1 = (b0 + 1).coerceAtMost(w - 1)
                                val bF = xB - b0
                                val cR0 = sourceSnap[rowBase + r0]
                                val cR1 = sourceSnap[rowBase + r1]
                                val cB0 = sourceSnap[rowBase + b0]
                                val cB1 = sourceSnap[rowBase + b1]
                                val rTap = (((cR0 ushr 16) and 0xFF) * (1f - rF) +
                                    ((cR1 ushr 16) and 0xFF) * rF) / 255f
                                val bTap = ((cB0 and 0xFF) * (1f - bF) +
                                    (cB1 and 0xFF) * bF) / 255f
                                rf = (rf + (rTap - rf) * mixK).coerceIn(0f, 1f)
                                bf = (bf + (bTap - bf) * mixK).coerceIn(0f, 1f)
                            }
                        }

                        // ── 4. Film S-Curve ──
                        // Replaces the hard clip with a smooth shoulder/toe.
                        // Math is precomputed once per capture in
                        // `filmCurveLut` (above); the per-pixel work is now
                        // one FloatArray lookup per channel instead of 2
                        // StrictMath.exp + 4 multiply+adds each.
                        if (filmCurveLut != null) {
                            rf = filmCurveLut[(rf * 255f + 0.5f).toInt()]
                            gf = filmCurveLut[(gf * 255f + 0.5f).toInt()]
                            bf = filmCurveLut[(bf * 255f + 0.5f).toInt()]
                        }

                        // ── 5. Halation / Bloom (luma-based additive glow) ──
                        // Simplified: compute luma, extract brights, tint warm, add.
                        // Uses the same 3rd-order smoothstep as the GL shader so
                        // the CPU and GPU bloom match instead of diverging on a
                        // linear vs. smooth ramp.
                        if (bloomActive) {
                            val luma = rf * 0.299f + gf * 0.587f + bf * 0.114f
                            val brightMask = smoothstep3(0.3f, 0.8f, luma)
                            val warmGlowR = brightMask * bloomStrength * luma * 1.0f
                            val warmGlowG = brightMask * bloomStrength * luma * 0.7f
                            val warmGlowB = brightMask * bloomStrength * luma * 0.3f
                            rf = (rf + warmGlowR).coerceIn(0f, 1f)
                            gf = (gf + warmGlowG).coerceIn(0f, 1f)
                            bf = (bf + warmGlowB).coerceIn(0f, 1f)
                        }

                        // ── 5.5. Highlight roll-off (filmic shoulder) ──
                        // Mirrors the GL shader's rolloffChannel() exactly:
                        // identity below the 0.7 knee, soft shoulder above.
                        if (highlightRolloff > 0f) {
                            if (rf > 0.7f) {
                                val t = (rf - 0.7f) / 0.3f
                                rf = 0.7f + (t - highlightRolloff * t * (1f - t)) * 0.3f
                            }
                            if (gf > 0.7f) {
                                val t = (gf - 0.7f) / 0.3f
                                gf = 0.7f + (t - highlightRolloff * t * (1f - t)) * 0.3f
                            }
                            if (bf > 0.7f) {
                                val t = (bf - 0.7f) / 0.3f
                                bf = 0.7f + (t - highlightRolloff * t * (1f - t)) * 0.3f
                            }
                        }

                        // ── 6. Vignette ──
                        val distSq = dx * dx + rowDy2[y]
                        if (distSq > innerRadiusSq) {
                            val dist = kotlin.math.sqrt(distSq)
                            val radialT = ((dist * maxRadiusInv - vigInner) / vigRange) * vignette
                            if (radialT > 0f) {
                                val clampedT = if (radialT > 1f) 1f else radialT
                                val shaderA = clampedT * vigFadeMax
                                val cornerContrib = clampedT * cornerRgb * shaderA
                                // Float all the way down, matching the shader's
                                // `c.rgb * invA + cornerContrib/255`: the old
                                // mid-pipe `(rf*255).toInt()` truncated up to 1
                                // LSB per corner pixel before contrast, the LUT
                                // and the final rounding ever saw it.
                                val invA = 1f - shaderA
                                rf = rf * invA + cornerContrib / 255f
                                gf = gf * invA + cornerContrib / 255f
                                bf = bf * invA + cornerContrib / 255f
                            }
                        }

                        // ── 7. Contrast & Saturation (applied post-LUT) ──
                        // These are normally applied after the LUT. Since the LUT
                        // is applied later as a separate step, we do contrast/sat
                        // here in the pixel loop but they conceptually come after
                        // the LUT in the signal chain. To keep the effect, we
                        // apply them now and the LUT step will map the result.
                        if (contrast != 1.0f || saturation != 1.0f) {
                            val luma = rf * 0.299f + gf * 0.587f + bf * 0.114f
                            // Contrast — pivot around 0.5
                            if (contrast != 1.0f) {
                                rf = ((rf - 0.5f) * contrast + 0.5f).coerceIn(0f, 1f)
                                gf = ((gf - 0.5f) * contrast + 0.5f).coerceIn(0f, 1f)
                                bf = ((bf - 0.5f) * contrast + 0.5f).coerceIn(0f, 1f)
                            }
                            // Saturation — blend toward luma
                            if (saturation != 1.0f) {
                                rf = (luma + (rf - luma) * saturation).coerceIn(0f, 1f)
                                gf = (luma + (gf - luma) * saturation).coerceIn(0f, 1f)
                                bf = (luma + (bf - luma) * saturation).coerceIn(0f, 1f)
                            }
                        }

                        // ── 7.5. Vibrance (skin-protecting saturation) ──
                        // Boosts saturation in inverse proportion to how
                        // saturated the pixel already is, so muted film greens
                        // and pastels gain richness while skin and primaries
                        // barely move. Guarded so 0 skips the stage on every
                        // back-end, keeping existing looks pixel-identical.
                        if (vibrance > 0f) {
                            val lumaV = rf * 0.299f + gf * 0.587f + bf * 0.114f
                            val satV = (kotlin.math.max(rf, kotlin.math.max(gf, bf)) -
                                kotlin.math.min(rf, kotlin.math.min(gf, bf))).coerceIn(0f, 1f)
                            val vk = vibrance * (1f - satV)
                            if (vk > 0f) {
                                rf = (lumaV + (rf - lumaV) * (1f + vk)).coerceIn(0f, 1f)
                                gf = (lumaV + (gf - lumaV) * (1f + vk)).coerceIn(0f, 1f)
                                bf = (lumaV + (bf - lumaV) * (1f + vk)).coerceIn(0f, 1f)
                            }
                        }

                        // ── 8. Split Toning ──
                        if (shadowTintStrength > 0f || highlightTintStrength > 0f) {
                            val luma = rf * 0.299f + gf * 0.587f + bf * 0.114f
                            val shadowW = (1f - luma).coerceIn(0f, 1f)
                            val highlightW = luma.coerceIn(0f, 1f)
                            if (shadowTintStrength > 0f) {
                                rf += shadowTintR * shadowW * shadowTintStrength
                                gf += shadowTintG * shadowW * shadowTintStrength
                                bf += shadowTintB * shadowW * shadowTintStrength
                            }
                            if (highlightTintStrength > 0f) {
                                rf += highlightTintR * highlightW * highlightTintStrength
                                gf += highlightTintG * highlightW * highlightTintStrength
                                bf += highlightTintB * highlightW * highlightTintStrength
                            }
                            rf = rf.coerceIn(0f, 1f)
                            gf = gf.coerceIn(0f, 1f)
                            bf = bf.coerceIn(0f, 1f)
                        }

                        // ── 8.5. Fade (black-point lift) ──
                        // Mirrors the GL shader: lift shadows toward mid-gray,
                        // leaving mid-tones and highlights nearly untouched.
                        if (fade > 0f) {
                            rf += fade * (0.5f - rf) * (1f - rf)
                            gf += fade * (0.5f - gf) * (1f - gf)
                            bf += fade * (0.5f - bf) * (1f - bf)
                            rf = rf.coerceIn(0f, 1f)
                            gf = gf.coerceIn(0f, 1f)
                            bf = bf.coerceIn(0f, 1f)
                        }

                        // Convert back to 8-bit
                        r8 = (rf * 255f + 0.5f).toInt().coerceIn(0, 255)
                        g8 = (gf * 255f + 0.5f).toInt().coerceIn(0, 255)
                        b8 = (bf * 255f + 0.5f).toInt().coerceIn(0, 255)

                        // ── 9. Film Grain (procedural 3-octave fBm) ──
                        if (grainStrength > 0f) {
                            // Tent mid-tone weighting (imageonline midWeights):
                            // grain peaks at mid-gray and floors at 0.35 in the
                            // deep shadows and blown highlights, because emulsion
                            // density variations read strongest where the response
                            // curve is steepest, not at the extremes. Weight comes
                            // from the *source* luma, not the grain value.
                            val lum = (r8 * 0.299f + g8 * 0.587f + b8 * 0.114f) / 255f
                            val weight = 0.35f + 0.65f * (1f - kotlin.math.abs(2f * lum - 1f))
                            // Amplitude = strength scaled to bytes (imageonline: amount/100·255·0.3).
                            val amp = grainStrength * 255f * 0.3f * weight

                            val xf = x.toFloat()
                            val yf = y.toFloat()
                            // Shared monochrome field added to all three channels.
                            val monoDelta = fbmGrain(xf, yf, grainCell, grainSeed4) * amp

                            var chromaR = 0f
                            var chromaG = 0f
                            var chromaB = 0f
                            if (grainChroma > 0f) {
                                // Independent per-channel fBm fields (dye-cloud /
                                // sensor speckle), salted (channels 1/2/3) to match
                                // the shader so both back-ends decorrelate R/G/B
                                // identically. Mixed into the monochrome delta by
                                // grainChroma so existing per-look tuning holds.
                                chromaR = fbmGrain(xf, yf, grainCell, grainSeed4 + 1) * amp * grainChroma
                                chromaG = fbmGrain(xf, yf, grainCell, grainSeed4 + 2) * amp * grainChroma
                                chromaB = fbmGrain(xf, yf, grainCell, grainSeed4 + 3) * amp * grainChroma
                            }

                            r8 = (r8 + monoDelta + chromaR + 0.5f).toInt().coerceIn(0, 255)
                            g8 = (g8 + monoDelta + chromaG + 0.5f).toInt().coerceIn(0, 255)
                            b8 = (b8 + monoDelta + chromaB + 0.5f).toInt().coerceIn(0, 255)
                        }

                        if (lutActive) {
                            // Trilinear LUT blend — folded from the
                            // previous standalone LutColorFilter.applyInPlace
                            // pass. Outputs the byte-quantized ARGB pixel in
                            // one go, no extra getPixels/setPixels round-trip.
                            val rF = r8.toFloat() * lutScaleF
                            val gF = g8.toFloat() * lutScaleF
                            val bF = b8.toFloat() * lutScaleF
                            val r0 = if (rF < 0f) 0 else if (rF > lutMaxIdxF) lutMaxIdx else rF.toInt()
                            val g0 = if (gF < 0f) 0 else if (gF > lutMaxIdxF) lutMaxIdx else gF.toInt()
                            val b0 = if (bF < 0f) 0 else if (bF > lutMaxIdxF) lutMaxIdx else bF.toInt()
                            val r1 = if (r0 < lutMaxIdx) r0 + 1 else lutMaxIdx
                            val g1 = if (g0 < lutMaxIdx) g0 + 1 else lutMaxIdx
                            val b1 = if (b0 < lutMaxIdx) b0 + 1 else lutMaxIdx
                            val dR = rF - r0
                            val dG = gF - g0
                            val dB = bF - b0
                            val dR1 = 1f - dR
                            val dG1 = 1f - dG
                            val dB1 = 1f - dB

                            val dataArr = lutData!!
                            val i000 = (b0 * lutSz + g0 * lutN + r0) * 3
                            val i100 = (b0 * lutSz + g0 * lutN + r1) * 3
                            val i010 = (b0 * lutSz + g1 * lutN + r0) * 3
                            val i110 = (b0 * lutSz + g1 * lutN + r1) * 3
                            val i001 = (b1 * lutSz + g0 * lutN + r0) * 3
                            val i101 = (b1 * lutSz + g0 * lutN + r1) * 3
                            val i011 = (b1 * lutSz + g1 * lutN + r0) * 3
                            val i111 = (b1 * lutSz + g1 * lutN + r1) * 3

                            val c000r = dataArr[i000];     val c100r = dataArr[i100]
                            val c010r = dataArr[i010];     val c110r = dataArr[i110]
                            val c001r = dataArr[i001];     val c101r = dataArr[i101]
                            val c011r = dataArr[i011];     val c111r = dataArr[i111]
                            val rLow = (c000r * dR1 + c100r * dR) * dG1 + (c010r * dR1 + c110r * dR) * dG
                            val rUp  = (c001r * dR1 + c101r * dR) * dG1 + (c011r * dR1 + c111r * dR) * dG
                            val outR = rLow * dB1 + rUp * dB

                            val c000g = dataArr[i000 + 1]; val c100g = dataArr[i100 + 1]
                            val c010g = dataArr[i010 + 1]; val c110g = dataArr[i110 + 1]
                            val c001g = dataArr[i001 + 1]; val c101g = dataArr[i101 + 1]
                            val c011g = dataArr[i011 + 1]; val c111g = dataArr[i111 + 1]
                            val gLow = (c000g * dR1 + c100g * dR) * dG1 + (c010g * dR1 + c110g * dR) * dG
                            val gUp  = (c001g * dR1 + c101g * dR) * dG1 + (c011g * dR1 + c111g * dR) * dG
                            val outG = gLow * dB1 + gUp * dB

                            val c000b = dataArr[i000 + 2]; val c100b = dataArr[i100 + 2]
                            val c010b = dataArr[i010 + 2]; val c110b = dataArr[i110 + 2]
                            val c001b = dataArr[i001 + 2]; val c101b = dataArr[i101 + 2]
                            val c011b = dataArr[i011 + 2]; val c111b = dataArr[i111 + 2]
                            val bLow = (c000b * dR1 + c100b * dR) * dG1 + (c010b * dR1 + c110b * dR) * dG
                            val bUp  = (c001b * dR1 + c101b * dR) * dG1 + (c011b * dR1 + c111b * dR) * dG
                            val outB = bLow * dB1 + bUp * dB

                            // Look strength, matching the shader's uLutStrength:
                            // the table's full grade blended back toward the
                            // pre-LUT pixel. Strength 1 keeps the exact old
                            // expression (no extra multiply), so existing
                            // profiles stay pixel-identical.
                            val lutR = outR * 255f
                            val lutG = outG * 255f
                            val lutB = outB * 255f
                            val strengthR = if (lutStrength >= 1f) lutR else r8 + (lutR - r8) * lutStrength
                            val strengthG = if (lutStrength >= 1f) lutG else g8 + (lutG - g8) * lutStrength
                            val strengthB = if (lutStrength >= 1f) lutB else b8 + (lutB - b8) * lutStrength
                            val or8 = (strengthR + 0.5f).toInt().coerceIn(0, 255)
                            val og8 = (strengthG + 0.5f).toInt().coerceIn(0, 255)
                            val ob8 = (strengthB + 0.5f).toInt().coerceIn(0, 255)

                            // ── 10. Milky pastel haze overlay (dreamcore) ──
                            // Final stage (after LUT): blend toward the cream
                            // tint, weighted toward shadows (heavy wash on
                            // dark pixels, gentle wash on highlights). Mirrors
                            // the GL shader so the JPEG and the live viewfinder
                            // agree. Falls through to the regular pixel write
                            // below after this conditional modifies or8/og8/ob8.
                            if (milkyActive) {
                                val ms =
                                    (1f - (or8 / 255f * 0.299f + og8 / 255f * 0.587f + ob8 / 255f * 0.114f))
                                        .coerceIn(0f, 1f) * milkyStrengthShade + milkyStrengthBase
                                val clampedMs = ms.coerceIn(0f, 1f)
                                val invMs = 1f - clampedMs
                                val mR = (or8 / 255f * invMs + milkyR * clampedMs) * 255f + 0.5f
                                val mG = (og8 / 255f * invMs + milkyG * clampedMs) * 255f + 0.5f
                                val mB = (ob8 / 255f * invMs + milkyB * clampedMs) * 255f + 0.5f
                                val mr8 = mR.toInt().coerceIn(0, 255)
                                val mg8 = mG.toInt().coerceIn(0, 255)
                                val mb8 = mB.toInt().coerceIn(0, 255)
                                pixels[p] = (a shl 24) or (mr8 shl 16) or (mg8 shl 8) or mb8
                            } else {
                                pixels[p] = (a shl 24) or (or8 shl 16) or (og8 shl 8) or ob8
                            }
                        } else {
                            // No LUT path — apply milky haze to the
                            // post-split-toning / post-grain / etc. RGB.
                            if (milkyActive) {
                                val lumF =
                                    (r8 / 255f * 0.299f + g8 / 255f * 0.587f + b8 / 255f * 0.114f)
                                val ms =
                                    ((1f - lumF).coerceIn(0f, 1f)) * milkyStrengthShade + milkyStrengthBase
                                val clampedMs = ms.coerceIn(0f, 1f)
                                val invMs = 1f - clampedMs
                                val mR = (r8 / 255f * invMs + milkyR * clampedMs) * 255f + 0.5f
                                val mG = (g8 / 255f * invMs + milkyG * clampedMs) * 255f + 0.5f
                                val mB = (b8 / 255f * invMs + milkyB * clampedMs) * 255f + 0.5f
                                val mr8 = mR.toInt().coerceIn(0, 255)
                                val mg8 = mG.toInt().coerceIn(0, 255)
                                val mb8 = mB.toInt().coerceIn(0, 255)
                                pixels[p] = (a shl 24) or (mr8 shl 16) or (mg8 shl 8) or mb8
                            } else {
                                pixels[p] = (a shl 24) or (r8 shl 16) or (g8 shl 8) or b8
                            }
                        }
                        p++
                        x++
                        if (x == w) { x = 0; y++ }
                    }
                }
            }.awaitAll()
        }

        // ── Spatial halation composite pass ──
        // Its own sweep for the same reason the overlays have one: the blurred
        // field is independent of `pixels`, so reading it while rewriting
        // pixels in place is safe, and the main loop keeps its single-purpose
        // body. Stage order mirrors the shader — after the LUT and the milky
        // wash, before the position-only artifacts.
        if (halation != null) {
            val strength = halationStrength
            coroutineScope {
                (0 until numChunks).map { chunk ->
                    val start = chunk * chunkSize
                    val end = (start + chunkSize).coerceAtMost(total)
                    async(Dispatchers.Default) {
                        val halo = FloatArray(3)
                        var p = start
                        var x = start % w
                        var y = start / w
                        while (p < end) {
                            val c = pixels[p]
                            halation.sample((x + 0.5f) / w, (y + 0.5f) / h, halo)
                            val hR = halo[0]
                            val hG = halo[1]
                            val hB = halo[2]
                            // The field already carries the highlight mask
                            // from before its blur, so this only has to fade
                            // the glow in: no second threshold, or the bleed
                            // into dark neighbours would be cut off.
                            if (hR > 0f || hG > 0f || hB > 0f) {
                                // Screen blend with the warm film-base tint:
                                // c += glow * (1 - c), exactly the shader's
                                // stage 10.5 so a saved JPEG matches the
                                // viewfinder pixel for pixel at strength 0..1.
                                val k = strength * 0.9f
                                val r = ((c ushr 16) and 0xFF) / 255f
                                val g = ((c ushr 8) and 0xFF) / 255f
                                val b = (c and 0xFF) / 255f
                                val nR = r + hR * k * (1f - r)
                                val nG = g + hG * 0.52f * k * (1f - g)
                                val nB = b + hB * 0.38f * k * (1f - b)
                                val oR = (nR.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
                                val oG = (nG.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
                                val oB = (nB.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
                                pixels[p] = (c and -0x1000000) or (oR shl 16) or (oG shl 8) or oB
                            }
                            p++
                            x++
                            if (x == w) { x = 0; y++ }
                        }
                    }
                }.awaitAll()
            }
        }

        // ── Procedural overlay pass (dust / scratches / light leak) ──
        // Applied in a second parallel sweep after the graded pixels
        // (including the LUT and milky haze) are final, so the main
        // per-pixel loop stays single-purpose. These overlays are
        // position-only: they don't read neighbours, so an in-place
        // pass over `pixels` is safe.
        if (dust > 0f || scratch > 0f || lightLeak > 0f) {
            coroutineScope {
                (0 until numChunks).map { chunk ->
                    val start = chunk * chunkSize
                    val end = (start + chunkSize).coerceAtMost(total)
                    async(Dispatchers.Default) {
                        var p = start
                        var x = start % w
                        var y = start / w
                        while (p < end) {
                            val c = pixels[p]
                            val a = (c ushr 24) and 0xFF
                            var rr = ((c ushr 16) and 0xFF) / 255f
                            var gg = ((c ushr 8) and 0xFF) / 255f
                            var bb = (c and 0xFF) / 255f

                            if (dust > 0f) {
                                val cell = 64
                                val idX = x / cell
                                val idY = y / cell
                                val uvX = (x - idX * cell).toFloat() / cell
                                val uvY = (y - idY * cell).toFloat() / cell
                                val rnd = hashF(idX.toFloat(), idY.toFloat())
                                if (rnd >= 0.62f) {
                                    val dcx = hashF(idX + 13.7f, idY.toFloat())
                                    val dcy = hashF(idX.toFloat(), idY + 57.1f)
                                    val rad = 0.05f + hashF(idX + 23.3f, idY + 91.7f) * 0.14f
                                    val ddx = uvX - dcx
                                    val ddy = uvY - dcy
                                    val d = kotlin.math.sqrt(ddx * ddx + ddy * ddy)
                                    val mask = 1f - smoothstep3(rad * 0.4f, rad, d)
                                    val amount = mask * (0.6f + hashF(idX + 71.9f, idY + 3.1f) * 0.4f)
                                    rr -= amount * dust * 0.45f
                                    gg -= amount * dust * 0.45f
                                    bb -= amount * dust * 0.45f
                                }
                            }
                            if (scratch > 0f) {
                                var best = 0f
                                for (i in 0 until 5) {
                                    val band = i.toFloat()
                                    val sx = hashF(band, 3.3f)
                                    val present = if (hashF(band, 9.1f) >= 0.5f) 1f else 0f
                                    val dxp = kotlin.math.abs(x - sx * w)
                                    val widthPx = 1f + hashF(band, 7.7f) * 4f
                                    val line = 1f - smoothstep3(widthPx * 0.3f, widthPx, dxp)
                                    val flicker = 0.6f + 0.4f * hashF(kotlin.math.floor(y / 10f), band)
                                    val s = present * line * flicker
                                    if (s > best) best = s
                                }
                                rr -= best * scratch * 0.55f
                                gg -= best * scratch * 0.55f
                                bb -= best * scratch * 0.55f
                            }
                            if (lightLeak > 0f) {
                                val ndcX = (x - cx) / (w * 0.5f)
                                val ndcY = (y - cy) / (h * 0.5f)
                                val tlx = ndcX + 1f
                                val tly = ndcY + 1f
                                val tlLen = kotlin.math.sqrt(tlx * tlx + tly * tly)
                                val brx = ndcX - 1f
                                val bry = ndcY - 1f
                                val brLen = kotlin.math.sqrt(brx * brx + bry * bry)
                                val tl = 1f - smoothstep3(0.15f, 1.5f, tlLen)
                                val br = 1f - smoothstep3(0.15f, 1.5f, brLen)
                                val m = (tl * 0.75f + br * 0.4f).coerceIn(0f, 1f)
                                rr += 1.0f * m * lightLeak * 0.35f
                                gg += 0.55f * m * lightLeak * 0.35f
                                bb += 0.22f * m * lightLeak * 0.35f
                            }

                            val fr8 = (rr * 255f + 0.5f).toInt().coerceIn(0, 255)
                            val fg8 = (gg * 255f + 0.5f).toInt().coerceIn(0, 255)
                            val fb8 = (bb * 255f + 0.5f).toInt().coerceIn(0, 255)
                            pixels[p] = (a shl 24) or (fr8 shl 16) or (fg8 shl 8) or fb8
                            p++
                            x++
                            if (x == w) { x = 0; y++ }
                        }
                    }
                }.awaitAll()
            }
        }

        target.setPixels(pixels, 0, w, 0, 0, w, h)

        // The LUT trilinear blend is now folded into the parallel chunks
        // above; no separate second pixel pass is needed.
        completed = true
        return target
    } finally {
        releaseFilterBuffers(buffers, completed)
    }
}

/** GLSL `fract(x)` = x - floor(x), in [0, 1). */
private fun fract(x: Float): Float = x - kotlin.math.floor(x.toDouble()).toFloat()

/**
 * Portable float hash matching the GLSL `hash(vec2)` used by the live
 * preview and GPU capture shaders (both `FRAG_SHADER` copies):
 *
 * ```
 * vec3 p3 = fract(vec3(p.xyx) * 0.1031);
 * p3 += dot(p3, p3.yzx + 33.33);
 * return fract((p3.x + p3.y) * p3.z);
 * ```
 *
 * This is the classic sin-free "hash12" fract-multiply hash. It replaces
 * `fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453)`, whose double-
 * precision `sin` cost 8–20 transcendental calls per grain pixel (~100 M
 * per 12 MP capture). The fract-multiply form is only multiplies and adds.
 * It keys dust and scratches (both back-ends share this field and match
 * within float precision); grain uses the seeded integer cellHash / fbmGrain
 * instead so every capture gets a fresh value-noise field.
 */
private fun hashF(x: Float, y: Float): Float {
    // vec3(p.xyx): the z component mirrors x.
    val p1 = fract(x * 0.1031f)
    val p2 = fract(y * 0.1031f)
    val p3 = fract(x * 0.1031f)
    val d = p1 * (p2 + 33.33f) + p2 * (p3 + 33.33f) + p3 * (p1 + 33.33f)
    return fract((p1 + d + p2 + d) * (p3 + d))
}

/** GLSL `smoothstep(edge0, edge1, x)` equivalent (3rd-order). */
private fun smoothstep3(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** Largest `grainSeed` a capture may mint. Must stay tiny: the seed travels
 * to the GPU as a `float` uniform, where values past ~2^24 lose integer
 * precision and quantize the hash lattice into visible repeating blocks.
 * 0..255 is exactly representable even in `mediump`. */
const val MAX_GRAIN_SEED = 256

/**
 * One lattice-cell hash in [-1, 1] for the procedural fBm grain.
 *
 * Integer avalanche (xorshift + multiply finalizer — the same mixing
 * imageonline's cellHash uses) mapped to a signed range. Each lattice point
 * is one hash; value-noise interpolation below turns the lattice into the
 * smooth clumps film grain needs. Top 24 bits feed the float so the full
 * mantissa is used (a 32-bit int loses low bits on conversion).
 */
private fun cellHash(x: Int, y: Int, seed: Int): Float {
    var r = x * 374761393 + y * 668265263 + seed * 1442695041
    r = (r xor (r ushr 13)) * 1274126177
    r = r xor (r ushr 16)
    // (r>>>0)/2^32*2 - 1 == (r>>>8)/2^23 - 1, done in 24-bit float space.
    return (r ushr 8) * (1f / 8388608f) - 1f
}

/**
 * One octave of smoothstep-faded bilinear value noise in [-1, 1].
 * [cell] is the lattice spacing in pixels; finer = smaller structure.
 */
private fun valueOctave(px: Float, py: Float, cell: Float, seed: Int): Float {
    val fx = px / cell
    val fy = py / cell
    val ix = kotlin.math.floor(fx)
    val iy = kotlin.math.floor(fy)
    val tx = fx - ix
    val ty = fy - iy
    // Smoothstep fade t^2*(3-2t) on both axes: eases each cell into its
    // neighbour so the lattice has no seams or byte-quantization terracing.
    val sx = tx * tx * (3f - 2f * tx)
    val sy = ty * ty * (3f - 2f * ty)
    val x0 = ix.toInt()
    val y0 = iy.toInt()
    val v00 = cellHash(x0, y0, seed)
    val v10 = cellHash(x0 + 1, y0, seed)
    val v01 = cellHash(x0, y0 + 1, seed)
    val v11 = cellHash(x0 + 1, y0 + 1, seed)
    val top = v00 + (v10 - v00) * sx
    val bot = v01 + (v11 - v01) * sx
    return top + (bot - top) * sy
}

/**
 * 3-octave fBm grain field at one pixel: lattice cells [cell], [cell]/2,
 * [cell]/4 weighted 1.0, 0.5, 0.3 (imageonline's grainField). The finer
 * octaves add speckle atop the coarse clumps; the per-octave seed offsets
 * (+97, +193) decorrelate them so they don't stack into a lattice. [seed]
 * already folds in the grain seed and channel salt. Matches the GLSL copy
 * in LutPreviewRenderer so live preview and capture agree.
 */
private fun fbmGrain(px: Float, py: Float, cell: Float, seed: Int): Float {
    // Fade each octave out as its lattice approaches the pixel Nyquist limit
    // (see the GLSL octaveFade). Below ~2px a value-noise octave aliases into
    // large low-frequency Moire blocks; dropping it keeps only resolvable
    // detail. The base octave is always >=1px so it stays at full weight.
    return valueOctave(px, py, cell, seed) +
        0.5f * smoothstep3(1f, 2f, cell * 0.5f) * valueOctave(px, py, cell * 0.5f, seed + 97) +
        0.3f * smoothstep3(1f, 2f, cell * 0.25f) * valueOctave(px, py, cell * 0.25f, seed + 193)
}

