package com.lensstudio.ai

import android.graphics.Bitmap
import android.util.Log
import android.graphics.Bitmap
import android.util.LogFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * On-device comparison: the old filter chain versus the Real-ESRGAN model, on the same
 * degraded inputs, against the same ground truth. Writes PNGs and bench.json to the app's
 * external files dir so the CI job can pull them.
 */
@RunWith(AndroidJUnit4::class)
class BenchmarkTest {

    @Test
    fun compareFilterAgainstModel() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val testAssets = inst.context.assets
        val out = File(ctx.filesDir, "bench").apply { mkdirs() }
        val rows = JSONArray()
        val names = testAssets.list("bench")?.filter { it.startsWith("lr_") }?.sorted() ?: emptyList()

        val header = JSONObject()
            .put("engine", ModelEnhancer.describe(ctx))
            .put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("images", names.size)
        rows.put(header)

        for (name in names) {
            val id = name.removePrefix("lr_").removeSuffix(".png")
            val lr = BitmapFactory.decodeStream(testAssets.open("bench/$name"))
            val gt = BitmapFactory.decodeStream(testAssets.open("bench/gt_$id.png"))

            val t0 = System.currentTimeMillis()
            val graded = ImageEnhancer.enhance(lr, ImageEnhancer.PRESETS[0], false)
            val old = Bitmap.createScaledBitmap(graded, gt.width, gt.height, true)
            val oldMs = System.currentTimeMillis() - t0
            save(out, "old_$id.png", old)

            val t1 = System.currentTimeMillis()
            val res = ModelEnhancer.enhance(ctx, lr, 4, maxOutputSide = 4096)
            val modelMs = System.currentTimeMillis() - t1
            save(out, "model_$id.png", res.bitmap)

            rows.put(
                JSONObject()
                    .put("id", id)
                    .put("lr", "${lr.width}x${lr.height}")
                    .put("gt", "${gt.width}x${gt.height}")
                    .put("old_out", "${old.width}x${old.height}")
                    .put("old_ms", oldMs)
                    .put("model_out", "${res.bitmap.width}x${res.bitmap.height}")
                    .put("model_ms", modelMs)
                    .put("tiles", res.tiles)
                    .put("peak_kb", peakKb())
            )
        }
        // 12MP timing for the default light path: what the button actually costs on a big photo.
        val base = BitmapFactory.decodeStream(testAssets.open("bench/gt_1015.png"))
        val big = Bitmap.createScaledBitmap(base, 4000, 3000, true)
        LightRestorer.restore(big, 1f)
        val t2 = System.currentTimeMillis()
        val light = LightRestorer.restore(big, 1f)
        val lightMs = System.currentTimeMillis() - t2
        val timing = JSONObject()
            .put("kind", "light12mp")
            .put("input", "${big.width}x${big.height}")
            .put("ms", lightMs)
            .put("out", "${light.bitmap.width}x${light.bitmap.height}")
        rows.put(timing)
        Log.i("BENCH", timing.toString())
        Log.i("BENCH", rows.toString(2))

        File(out, "bench.json").writeText(rows.toString(2))
    }

    private fun peakKb(): Int = runCatching {
        File("/proc/self/status").readLines().first { it.startsWith("VmHWM") }
            .split(Regex("\\s+"))[1].toInt()
    }.getOrDefault(0)

    private fun save(dir: File, name: String, bmp: Bitmap) {
        FileOutputStream(File(dir, name)).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
