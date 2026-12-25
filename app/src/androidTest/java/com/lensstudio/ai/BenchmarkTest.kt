package com.lensstudio.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Proves the band pipeline holds at the extremes a phone camera can hand us: 2MP, 12MP, and a
 * 48MP file decoded exactly the way the app decodes it. Logs milliseconds and heap so the CI log
 * carries the numbers even if the artifact upload fails.
 */
@RunWith(AndroidJUnit4::class)
class BenchmarkTest {

    @Test
    fun lightPipelineScales() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val assets = inst.context.assets
        val base = BitmapFactory.decodeStream(assets.open("bench/gt_1015.png"))

        run("2mp", Bitmap.createScaledBitmap(base, 1600, 1200, true))
        run("12mp", Bitmap.createScaledBitmap(base, 4000, 3000, true))

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        assets.open("bench/big48.jpg").use { BitmapFactory.decodeStream(it, null, bounds) }
        val sample = LightRestorer.sampleSizeFor(bounds.outWidth, bounds.outHeight)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val big = assets.open("bench/big48.jpg").use { BitmapFactory.decodeStream(it, null, opts) }!!
        Log.i(
            "BENCH",
            JSONObject()
                .put("kind", "decode48")
                .put("file", "${bounds.outWidth}x${bounds.outHeight}")
                .put("sample", sample)
                .put("decoded", "${big.width}x${big.height}")
                .toString()
        )
        run("48mp-file", big)
    }

    private fun run(name: String, bmp: Bitmap) {
        val noise = LightRestorer.noiseEstimate(bmp)
        LightRestorer.restore(bmp, 1f)
        val t0 = System.currentTimeMillis()
        val res = LightRestorer.restore(bmp, 1f)
        val ms = System.currentTimeMillis() - t0
        val t1 = System.currentTimeMillis()
        LightRestorer.restore(bmp, 1f, null, forceDenoise = true)
        val fullMs = System.currentTimeMillis() - t1
        val rt = Runtime.getRuntime()
        Log.i(
            "BENCH",
            JSONObject()
                .put("kind", name)
                .put("in", "${bmp.width}x${bmp.height}")
                .put("out", res?.bitmap?.let { "${it.width}x${it.height}" } ?: "null")
                .put("ms", ms)
                .put("fullDenoiseMs", fullMs)
                .put("noise", (Math.round(noise * 100) / 100.0))
                .put("gated", noise < 1.8f)
                .put("heapUsedMb", (rt.totalMemory() - rt.freeMemory()) / 1048576)
                .put("heapMaxMb", rt.maxMemory() / 1048576)
                .toString()
        )
    }
}
