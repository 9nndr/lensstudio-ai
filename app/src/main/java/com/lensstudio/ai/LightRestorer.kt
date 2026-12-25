package com.lensstudio.ai

import android.graphics.Bitmap

/**
 * The default 1x path: a visible camera-style render, not a gentle clean-up.
 *
 * 1. dehaze: dark-channel prior at quarter resolution, blended by strength, then the frame's own
 *    median luma is restored so the dehaze cannot darken the photo;
 * 2. local tone mapping: an edge-preserving base opens the shadows and rolls off the highlights,
 *    and the detail residual is added back with a clamp so strong edges cannot ring;
 * 3. clarity: mid-frequency local contrast gated by a structure mask, so textured cloud and
 *    foliage gain and a smooth sky stays smooth;
 * 4. masked sharpening: small-radius unsharp on a band mask, backed off on the strongest edges
 *    and in deep shadow where only noise lives;
 * 5. texture-aware luminance grain: full where there is texture, about 40% on flat areas;
 * 6. chroma is smoothed before the luma work, and a small vibrance lift is applied last.
 *
 * Hue and white balance are left alone: the tone work is luminance-only and the RGB is rebuilt by
 * scaling with the luminance ratio, so colour ratios survive.
 *
 * The base field and the haze transmission are computed once at quarter resolution and sampled
 * bilinearly; the per-pixel work runs in horizontal bands, so peak memory depends on the image
 * width, not its area. Above [MAX_PIXELS] the photo is downscaled first.
 */
object LightRestorer {

