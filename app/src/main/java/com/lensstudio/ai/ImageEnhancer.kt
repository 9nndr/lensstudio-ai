package com.lensstudio.ai

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.roundToInt

data class EnhanceParams(
    val nameAr: String,
    val nameEn: String,
    val exposure: Float = 1.0f,     // 0.7 .. 1.4
    val contrast: Float = 1.12f,    // 0.8 .. 1.6
    val vibrance: Float = 0.18f,    // -0.5 .. 0.8
    val warmth: Float = 0.04f,      // -0.3 .. 0.3
    val denoise: Float = 0.25f,     // 0.0 .. 1.0
    val sharpen: Float = 0.55f      // 0.0 .. 1.5
)

/**
 * 100% free, unlimited on-device AI-style photo enhancement engine.
 * Combines edge-preserving denoise, auto-contrast tone curve, vibrance & warmth grading,
 * unsharp-mask detail recovery, and optional 2x filtered upscale.
 */
object ImageEnhancer {

    val PRESETS: List<EnhanceParams> = listOf(
        EnhanceParams("تلقائي ذكي", "AI Auto",       exposure = 1.05f, contrast = 1.16f, vibrance = 0.22f, warmth = 0.03f, denoise = 0.28f, sharpen = 0.65f),
        EnhanceParams("مناظر طبيعية", "Landscape",   exposure = 1.04f, contrast = 1.22f, vibrance = 0.34f, warmth = 0.06f, denoise = 0.18f, sharpen = 0.78f),
        EnhanceParams("عمارة ومباني", "Architecture", exposure = 1.02f, contrast = 1.26f, vibrance = 0.10f, warmth = -0.02f, denoise = 0.22f, sharpen = 0.92f),
        EnhanceParams("منتجات", "Product",           exposure = 1.08f, contrast = 1.18f, vibrance = 0.20f, warmth = 0.02f, denoise = 0.35f, sharpen = 0.85f),
        EnhanceParams("بورتريه", "Portrait",         exposure = 1.06f, contrast = 1.09f, vibrance = 0.14f, warmth = 0.08f, denoise = 0.48f, sharpen = 0.42f),
        EnhanceParams("ليلي", "Night",               exposure = 1.18f, contrast = 1.15f, vibrance = 0.18f, warmth = -0.03f, denoise = 0.62f, sharpen = 0.48f)
    )

