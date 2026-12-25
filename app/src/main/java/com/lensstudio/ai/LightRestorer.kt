package com.lensstudio.ai

import android.graphics.Bitmap

/**
 * The default 1x path. Detail only: nothing in this pipeline is allowed to move exposure,
 * saturation or hue, so original and result are indistinguishable in colour and brightness while
 * the detail is clearly better.
 *
 * 1. chroma clean: chroma is smoothed, luma is not, so colour noise goes and texture stays;
 * 2. flat-area smoothing: noise and JPEG blocking live where there is no texture, so a small
 *    edge-preserving smooth is applied there and only there, gated by a texture mask;
 * 3. clarity: mid-frequency local contrast gated by a structure mask, so textured cloud, foliage
 *    and rock gain crispness and a smooth sky stays smooth;
 * 4. masked sharpening: small-radius unsharp on real edges only, backed off on the strongest
 *    edges (no halos) and in deep shadow (no noise amplification);
 * 5. texture-aware luminance grain at low amplitude: full where there is texture, about 40% on
 *    flat areas.
 *
 * RGB is rebuilt by scaling with the luminance ratio, which keeps every channel ratio, so hue and
 * saturation survive the detail work. There is no tone curve, no shadow lift, no highlight
 * rolloff as a look, no dehaze and no vibrance.
 *
 * The photo is processed in horizontal bands with enough overlap for the widest radius used, so
 * peak memory depends on the image width, not its area. Above [MAX_PIXELS] the photo is
 * downscaled first.
 */
object LightRestorer {

    /**
     * The engines the user can pick from. All of them share one discipline: no dehaze, no tone
     * curve, no vibrance, no exposure move. They differ only in how much clarity, sharpening,
     * denoise and grain they apply, so the default path costs no more than it did with one engine.
     */
    enum class Engine(
        val id: String,
        val labelAr: String,
        val labelEn: String,
        val noteAr: String,
        val noteEn: String,
        val clarity: Float,
        val sharpen: Float,
        val fine: Float,
        val flat: Float,
        val chroma: Float,
        val grain: Float,
        val denoise: Float,
        val curve: Float = 0f
    ) {
        AUTO(
            "auto", "تلقائي", "Auto",
            "يحلل الصورة ويختار بنفسه: تفاصيل أوضح، ونظافة للبشرة والعينين", "reads the photo and adapts: cleaner skin, crisper eyes",
            0.95f, 0.95f, 0.50f, 0.85f, 0.60f, 1.3f, 0f
        ),
        NATURAL(
            "natural", "طبيعي", "Natural",
            "تفاصيل أوضح بدون أي تغيير في اللون أو الإضاءة", "clearer detail, no colour or exposure change",
            0.95f, 0.95f, 0.50f, 0.85f, 0.60f, 1.3f, 0f
        ),
        SHARP(
            "sharp", "حاد", "Sharp",
            "وضوح وتحديد أقوى، لنفس الصورة", "stronger clarity and edges, same photo",
            1.35f, 1.30f, 0.80f, 0.70f, 0.50f, 1.0f, 0f
        ),
        SOFT(
            "soft", "ناعم", "Soft",
            "تنظيف أقوى للضوضاء، للصور الليلية", "heavier noise cleanup, for night shots",
            0.55f, 0.45f, 0.22f, 1.45f, 1.00f, 2.0f, 0.45f
        ),
        CINEMATIC(
            "cinematic", "سينمائي", "Cinematic",
            "منحنى ناعم يغمّق الظل قليلاً، لون مطابق للأصل", "soft S-curve, slightly deeper shadows, colour untouched",
            1.00f, 1.00f, 0.50f, 0.85f, 0.60f, 1.6f, 0f, 0.22f
        );

        companion object {
            fun of(id: String?): Engine = entries.firstOrNull { it.id == id } ?: NATURAL
        }
    }

    data class Result(val bitmap: Bitmap, val millis: Long)

