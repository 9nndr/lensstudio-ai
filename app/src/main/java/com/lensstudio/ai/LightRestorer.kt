package com.lensstudio.ai

import android.graphics.Bitmap

/**
 * The default 1x path: light restoration plus a camera-style finish.
 *
 * 1. edge-aware denoise on luminance, with chroma smoothed harder than luma so colour noise goes
 *    and texture stays;
 * 2. micro-contrast masked by edge magnitude, so it adds depth but cannot halo a horizon;
 * 3. a camera tone curve: gentle highlight rolloff and a small shadow lift, never a global
 *    contrast punch;
 * 4. fine luminance-only grain, added last, so the result reads as a camera rather than a phone;
 * 5. white balance and saturation are never touched.
 *
 * The photo is processed in horizontal bands with a few rows of overlap, so peak memory depends on
 * the image width, not its area: a 48MP file cannot OOM the app. Above [MAX_PIXELS] the photo is
 * downscaled first, because a 48MP ARGB bitmap alone is 192MB and no phone heap holds that.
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
        val out = IntArray(w * h)
        val s = strength.coerceIn(0f, 1.5f)
        // A clean photo has nothing to denoise: measure it once, then skip that pass entirely.
        val noise = noiseEstimate(work)
        val clean = !forceDenoise && noise < 1.8f
        val denoise = if (clean) 0f else 0.35f * s
        val detail = 0.32f * s
        val grainSigma = 2.2f * s

        val band = 128
        val overlap = 4          // larger than the biggest blur radius (3)
        var y0 = 0
        while (y0 < h) {
            if (task?.cancelled == true) return null
            val y1 = minOf(h, y0 + band)
            val top = (y0 - overlap).coerceAtLeast(0)
            val bottom = (y1 + overlap).coerceAtMost(h)
            val rows = bottom - top
            val px = IntArray(w * rows)
            work.getPixels(px, 0, w, 0, top, w, rows)

            val n = w * rows
            val y = FloatArray(n)
            val cb = FloatArray(n)
            val cr = FloatArray(n)
            for (i in 0 until n) {
                val c = px[i]
                val r = ((c shr 16) and 0xFF).toFloat()
                val g = ((c shr 8) and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                y[i] = 0.299f * r + 0.587f * g + 0.114f * b
                cb[i] = -0.168736f * r - 0.331264f * g + 0.5f * b + 128f
                cr[i] = 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
            }

            // 1. edge-aware denoise (3x3, cheap rational weight instead of an exponential)
            for (yy in 0 until rows) {
                for (xx in 0 until w) {
                    val i = yy * w + xx
                    val centre = y[i]
                    var acc = 0f
                    var wsum = 0f
                    for (dy in -1..1) {
                        val sy = (yy + dy).coerceIn(0, rows - 1)
                        for (dx in -1..1) {
                            val v = y[sy * w + (xx + dx).coerceIn(0, w - 1)]
                            val d = v - centre
                            val wgt = 1f / (1f + d * d / 64f)
                            acc += wgt * v
                            wsum += wgt
                        }
                    }
                    y[i] = centre * (1f - denoise) + (acc / wsum) * denoise
                }
            }

            // 2. micro-contrast, masked to flat areas so edges never halo
            val b2 = boxBlur(y, w, rows, 2)
            val b1 = boxBlur(y, w, rows, 1)
            val b3 = boxBlur(y, w, rows, 3)
            for (i in 0 until n) {
                val d = (y[i] - b2[i]).coerceIn(-10f, 10f)
                val edge = kotlin.math.abs(b1[i] - b3[i])
                val mask = 1f / (1f + (edge / 3f) * (edge / 3f))
                y[i] += detail * d * mask
            }

            // 3. camera tone curve: highlight rolloff above 0.8, gentle shadow lift
            for (i in 0 until n) {
                var v = y[i] / 255f
                if (v > 0.8f) v = 0.8f + (v - 0.8f) / (1f + (v - 0.8f) * 3f)
                val lift = 0.045f * (1f - v) * (1f - v) * (1f - v) * kotlin.math.sqrt(kotlin.math.abs(v))
                y[i] = ((v + lift).coerceIn(0f, 1f)) * 255f
            }

            // 4. luminance-only grain
            if (grainSigma > 0.01f) {
                var seed = 0x9E3779B9.toInt() + top
                for (i in 0 until n) {
                    seed = seed * 1664525 + 1013904223
                    val u1 = ((seed ushr 8) and 0xFFFF) / 65535f
                    seed = seed * 1664525 + 1013904223
                    val u2 = ((seed ushr 8) and 0xFFFF) / 65535f
                    seed = seed * 1664525 + 1013904223
                    val u3 = ((seed ushr 8) and 0xFFFF) / 65535f
                    val gaussian = (u1 + u2 + u3 - 1.5f) * 2f
                    // grain follows texture: full where there is detail, about 40% on flat walls and skin
                    val texture = kotlin.math.abs(d[i]).coerceAtMost(6f) / 6f
                    y[i] = (y[i] + gaussian * grainSigma * (0.4f + 0.6f * texture)).coerceIn(0f, 255f)
                }
            }

            // 5. chroma cleanup, then back to RGB
            val cbS = boxBlur(cb, w, rows, 2)
            val crS = boxBlur(cr, w, rows, 2)
            for (i in 0 until n) {
                val yy = y[i]
                val ccb = cb[i] * 0.5f + cbS[i] * 0.5f
                val ccr = cr[i] * 0.5f + crS[i] * 0.5f
                val r = (yy + 1.402f * (ccr - 128f)).toInt().coerceIn(0, 255)
                val g = (yy - 0.344136f * (ccb - 128f) - 0.714136f * (ccr - 128f)).toInt().coerceIn(0, 255)
                val b = (yy + 1.772f * (ccb - 128f)).toInt().coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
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