    data class Result(val bitmap: Bitmap, val millis: Long)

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
        task: Task? = null,
        forceDenoise: Boolean = false,
        onProgress: ((Float) -> Unit)? = null
    ): Result? {
        val t0 = System.currentTimeMillis()
        val work = fit(src, MAX_PIXELS)
        val w = work.width
        val h = work.height
        val s = strength.coerceIn(0f, 1.5f)

        // --- global fields at quarter resolution -------------------------------------------------
        val dw = ((w + 3) / 4).coerceAtLeast(1)
        val dh = ((h + 3) / 4).coerceAtLeast(1)
        val small = if (dw * 4 >= w && dh * 4 >= h) work else Bitmap.createScaledBitmap(work, dw, dh, true)
        val sp = IntArray(dw * dh)
        small.getPixels(sp, 0, dw, 0, 0, dw, dh)
        val nS = dw * dh
        val sR = FloatArray(nS); val sG = FloatArray(nS); val sB = FloatArray(nS)
        val dark = FloatArray(nS)
        for (i in 0 until nS) {
            val c = sp[i]
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            sR[i] = r; sG[i] = g; sB[i] = b
            dark[i] = minOf(r, g, b)
        }
        // atmospheric light: mean colour of the brightest 0.1% of the dark channel
        val darkMin = minFilter(dark, dw, dh, 3)
        val order = darkMin.sortedArray()
        val cut = order[(order.size - 1 - (order.size / 1000).coerceAtLeast(1)).coerceIn(0, order.size - 1)]
        var aR = 0f; var aG = 0f; var aB = 0f; var aN = 0
        for (i in 0 until nS) {
            if (darkMin[i] >= cut) { aR += sR[i]; aG += sG[i]; aB += sB[i]; aN++ }
        }
        if (aN == 0) aN = 1
        aR = (aR / aN).coerceIn(0.35f, 1f)
        aG = (aG / aN).coerceIn(0.35f, 1f)
        aB = (aB / aN).coerceIn(0.35f, 1f)
        val aMax = maxOf(aR, aG, aB)

        // transmission, smoothed so the dehaze cannot mottle a smooth sky
        val dehazeAmount = 0.55f * s
        val tMap = FloatArray(nS)
        for (i in 0 until nS) tMap[i] = (1f - 0.55f * (darkMin[i] / aMax)).coerceIn(0.6f, 1f)
        val tSmooth = guided(tMap, dw, dh, 6, 2e-3f)

        // exposure match: keep the photo's own median luma through the dehaze
        val lumaS = FloatArray(nS)
        for (i in 0 until nS) lumaS[i] = 0.2126f * sR[i] + 0.7152f * sG[i] + 0.0722f * sB[i]
        val medBefore = median(lumaS)
        var medAfter = 0f
        if (dehazeAmount > 0.001f) {
            val tmp = FloatArray(nS)
            for (i in 0 until nS) {
                val t = tSmooth[i]
                val r = (sR[i] - aR) / t + aR
                val g = (sG[i] - aG) / t + aG
                val b = (sB[i] - aB) / t + aB
                tmp[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
            }
            medAfter = median(tmp)
        }
        val gain = if (medAfter > 1e-4f) ((medBefore / medAfter) * (1f + 0.05f * s)).coerceIn(0.85f, 1.6f) else 1f

        // tone-map base of the dehazed luma, quarter resolution
        val baseSmall = FloatArray(nS)
        for (i in 0 until nS) {
            val t = if (dehazeAmount > 0.001f) tSmooth[i] else 1f
            val r = ((sR[i] - aR) / t + aR) * gain
            val g = ((sG[i] - aG) / t + aG) * gain
            val b = ((sB[i] - aB) / t + aB) * gain
            baseSmall[i] = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
        }
        val baseField = guided(baseSmall, dw, dh, 12, 4e-3f)

        // --- per-band work at full resolution ---------------------------------------------------
        val out = IntArray(w * h)
        val band = 128
        val overlap = 32          // wider than the biggest full-resolution radius (guided 8)
        val noise = noiseEstimate(work)
        val denoise = if (!forceDenoise && noise < 1.8f) 0f else 0.35f * s
        val clarityAmt = 0.85f * s
        val sharpenAmt = 0.7f * s
        val grainAmp = 2.6f * s

        var y0 = 0
        while (y0 < h) {
            if (task?.cancelled == true) return null
            val y1 = minOf(h, y0 + band)
            val top = (y0 - overlap).coerceAtLeast(0)
            val bottom = (y1 + overlap).coerceAtMost(h)
            val rows = bottom - top
            val n = w * rows
            val px = IntArray(n)
            work.getPixels(px, 0, w, 0, top, w, rows)

            val lr = FloatArray(n); val lg = FloatArray(n); val lb = FloatArray(n)
            val ly = FloatArray(n)
            for (yy in 0 until rows) {
                val gy = (top + yy) / 4f
                for (xx in 0 until w) {
                    val i = yy * w + xx
                    val c = px[i]
                    var r = ((c shr 16) and 0xFF) / 255f
                    var g = ((c shr 8) and 0xFF) / 255f
                    var b = (c and 0xFF) / 255f
                    if (dehazeAmount > 0.001f) {
                        val t = bilinear(tSmooth, dw, dh, xx / 4f, gy)
                        val jr = ((r - aR) / t + aR) * gain
                        val jg = ((g - aG) / t + aG) * gain
                        val jb = ((b - aB) / t + aB) * gain
                        r += dehazeAmount * (jr - r)
                        g += dehazeAmount * (jg - g)
                        b += dehazeAmount * (jb - b)
                    }
                    lr[i] = r.coerceIn(0f, 1f)
                    lg[i] = g.coerceIn(0f, 1f)
                    lb[i] = b.coerceIn(0f, 1f)
                    ly[i] = 0.2126f * lr[i] + 0.7152f * lg[i] + 0.0722f * lb[i]
                }
            }

            // optional denoise for genuinely noisy photos, before anything amplifies noise
            if (denoise > 0.01f) {
                val smooth = edgeAware(ly, w, rows)
                for (i in 0 until n) ly[i] += denoise * (smooth[i] - ly[i])
            }

            // chroma clean: smooth chroma only, so colour speckle in shadow goes and detail stays
            for (pass in 0 until 1) {
                val cR = FloatArray(n); val cG = FloatArray(n); val cB = FloatArray(n)
                for (i in 0 until n) { cR[i] = lr[i] - ly[i]; cG[i] = lg[i] - ly[i]; cB[i] = lb[i] - ly[i] }
                val sR2 = guided(cR, w, rows, 3, 2e-4f)
                val sG2 = guided(cG, w, rows, 3, 2e-4f)
                val sB2 = guided(cB, w, rows, 3, 2e-4f)
                val k = 0.85f
                for (i in 0 until n) {
                    lr[i] = ly[i] + cR[i] + k * (sR2[i] - cR[i])
                    lg[i] = ly[i] + cG[i] + k * (sG2[i] - cG[i])
                    lb[i] = ly[i] + cB[i] + k * (sB2[i] - cB[i])
                }
            }

            // local tone mapping: shadow lift and highlight rolloff on the base, clamped detail back
            for (yy in 0 until rows) {
                val gy = (top + yy) / 4f
                for (xx in 0 until w) {
                    val i = yy * w + xx
                    val base = bilinear(baseField, dw, dh, xx / 4f, gy).coerceIn(0f, 1f)
                    val L = ly[i]
                    // shadow lift, pulled back on saturated midtones so grass and sky keep the colour he shot
                    val mx = maxOf(lr[i], lg[i], lb[i]); val mn = minOf(lr[i], lg[i], lb[i])
                    val sat = if (mx > 1e-4f) (mx - mn) / mx else 0f
                    val liftScale = 1f - 0.5f * sat
                    var bb = base + 0.11f * s * liftScale * cube(1f - base)
                    val hi = ((bb - 0.78f) / 0.22f).coerceIn(0f, 1f)
                    bb -= 0.5f * s * hi * hi * (bb - 0.78f)
                    val d = (L - base).coerceIn(-0.07f, 0.07f)
                    ly[i] = (bb + d * (1f + 0.3f * s)).coerceIn(0f, 1f)
                }
            }

            // clarity: mid-frequency contrast, gated by structure
            if (clarityAmt > 0.01f) {
                val base2 = guided(ly, w, rows, 8, 1e-2f)
                val hp = FloatArray(n)
                for (i in 0 until n) hp[i] = ly[i] - base2[i]
                val hpS = boxBlur(hp, w, rows, 3)
                for (i in 0 until n) {
                    val m = ((kotlin.math.abs(hpS[i]) - 0.0015f) / 0.012f).coerceIn(0f, 1f)
                    ly[i] = (ly[i] + clarityAmt * hp[i] * m).coerceIn(0f, 1f)
                }
            }

            // masked sharpen: band mask on edge magnitude, none in deep shadow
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

            // texture-aware grain, then vibrance, then rebuild RGB by the luminance ratio
            var seed = 0x9E3779B9.toInt() + top
            val tw = 0.4f + 0.6f
            for (yy in 0 until rows) {
                for (xx in 0 until w) {
                    val i = yy * w + xx
                    val L0 = 0.2126f * lr[i] + 0.7152f * lg[i] + 0.0722f * lb[i]
                    var L1 = ly[i]
                    if (grainAmp > 0.01f) {
                        seed = seed * 1664525 + 1013904223
                        val u1 = ((seed ushr 8) and 0xFFFF) / 65535f
                        seed = seed * 1664525 + 1013904223
                        val u2 = ((seed ushr 8) and 0xFFFF) / 65535f
                        seed = seed * 1664525 + 1013904223
                        val u3 = ((seed ushr 8) and 0xFFFF) / 65535f
                        val gauss = (u1 + u2 + u3 - 1.5f) * 2f
                        // texture gate from the local high-pass of the finished luminance
                        val hpv = kotlin.math.abs(ly[i] - boxAt(ly, w, rows, xx, yy, 2)) / 255f
                        val tex = ((hpv - 0.0015f) / 0.008f).coerceIn(0f, 1f)
                        val weight = 0.4f + 0.6f * tex
                        L1 = (L1 + gauss * (grainAmp / 255f) * weight * ((L1 * 2f).coerceIn(0.25f, 1f))).coerceIn(0f, 1f)
                    }
                    val ratio = if (L0 > 1e-4f) L1 / L0 else 1f
                    var r = (lr[i] * ratio).coerceIn(0f, 1f)
                    var g = (lg[i] * ratio).coerceIn(0f, 1f)
                    var b = (lb[i] * ratio).coerceIn(0f, 1f)
                    if (s > 0.01f) {
                        val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
                        val sat = if (mx > 1e-4f) (mx - mn) / mx else 0f
                        val vg = minOf(1.12f, 1f + s * 0.06f * sq(1f - sat))
                        val l0 = 0.2126f * r + 0.7152f * g + 0.0722f * b
                        r = (l0 + (r - l0) * vg).coerceIn(0f, 1f)
                        g = (l0 + (g - l0) * vg).coerceIn(0f, 1f)
                        b = (l0 + (b - l0) * vg).coerceIn(0f, 1f)
                    }
                    px[i] = (0xFF shl 24) or
                            ((r * 255f + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                            ((g * 255f + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                            (b * 255f + 0.5f).toInt().coerceIn(0, 255)
                }
            }

            val coreStart = (y0 - top) * w
            System.arraycopy(px, coreStart, out, y0 * w, (y1 - y0) * w)
            y0 = y1
            onProgress?.invoke(y0.toFloat() / h)
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        return Result(result, System.currentTimeMillis() - t0)
    }

    // --- helpers -------------------------------------------------------------------------------

    private fun cube(x: Float): Float = x * x * x
    private fun sq(x: Float): Float = x * x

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

    private fun median(a: FloatArray): Float {
        val c = a.copyOf()
        c.sort()
        return if (c.isEmpty()) 0f else c[c.size / 2]
    }

    private fun boxAt(src: FloatArray, w: Int, h: Int, x: Int, y: Int, r: Int): Float {
        var sum = 0f; var cnt = 0
        for (yy in (y - r)..(y + r)) {
            val sy = yy.coerceIn(0, h - 1)
            for (xx in (x - r)..(x + r)) {
                sum += src[sy * w + xx.coerceIn(0, w - 1)]; cnt++
            }
        }
        return sum / cnt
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

    /** Separable min filter, used for the dark channel. */
    private fun minFilter(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var m = Float.MAX_VALUE
                for (k in -r..r) { val v = src[y * w + (x + k).coerceIn(0, w - 1)]; if (v < m) m = v }
                tmp[y * w + x] = m
            }
        }
        val out = FloatArray(src.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var m = Float.MAX_VALUE
                for (k in -r..r) { val v = tmp[(y + k).coerceIn(0, h - 1) * w + x]; if (v < m) m = v }
                out[y * w + x] = m
            }
        }
        return out
    }

    /** Bilinear sample of a coarse field at fractional coordinates. */
    private fun bilinear(src: FloatArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        val x0 = fx.toInt().coerceIn(0, w - 1)
        val y0 = fy.toInt().coerceIn(0, h - 1)
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = (fx - x0).coerceIn(0f, 1f)
        val ty = (fy - y0).coerceIn(0f, 1f)
        val a = src[y0 * w + x0] * (1 - tx) + src[y0 * w + x1] * tx
        val b = src[y1 * w + x0] * (1 - tx) + src[y1 * w + x1] * tx
        return a * (1 - ty) + b * ty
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
