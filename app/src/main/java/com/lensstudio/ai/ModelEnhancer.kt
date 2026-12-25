package com.lensstudio.ai

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Real-ESRGAN general-x4v3 (SRVGGNetCompact, 1.21M parameters, BSD-3-Clause) running fully
 * on-device through TensorFlow Lite. Tiled 128x128 inference with an 8 px overlap so tiles join
 * without seams, 4x output. No network, no account, no quota.
 */
object ModelEnhancer {

    private const val MODEL_ASSET = "realesr_x4v3.tflite"
    private const val TILE = 128
    private const val PAD = 8
    private const val OUT_SCALE = 4
    private const val OUT_TILE = TILE * OUT_SCALE          // 512
    private const val CORE = (TILE - 2 * PAD) * OUT_SCALE  // 448
    private const val PLANE = OUT_TILE * OUT_TILE

    data class Result(val bitmap: Bitmap, val millis: Long, val tiles: Int)

    @Volatile
    private var engine: Interpreter? = null

    private fun interpreter(context: Context): Interpreter = synchronized(this) {
        engine ?: Interpreter(loadModel(context), Interpreter.Options().apply {
            setNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            setUseXNNPACK(true)
        }).also { engine = it }
    }

    fun describe(context: Context): String {
        val itp = interpreter(context)
        return "in=" + itp.getInputTensor(0).shape().joinToString("x") +
            " out=" + itp.getOutputTensor(0).shape().joinToString("x") +
            " threads=" + Runtime.getRuntime().availableProcessors()
    }

    private fun loadModel(context: Context): MappedByteBuffer {
        context.assets.openFd(MODEL_ASSET).use { afd ->
            FileInputStream(afd.fileDescriptor).use { fis ->
                return fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
            }
        }
    }

    /**
     * Upscales [src] by [targetScale], capped to [maxOutputPixels] so one pass stays in seconds.
     * The model result is blended with a clean bicubic base at [blend]: the model alone over-darkens
     * and invents edges, the blend keeps the recovered detail without that.
     */
    fun enhance(
        context: Context,
        src: Bitmap,
        targetScale: Int = 2,
        maxOutputPixels: Int = 2_000_000,
        blend: Float = 0.4f,
        onProgress: ((Float) -> Unit)? = null
    ): Result {
        val t0 = System.currentTimeMillis()
        val wantW = (src.width * targetScale).coerceAtLeast(1)
        val wantH = (src.height * targetScale).coerceAtLeast(1)
        val k = minOf(1f, kotlin.math.sqrt(maxOutputPixels.toFloat() / (wantW.toFloat() * wantH)))
        val outW = (wantW * k).toInt().coerceAtLeast(1)
        val outH = (wantH * k).toInt().coerceAtLeast(1)
        val work = Bitmap.createScaledBitmap(
            src,
            (outW / OUT_SCALE).coerceAtLeast(1),
            (outH / OUT_SCALE).coerceAtLeast(1),
            true
        )
        val w = work.width
        val h = work.height
        val itp = interpreter(context)

        val input = ByteBuffer.allocateDirect(TILE * TILE * 3 * 4).order(ByteOrder.nativeOrder())
        val output = ByteBuffer.allocateDirect(PLANE * 3 * 4).order(ByteOrder.nativeOrder())
        val srcPixels = IntArray(w * h)
        work.getPixels(srcPixels, 0, w, 0, 0, w, h)

        val full = Bitmap.createBitmap(w * OUT_SCALE, h * OUT_SCALE, Bitmap.Config.ARGB_8888)
        val step = TILE - 2 * PAD
        val tilesX = (w + step - 1) / step
        val tilesY = (h + step - 1) / step
        val total = tilesX * tilesY
        var done = 0

        for (ty in 0 until tilesY) {
            for (tx in 0 until tilesX) {
                input.rewind()
                for (py in 0 until TILE) {
                    val sy = (ty * step + py - PAD).coerceIn(0, h - 1)
                    val row = sy * w
                    for (px in 0 until TILE) {
                        val c = srcPixels[row + (tx * step + px - PAD).coerceIn(0, w - 1)]
                        input.putFloat(((c shr 16) and 0xFF) / 255f)
                        input.putFloat(((c shr 8) and 0xFF) / 255f)
                        input.putFloat((c and 0xFF) / 255f)
                    }
                }
                input.rewind()
                output.rewind()
                itp.run(input, output)
                output.rewind()

                val dstX = tx * step * OUT_SCALE
                val dstY = ty * step * OUT_SCALE
                val coreW = minOf(CORE, full.width - dstX)
                val coreH = minOf(CORE, full.height - dstY)
                val px = IntArray(coreW * coreH)
                for (y in 0 until coreH) {
                    val oy = y + PAD * OUT_SCALE
                    for (x in 0 until coreW) {
                        val i = oy * OUT_TILE + x + PAD * OUT_SCALE
                        val r = (output.getFloat(i) * 255f + 0.5f).toInt().coerceIn(0, 255)
                        val g = (output.getFloat(PLANE + i) * 255f + 0.5f).toInt().coerceIn(0, 255)
                        val b = (output.getFloat(2 * PLANE + i) * 255f + 0.5f).toInt().coerceIn(0, 255)
                        px[y * coreW + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                full.setPixels(px, 0, coreW, dstX, dstY, coreW, coreH)
                done++
                onProgress?.invoke(done.toFloat() / total)
            }
        }

        val model = if (full.width == outW && full.height == outH) full else
            Bitmap.createScaledBitmap(full, outW, outH, true)
        val result = if (blend >= 0.999f) model else mix(model, src, outW, outH, blend)
        return Result(result, System.currentTimeMillis() - t0, total)
    }

    /** Mixes the model result with a clean bicubic upscale of the same source. */
    private fun mix(model: Bitmap, src: Bitmap, outW: Int, outH: Int, amount: Float): Bitmap {
        val a = amount.coerceIn(0f, 1f)
        val base = Bitmap.createScaledBitmap(src, outW, outH, true)
        val mp = IntArray(outW * outH)
        val bp = IntArray(outW * outH)
        model.getPixels(mp, 0, outW, 0, 0, outW, outH)
        base.getPixels(bp, 0, outW, 0, 0, outW, outH)
        for (i in mp.indices) {
            val m = mp[i]
            val b = bp[i]
            val r = (((m shr 16) and 0xFF) * a + ((b shr 16) and 0xFF) * (1 - a)).toInt()
            val g = (((m shr 8) and 0xFF) * a + ((b shr 8) and 0xFF) * (1 - a)).toInt()
            val bl = ((m and 0xFF) * a + (b and 0xFF) * (1 - a)).toInt()
            mp[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        out.setPixels(mp, 0, outW, 0, 0, outW, outH)
        base.recycle()
        return out
    }
}