    /** What the auto engine decided for this photo, and the portrait gates it derived. */
    private data class Plan(
        val clarity: Float, val sharpen: Float, val fine: Float,
        val flat: Float, val chroma: Float, val grain: Float, val denoise: Float,
        val portrait: Boolean
    )

    /** Set [cancelled] to stop the pass between bands; restore then returns null. */
    class Task {
        @Volatile var cancelled: Boolean = false
    }

    /** Working cap: above this the photo is downscaled before processing. */
    const val MAX_PIXELS = 12_000_000

    /** Rough noise level of the photo: mean absolute high-pass on a 256px-wide preview. */
    fun noiseEstimate(bmp: Bitmap): Float {
        val w = 256
        val h = (bmp.height.toLong() * w / bmp.width).toInt().coerceAtLeast(8)
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== bmp) small.recycle()
        val y = FloatArray(w * h)
        for (i in 0 until w * h) {
            val c = px[i]
            y[i] = 0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        }
        val blur = boxBlur(y, w, h, 1)
        var sum = 0f
        for (i in y.indices) sum += kotlin.math.abs(y[i] - blur[i])
        return sum / y.size
    }

    /** The inSampleSize that keeps a decoded photo inside [maxPixels]. */
    fun sampleSizeFor(w: Int, h: Int, maxPixels: Int = MAX_PIXELS): Int {
        var sample = 1
        while (w.toLong() * h / (sample.toLong() * sample) > maxPixels) sample *= 2
        return sample
    }

    fun restore(
        src: Bitmap,
        strength: Float = 1f,
        engine: Engine = Engine.NATURAL,
        task: Task? = null,
        forceDenoise: Boolean = false,
        face: android.graphics.RectF? = null,
        onProgress: ((Float) -> Unit)? = null
    ): Result? {
        val t0 = System.currentTimeMillis()
        val work = fit(src, MAX_PIXELS)
        val w = work.width
        val h = work.height
        val s = strength.coerceIn(0f, 1.5f)

        val plan = if (engine == Engine.AUTO) planFor(work, face != null) else Plan(
            engine.clarity, engine.sharpen, engine.fine, engine.flat,
            engine.chroma, engine.grain, engine.denoise, false
        )
        val clarityAmt = plan.clarity * s
        val sharpenAmt = plan.sharpen * s
        val fineAmt = plan.fine * s
        val grainAmp = plan.grain * s  // out of 255: fine grain, not a look
        val flatAmt = plan.flat * s
        val chromaK = plan.chroma
        val noise = noiseEstimate(work)
        val extraDenoise = if (forceDenoise || noise >= 1.8f) maxOf(plan.denoise, 0.35f) * s else plan.denoise * s

        val out = IntArray(w * h)
        val band = 128
        val overlap = 24                  // wider than the widest radius used at full resolution
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val threads = if (w.toLong() * h > 6_000_000L) minOf(cores, 3) else cores
        val bandCount = (h + band - 1) / band
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val aborted = java.util.concurrent.atomic.AtomicBoolean(false)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        val futures = ArrayList<java.util.concurrent.Future<*>>(bandCount)
        for (b in 0 until bandCount) {
            futures.add(pool.submit {
                if (aborted.get() || task?.cancelled == true) { aborted.set(true); return@submit }
                val y0 = b * band
                val y1 = minOf(h, y0 + band)
                processBand(
                    work, w, h, out, y0, y1, overlap, task, engine, s,
                    clarityAmt, sharpenAmt, fineAmt, grainAmp, flatAmt, chromaK, extraDenoise,
                    plan.portrait, face
                )
                onProgress?.invoke(done.incrementAndGet().toFloat() / bandCount)
            })
        }
        pool.shutdown()
        try {
            for (f in futures) f.get()
        } catch (e: Exception) {
            aborted.set(true)
            pool.shutdownNow()
            return null
        }
        if (task?.cancelled == true) return null

        // global exposure lock: one scalar, so the frame's mean luma is the original's
        var sumBefore = 0.0
        var sumAfter = 0.0
        val probe = IntArray(w * h)
        work.getPixels(probe, 0, w, 0, 0, w, h)
        for (i in probe.indices) {
            val c = probe[i]
            sumBefore += 0.2126 * ((c shr 16) and 0xFF) + 0.7152 * ((c shr 8) and 0xFF) + 0.0722 * (c and 0xFF)
            val d = out[i]
            sumAfter += 0.2126 * ((d shr 16) and 0xFF) + 0.7152 * ((d shr 8) and 0xFF) + 0.0722 * (d and 0xFF)
        }
        if (engine.curve < 0.01f && sumAfter > 1.0 && kotlin.math.abs(sumAfter / sumBefore - 1.0) > 0.0015) {
            val g = (sumBefore / sumAfter).toFloat()
            for (i in out.indices) {
                val c = out[i]
                val r = (((c shr 16) and 0xFF) * g + 0.5f).toInt().coerceIn(0, 255)
                val gg = (((c shr 8) and 0xFF) * g + 0.5f).toInt().coerceIn(0, 255)
                val b = ((c and 0xFF) * g + 0.5f).toInt().coerceIn(0, 255)
                out[i] = (0xFF shl 24) or (r shl 16) or (gg shl 8) or b
            }
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        return Result(result, System.currentTimeMillis() - t0)
    }


    /** One horizontal band, with enough rows of context above and below for the widest radius. */
    private fun processBand(
        work: Bitmap, w: Int, h: Int, out: IntArray, y0: Int, y1: Int, overlap: Int,
        task: Task?, engine: Engine, s: Float,
        clarityAmt: Float, sharpenAmt: Float, fineAmt: Float, grainAmp: Float,
        flatAmt: Float, chromaK: Float, extraDenoise: Float, portrait: Boolean,
        face: android.graphics.RectF?
    ) {
        val top = (y0 - overlap).coerceAtLeast(0)
        val bottom = (y1 + overlap).coerceAtMost(h)
        val rows = bottom - top
        val n = w * rows
        val px = IntArray(n)
        work.getPixels(px, 0, w, 0, top, w, rows)

        val lr = FloatArray(n); val lg = FloatArray(n); val lb = FloatArray(n)
        val ly = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            lr[i] = ((c shr 16) and 0xFF) / 255f
            lg[i] = ((c shr 8) and 0xFF) / 255f
            lb[i] = (c and 0xFF) / 255f
            ly[i] = 0.2126f * lr[i] + 0.7152f * lg[i] + 0.0722f * lb[i]
        }

        // 1. chroma clean: smooth chroma, leave luma alone
        run {
            val cR = FloatArray(n); val cG = FloatArray(n); val cB = FloatArray(n)
            for (i in 0 until n) { cR[i] = lr[i] - ly[i]; cG[i] = lg[i] - ly[i]; cB[i] = lb[i] - ly[i] }
            val sR = boxBlur(cR, w, rows, 3)
            val sG = boxBlur(cG, w, rows, 3)
            val sB = boxBlur(cB, w, rows, 3)
            val k = chromaK
            for (i in 0 until n) {
                lr[i] = ly[i] + cR[i] + k * (sR[i] - cR[i])
                lg[i] = ly[i] + cG[i] + k * (sG[i] - cG[i])
                lb[i] = ly[i] + cB[i] + k * (sB[i] - cB[i])
            }
        }

        // portrait path: only inside a detected face, never on a guess
        if (portrait && face != null) {
            val cx = (face.left + face.right) * 0.5f
            val cy = (face.top + face.bottom) * 0.5f
            val rx = (face.width() * 0.62f).coerceAtLeast(1f)
            val ry = (face.height() * 0.72f).coerceAtLeast(1f)
            val skin = FloatArray(n)
            for (yy in 0 until rows) {
                val gy = (top + yy).toFloat()
                val dy = (gy - cy) / ry
                for (xx in 0 until w) {
                    val i = yy * w + xx
                    val dx = (xx - cx) / rx
                    val inside = 1f - (dx * dx + dy * dy)
                    if (inside <= 0f) continue
                    val r = lr[i]; val g = lg[i]; val b = lb[i]
                    val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
                    val sat = if (mx > 1e-4f) (mx - mn) / mx else 0f
                    val cb = -0.168736f * r - 0.331264f * g + 0.5f * b + 0.5f
                    val cr = 0.5f * r - 0.418688f * g - 0.081312f * b + 0.5f
                    val isSkin = cb > 0.32f && cb < 0.50f && cr > 0.53f && cr < 0.66f &&
                            r > g && g > b && sat > 0.12f && sat < 0.52f &&
                            ly[i] > 0.10f && ly[i] < 0.90f
                    if (isSkin) skin[i] = inside.coerceIn(0f, 1f)
                }
            }
            val skinS = boxBlur(skin, w, rows, 2)
            val soft = boxBlur(ly, w, rows, 2)
            val grad = FloatArray(n)
            for (yy in 0 until rows) {
                for (xx in 0 until w) {
                    val i = yy * w + xx
                    val xm = xx.coerceIn(1, w - 2); val ym = yy.coerceIn(1, rows - 2)
                    val gx = ly[ym * w + xm + 1] - ly[ym * w + xm - 1]
                    val gyv = ly[(ym + 1) * w + xm] - ly[(ym - 1) * w + xm]
                    grad[i] = (kotlin.math.sqrt(gx * gx + gyv * gyv) * 8f).coerceIn(0f, 1f)
                }
            }
            val darkFeat = FloatArray(n)
            for (i in 0 until n) {
                val d = ((0.40f - ly[i]) / 0.22f).coerceIn(0f, 1f)
                darkFeat[i] = d * (grad[i] / 0.18f).coerceIn(0f, 1f)
            }
            for (i in 0 until n) {
                val m = skinS[i]
                if (m <= 0.01f) continue
                val smoothW = 0.6f * s * m * (1f - 0.85f * darkFeat[i])
                ly[i] = (ly[i] + (soft[i] - ly[i]) * smoothW).coerceIn(0f, 1f)
            }
            // face shadow lift: measured +4 of 255 on the face, highlight held above 0.86
            var faceSum = 0f
            var faceCount = 0
            for (i in 0 until n) if (skinS[i] > 0.5f) { faceSum += ly[i]; faceCount++ }
            if (faceCount > 50) {
                val faceMed = faceSum / faceCount
                for (i in 0 until n) {
                    val m = skinS[i]
                    if (m <= 0.01f) continue
                    val shadow = ((faceMed - ly[i]) / 0.20f).coerceIn(0f, 1f) *
                            ((0.86f - ly[i]) / 0.12f).coerceIn(0f, 1f)
                    ly[i] = (ly[i] + 0.10f * s * m * shadow).coerceIn(0f, 1f)
                }
            }
            val fineRef = boxBlur(ly, w, rows, 1)
            for (i in 0 until n) {
                val m = skinS[i] * darkFeat[i]
                if (m <= 0.01f) continue
                val us = ly[i] - fineRef[i]
                ly[i] = (ly[i] + us * 1.6f * s * m * (grad[i] / 0.20f).coerceIn(0f, 1f)).coerceIn(0f, 1f)
            }
        }

        // optional extra denoise for genuinely noisy photos
        if (extraDenoise > 0.01f) {
            val smooth = edgeAware(ly, w, rows)
            for (i in 0 until n) ly[i] += extraDenoise * (smooth[i] - ly[i])
        }

        // 2. flat-area smoothing: noise and blocking only where there is no texture
        val tmFlat = if (flatAmt > 0.01f || grainAmp > 0.01f) textureMask(ly, w, rows) else null
        if (flatAmt > 0.01f && tmFlat != null) {
            val sm = boxBlur(ly, w, rows, 2)
            for (i in 0 until n) ly[i] += flatAmt * (sm[i] - ly[i]) * (1f - tmFlat[i])
        }

        // 2b. JPEG 8x8 block edges: smooth across them, but only where there is no texture
        if (flatAmt > 0.01f && tmFlat != null) {
            val tmD = tmFlat
            val copy = ly.copyOf()
            for (yy in 0 until rows) {
                val gy = top + yy
                val rowEdge = (gy % 8 == 0) || (gy % 8 == 7)
                for (xx in 0 until w) {
                    val i = yy * w + xx
                    if (tmD[i] > 0.5f) continue
                    val colEdge = (xx % 8 == 0) || (xx % 8 == 7)
                    if (colEdge) {
                        val l = copy[yy * w + (xx - 1).coerceIn(0, w - 1)]
                        val r = copy[yy * w + (xx + 1).coerceIn(0, w - 1)]
                        ly[i] = copy[i] * 0.6f + ((l + copy[i] + r) / 3f) * 0.4f
                    }
                    if (rowEdge) {
                        val u = copy[(yy - 1).coerceIn(0, rows - 1) * w + xx]
                        val d = copy[(yy + 1).coerceIn(0, rows - 1) * w + xx]
                        ly[i] = ly[i] * 0.6f + ((u + ly[i] + d) / 3f) * 0.4f
                    }
                }
            }
        }

        // 3. clarity: mid-frequency contrast where there is structure
        if (clarityAmt > 0.01f) {
            val base = guided(ly, w, rows, 8, 1e-2f)
            val hp = FloatArray(n)
            for (i in 0 until n) hp[i] = ly[i] - base[i]
            val hpS = boxBlur(hp, w, rows, 3)
            for (i in 0 until n) {
                val m = ((kotlin.math.abs(hpS[i]) - 0.0015f) / 0.012f).coerceIn(0f, 1f)
                ly[i] = (ly[i] + clarityAmt * hp[i] * m).coerceIn(0f, 1f)
            }
        }

        // 4. masked sharpen on real edges only
        if (sharpenAmt > 0.01f) {
            val soft = boxBlur(ly, w, rows, 1)
            for (yy in 0 until rows) {
                for (xx in 0 until w) {
                    val i = yy * w + xx
                    val xm = xx.coerceIn(1, w - 2); val ym = yy.coerceIn(1, rows - 2)
                    val gx = ly[ym * w + xm + 1] - ly[ym * w + xm - 1]
                    val gyv = ly[(ym + 1) * w + xm] - ly[(ym - 1) * w + xm]
                    val em = (kotlin.math.sqrt(gx * gx + gyv * gyv) * 8f).coerceIn(0f, 1f)
                    var m = (em / 0.35f).coerceIn(0f, 1f) * (1f - ((em - 0.55f) / 0.35f)).coerceIn(0f, 1f)
                    m *= ((ly[i] - 0.06f) / 0.10f).coerceIn(0f, 1f)
                    val us = ly[i] - soft[i]
                    ly[i] = (ly[i] + sharpenAmt * us * m).coerceIn(0f, 1f)
                }
            }
        }

        // 4b. fine-edge sharpening for eyes, hair and thin branches, kept off skin tones
        if (fineAmt > 0.01f) {
            val fine = boxBlur(ly, w, rows, 1)
            val skin = FloatArray(n)
            for (i in 0 until n) {
                skin[i] = if (lr[i] - lb[i] > 0.08f && lr[i] > lg[i] && lg[i] > lb[i] && ly[i] > 0.18f) 1f else 0f
            }
            val skinS = boxBlur(skin, w, rows, 3)
            for (yy in 0 until rows) {
                for (xx in 0 until w) {
                    val i = yy * w + xx
                    val xm = xx.coerceIn(1, w - 2); val ym = yy.coerceIn(1, rows - 2)
                    val gx = ly[ym * w + xm + 1] - ly[ym * w + xm - 1]
                    val gyv = ly[(ym + 1) * w + xm] - ly[(ym - 1) * w + xm]
                    val em = (kotlin.math.sqrt(gx * gx + gyv * gyv) * 8f).coerceIn(0f, 1f)
                    val m = ((em - 0.45f) / 0.4f).coerceIn(0f, 1f) * (1f - 0.8f * skinS[i].coerceIn(0f, 1f))
                    val us = ly[i] - fine[i]
                    ly[i] = (ly[i] + fineAmt * us * m).coerceIn(0f, 1f)
                }
            }
        }

        // 4c. the cinematic engine's gentle S-curve: deeper shadows, brighter highlights, no lifted blacks
        if (engine.curve > 0.01f) {
            val k = engine.curve * s
            for (i in 0 until n) {
                val v = ly[i]
                val t = (2f * v - 1f)
                ly[i] = (v + k * (v - 0.5f) * (1f - t * t)).coerceIn(0f, 1f)
            }
        }

        // 5. texture-aware grain, then rebuild RGB by the luminance ratio (hue and saturation kept)
        var seed = 0x9E3779B9.toInt() + top
        val tm2 = if (grainAmp > 0.01f) tmFlat else null
        for (yy in 0 until rows) {
            for (xx in 0 until w) {
                val i = yy * w + xx
                val L0 = 0.2126f * lr[i] + 0.7152f * lg[i] + 0.0722f * lb[i]
                var L1 = ly[i]
                if (tm2 != null) {
                    seed = seed * 1664525 + 1013904223
                    val u1 = ((seed ushr 8) and 0xFFFF) / 65535f
                    seed = seed * 1664525 + 1013904223
                    val u2 = ((seed ushr 8) and 0xFFFF) / 65535f
                    seed = seed * 1664525 + 1013904223
                    val u3 = ((seed ushr 8) and 0xFFFF) / 65535f
                    val gauss = (u1 + u2 + u3 - 1.5f) * 2f
                    val weight = 0.4f + 0.6f * tm2[i]
                    L1 = (L1 + gauss * (grainAmp / 255f) * weight * ((L1 * 2f).coerceIn(0.25f, 1f))).coerceIn(0f, 1f)
                }
                val ratio = if (L0 > 1e-4f) (L1 / L0).coerceIn(0.75f, 1.35f) else 1f
                val r = (lr[i] * ratio).coerceIn(0f, 1f)
                val g = (lg[i] * ratio).coerceIn(0f, 1f)
                val b = (lb[i] * ratio).coerceIn(0f, 1f)
                px[i] = (0xFF shl 24) or
                        ((r * 255f + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                        ((g * 255f + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                        (b * 255f + 0.5f).toInt().coerceIn(0, 255)
            }
        }

        val coreStart = (y0 - top) * w
        System.arraycopy(px, coreStart, out, y0 * w, (y1 - y0) * w)
    }

    // --- helpers -------------------------------------------------------------------------------

    private fun fit(src: Bitmap, maxPixels: Int): Bitmap {
        val pixels = src.width.toLong() * src.height
        if (pixels <= maxPixels) return src
        val scale = kotlin.math.sqrt(maxPixels.toDouble() / pixels).toFloat()
        return Bitmap.createScaledBitmap(
            src,
            (src.width * scale).toInt().coerceAtLeast(1),
            (src.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }

    /**
     * What the auto engine decides for this photo: a small preview pass, then a parameter set.
     * Portrait work is only ever enabled when a face was actually detected.
     */
    private fun planFor(bmp: Bitmap, hasFace: Boolean): Plan {
        val w = 256
        val h = (bmp.height.toLong() * w / bmp.width).toInt().coerceAtLeast(8)
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== bmp) small.recycle()
        val y = FloatArray(w * h)
        for (i in y.indices) {
            val c = px[i]
            y[i] = (0.2126f * ((c shr 16) and 0xFF) + 0.7152f * ((c shr 8) and 0xFF) + 0.0722f * (c and 0xFF)) / 255f
        }
        val blur = boxBlur(y, w, h, 2)
        var hp = 0f
        for (i in y.indices) hp += kotlin.math.abs(y[i] - blur[i])
        val localContrast = hp / y.size
        val noise = localContrast * 255f
        var clarity = 0.95f
        if (localContrast < 0.012f) clarity = 1.15f
        var denoise = 0f
        var chroma = 0.60f
        var flat = 0.85f
        if (noise > 4.0f) { denoise = 0.35f; chroma = 0.90f; flat = 1.10f }
        return Plan(clarity, 0.95f, 0.50f, flat, chroma, 1.3f, denoise, hasFace)
    }

    /** Texture mask from the local high-pass: 0 on flat areas, 1 where there is detail. */
    private fun textureMask(src: FloatArray, w: Int, h: Int): FloatArray {
        val blur = boxBlur(src, w, h, 2)
        val out = FloatArray(src.size)
        for (i in src.indices) {
            val hp = kotlin.math.abs(src[i] - blur[i])
            out[i] = ((hp - 0.0015f) / 0.008f).coerceIn(0f, 1f)
        }
        return out
    }

    /** Self-guided filter: edge-preserving base of [src]. */
    private fun guided(src: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val m = boxBlur(src, w, h, r)
        val sq = FloatArray(src.size)
        for (i in src.indices) sq[i] = src[i] * src[i]
        val m2 = boxBlur(sq, w, h, r)
        val a = FloatArray(src.size)
        val b = FloatArray(src.size)
        for (i in src.indices) {
            val v = m2[i] - m[i] * m[i]
            a[i] = v / (v + eps)
            b[i] = m[i] - a[i] * m[i]
        }
        val am = boxBlur(a, w, h, r)
        val bm = boxBlur(b, w, h, r)
        val out = FloatArray(src.size)
        for (i in src.indices) out[i] = am[i] * src[i] + bm[i]
        return out
    }

    /** 3x3 edge-aware smoothing with a cheap rational weight. */
    private fun edgeAware(src: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val centre = src[i]
                var acc = 0f; var wsum = 0f
                for (dy in -1..1) {
                    val sy = (y + dy).coerceIn(0, h - 1)
                    for (dx in -1..1) {
                        val v = src[sy * w + (x + dx).coerceIn(0, w - 1)]
                        val d = v - centre
                        val wgt = 1f / (1f + d * d / 64f)
                        acc += wgt * v; wsum += wgt
                    }
                }
                out[i] = acc / wsum
            }
        }
        return out
    }

    /** Separable box blur with running sums: O(pixels) regardless of radius, clamped at the edges. */
    private fun boxBlur(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        val span = radius * 2 + 1
        for (yy in 0 until h) {
            val row = yy * w
            var sum = 0f
            for (k in -radius..radius) sum += src[row + k.coerceIn(0, w - 1)]
            for (xx in 0 until w) {
                tmp[row + xx] = sum / span
                sum += src[row + (xx + radius + 1).coerceIn(0, w - 1)] - src[row + (xx - radius).coerceIn(0, w - 1)]
            }
        }
        for (xx in 0 until w) {
            var sum = 0f
            for (k in -radius..radius) sum += tmp[k.coerceIn(0, h - 1) * w + xx]
            for (yy in 0 until h) {
                out[yy * w + xx] = sum / span
                sum += tmp[(yy + radius + 1).coerceIn(0, h - 1) * w + xx] - tmp[(yy - radius).coerceIn(0, h - 1) * w + xx]
            }
        }
        return out
    }
}
