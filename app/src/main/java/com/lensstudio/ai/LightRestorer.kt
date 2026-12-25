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
 * A clean photo therefore stays essentially itself; a noisy or compressed one is cleaned up.
 * Everything is O(pixels) with running-sum box blurs, so a 12MP pass stays under a second.
 */
object LightRestorer {

    data class Result(val bitmap: Bitmap, val millis: Long)

    fun restore(src: Bitmap, strength: Float = 1f): Result {
        val t0 = System.currentTimeMillis()
        val w = src.width
        val h = src.height
        val n = w * h
        val px = IntArray(n)
        src.getPixels(px, 0, w, 0, 0, w, h)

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

        val s = strength.coerceIn(0f, 1.5f)
        val denoise = 0.35f * s
        val detail = 0.32f * s
        val grainSigma = 2.2f * s

        val yd = FloatArray(n)
        for (yy in 0 until h) {
            for (xx in 0 until w) {
                val i = yy * w + xx
                val centre = y[i]
                var acc = 0f
                var wsum = 0f
                for (dy in -1..1) {
                    val sy = (yy + dy).coerceIn(0, h - 1)
                    for (dx in -1..1) {
                        val v = y[sy * w + (xx + dx).coerceIn(0, w - 1)]
                        val d = v - centre
                        val wgt = 1f / (1f + d * d / 64f)
                        acc += wgt * v
                        wsum += wgt
                    }
                }
                yd[i] = centre * (1f - denoise) + (acc / wsum) * denoise
            }
        }

        val blur2 = boxBlur(yd, w, h, 2)
        val blur1 = boxBlur(yd, w, h, 1)
        val blur3 = boxBlur(yd, w, h, 3)
        for (i in 0 until n) {
            val d = (yd[i] - blur2[i]).coerceIn(-10f, 10f)
            val edge = kotlin.math.abs(blur1[i] - blur3[i])
            val mask = 1f / (1f + (edge / 3f) * (edge / 3f))
            yd[i] += detail * d * mask
        }

        for (i in 0 until n) {
            var v = yd[i] / 255f
            if (v > 0.8f) v = 0.8f + (v - 0.8f) / (1f + (v - 0.8f) * 3f)
            val lift = 0.045f * (1f - v) * (1f - v) * (1f - v) * kotlin.math.sqrt(kotlin.math.abs(v))
            yd[i] = ((v + lift).coerceIn(0f, 1f)) * 255f
        }

        if (grainSigma > 0.01f) {
            var seed = 0x9E3779B9.toInt()
            for (i in 0 until n) {
                seed = seed * 1664525 + 1013904223
                val u1 = ((seed ushr 8) and 0xFFFF) / 65535f
                seed = seed * 1664525 + 1013904223
                val u2 = ((seed ushr 8) and 0xFFFF) / 65535f
                seed = seed * 1664525 + 1013904223
                val u3 = ((seed ushr 8) and 0xFFFF) / 65535f
                val gaussian = (u1 + u2 + u3 - 1.5f) * 2f
                yd[i] = (yd[i] + gaussian * grainSigma).coerceIn(0f, 255f)
            }
        }

        val cbS = boxBlur(cb, w, h, 2)
        val crS = boxBlur(cr, w, h, 2)

        val out = IntArray(n)
        for (i in 0 until n) {
            val yy = yd[i]
            val ccb = cb[i] * 0.5f + cbS[i] * 0.5f
            val ccr = cr[i] * 0.5f + crS[i] * 0.5f
            val r = (yy + 1.402f * (ccr - 128f)).toInt().coerceIn(0, 255)
            val g = (yy - 0.344136f * (ccb - 128f) - 0.714136f * (ccr - 128f)).toInt().coerceIn(0, 255)
            val b = (yy + 1.772f * (ccb - 128f)).toInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        return Result(result, System.currentTimeMillis() - t0)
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