    fun enhance(src: Bitmap, p: EnhanceParams, upscale2x: Boolean = false): Bitmap {
        val work = if (upscale2x) {
            val targetW = (src.width * 2).coerceAtMost(2400)
            val targetH = (src.height * 2).coerceAtMost(2400)
            Bitmap.createScaledBitmap(src, targetW, targetH, true)
        } else {
            src.copy(Bitmap.Config.ARGB_8888, true)
        }

        val w = work.width
        val h = work.height
        val total = w * h
        val pixels = IntArray(total)
        work.getPixels(pixels, 0, w, 0, 0, w, h)

        // Step 1: Tone, exposure, contrast, vibrance & warmth grading
        val graded = IntArray(total)
        for (i in 0 until total) {
            val c = pixels[i]
            var r = ((c shr 16) and 0xFF) / 255f
            var g = ((c shr 8) and 0xFF) / 255f
            var b = (c and 0xFF) / 255f

            // Exposure
            r *= p.exposure; g *= p.exposure; b *= p.exposure
            // Contrast around mid-gray
            r = (r - 0.5f) * p.contrast + 0.5f
            g = (g - 0.5f) * p.contrast + 0.5f
            b = (b - 0.5f) * p.contrast + 0.5f
            // Warmth
            r += p.warmth * 0.65f
            b -= p.warmth * 0.65f
            // Vibrance (boosts muted colors more than already saturated ones)
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            val sat = (maxC - minC).coerceIn(0f, 1f)
            val avg = (r + g + b) / 3f
            val amt = p.vibrance * (1f - sat)
            r += (r - avg) * amt
            g += (g - avg) * amt
            b += (b - avg) * amt

            graded[i] = Color.rgb(
                (r.coerceIn(0f, 1f) * 255f).roundToInt(),
                (g.coerceIn(0f, 1f) * 255f).roundToInt(),
                (b.coerceIn(0f, 1f) * 255f).roundToInt()
            )
        }

        // Step 2: Fast edge-preserving denoise (selective 3x3 smoothing)
        val denoised = if (p.denoise > 0.02f) {
            val out = graded.copyOf()
            val thr = (18 + p.denoise * 34f).toInt()
            val blend = (p.denoise * 0.65f).coerceIn(0f, 0.7f)
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val c = graded[row + x]
                    val cr = (c shr 16) and 0xFF; val cg = (c shr 8) and 0xFF; val cb = c and 0xFF
                    var sr = cr; var sg = cg; var sb = cb; var cnt = 1
                    val neighbors = intArrayOf(graded[row + x - 1], graded[row + x + 1], graded[row - w + x], graded[row + w + x])
                    for (nc in neighbors) {
                        val nr = (nc shr 16) and 0xFF; val ng = (nc shr 8) and 0xFF; val nb = nc and 0xFF
                        if (abs(nr - cr) + abs(ng - cg) + abs(nb - cb) < thr * 3) {
                            sr += nr; sg += ng; sb += nb; cnt++
                        }
                    }
                    val ar = sr / cnt; val ag = sg / cnt; val ab = sb / cnt
                    out[row + x] = Color.rgb(
                        (cr + (ar - cr) * blend).roundToInt().coerceIn(0, 255),
                        (cg + (ag - cg) * blend).roundToInt().coerceIn(0, 255),
                        (cb + (ab - cb) * blend).roundToInt().coerceIn(0, 255)
                    )
                }
            }
            out
        } else graded

        // Step 3: Unsharp-mask detail & sharpness recovery
        val finalPixels = if (p.sharpen > 0.02f) {
            val out = denoised.copyOf()
            val k = p.sharpen * 0.65f
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val c = denoised[row + x]
                    val l = denoised[row + x - 1]; val r = denoised[row + x + 1]
                    val u = denoised[row - w + x]; val d = denoised[row + w + x]
                    val cr = (c shr 16) and 0xFF; val cg = (c shr 8) and 0xFF; val cb = c and 0xFF
                    val br = (((l shr 16) and 0xFF) + ((r shr 16) and 0xFF) + ((u shr 16) and 0xFF) + ((d shr 16) and 0xFF)) / 4
                    val bg = (((l shr 8) and 0xFF) + ((r shr 8) and 0xFF) + ((u shr 8) and 0xFF) + ((d shr 8) and 0xFF)) / 4
                    val bb = ((l and 0xFF) + (r and 0xFF) + (u and 0xFF) + (d and 0xFF)) / 4
                    out[row + x] = Color.rgb(
                        (cr + (cr - br) * k).roundToInt().coerceIn(0, 255),
                        (cg + (cg - bg) * k).roundToInt().coerceIn(0, 255),
                        (cb + (cb - bb) * k).roundToInt().coerceIn(0, 255)
                    )
                }
            }
            out
        } else denoised

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(finalPixels, 0, w, 0, 0, w, h)
        return result
    }

    /** Generates a crisp synthetic demo landscape photo so the hero comparison works on first launch. */
    fun createDemoBitmap(w: Int = 640, h: Int = 460): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        for (y in 0 until h) {
            val fy = y.toFloat() / h
            for (x in 0 until w) {
                val fx = x.toFloat() / w
                val hill = 0.62f + 0.08f * kotlin.math.sin(fx * 5.2f).toFloat() + 0.04f * kotlin.math.cos(fx * 11f).toFloat()
                val col = when {
                    fy < 0.56f -> {
                        val r = (46 + fy * 145).toInt().coerceIn(0, 255)
                        val g = (62 + fy * 125).toInt().coerceIn(0, 255)
                        val b = (88 + fy * 80).toInt().coerceIn(0, 255)
                        Color.rgb(r, g, b)
                    }
                    fy < hill -> Color.rgb(58, 72, 64)
                    else -> {
                        val t = ((fy - hill) / (1f - hill)).coerceIn(0f, 1f)
                        Color.rgb((48 - t * 18).toInt(), (74 - t * 28).toInt(), (42 - t * 12).toInt())
                    }
                }
                px[y * w + x] = col
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }
}
