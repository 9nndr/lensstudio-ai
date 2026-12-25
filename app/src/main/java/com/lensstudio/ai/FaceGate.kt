package com.lensstudio.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.util.concurrent.TimeUnit

/**
 * Offline face detection, used only to decide whether the portrait path may run.
 *
 * The bundled ML Kit model runs on the device with no network and no account. Detection runs on a
 * downscaled copy and the largest face is returned in the coordinates of the full-size bitmap, so
 * the engine can confine skin smoothing and eye sharpening to an actual face. If nothing is found,
 * or the detector fails or times out, this returns null and the photo takes the landscape path.
 */
object FaceGate {

    private const val DETECT_WIDTH = 640
    private const val TIMEOUT_MS = 4_000L

    fun detect(context: Context, bmp: Bitmap): RectF? {
        return try {
            val scale = (DETECT_WIDTH.toFloat() / bmp.width).coerceAtMost(1f)
            val small = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else bmp
            val options = FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setMinFaceSize(0.05f)
                .build()
            val detector = FaceDetection.getClient(options)
            val faces = try {
                Tasks.await(detector.process(InputImage.fromBitmap(small, 0)), TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } finally {
                runCatching { detector.close() }
                if (small !== bmp) small.recycle()
            }
            val face = faces.maxByOrNull { it.boundingBox.width().toLong() * it.boundingBox.height() } ?: return null
            val box = face.boundingBox
            val inv = if (scale < 1f) 1f / scale else 1f
            RectF(
                (box.left * inv).coerceAtLeast(0f),
                (box.top * inv).coerceAtLeast(0f),
                (box.right * inv).coerceAtMost(bmp.width.toFloat()),
                (box.bottom * inv).coerceAtMost(bmp.height.toFloat())
            )
        } catch (t: Throwable) {
            null
        }
    }
}
