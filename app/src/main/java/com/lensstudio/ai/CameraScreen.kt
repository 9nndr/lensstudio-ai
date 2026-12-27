package com.lensstudio.ai

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * The in-app camera: a live preview with one shutter, a photo/video switch and a front/back lens
 * switch. Back camera is the default, the active lens is always written on the switch, and the
 * controls sit in one row in the same visual language as the rest of the app: dark pills, one lime
 * accent, Arabic labels, no emoji.
 */
class CameraScreen(
    private val activity: AppCompatActivity,
    private val onPhoto: (Uri) -> Unit,
    private val onVideoSaved: (Uri) -> Unit,
    private val onClose: () -> Unit
) {
    private lateinit var previewView: PreviewView
    private lateinit var lensPill: TextView
    private lateinit var modePill: TextView
    private lateinit var shutter: TextView
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var useFront = false
    private var videoMode = false
    private var provider: ProcessCameraProvider? = null

    private val requestPermission = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) bind() else {
            Toast.makeText(activity, StudioTheme.t("محتاج إذن الكاميرا", "Camera permission needed"), Toast.LENGTH_SHORT).show()
            onClose()
        }
    }

    fun view(): View {
        val root = FrameLayout(activity).apply { setBackgroundColor(StudioTheme.BG) }

        previewView = PreviewView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        root.addView(previewView)

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(18), dp(18), dp(22))
        }
        root.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(pill(StudioTheme.t("رجوع", "Back")) { onClose() })
        top.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        lensPill = pill(lensLabel()) { toggleLens() }.apply { contentDescription = "lens" }
        top.addView(lensPill)
        column.addView(top)

        column.addView(View(activity), LinearLayout.LayoutParams(1, 0, 1f))

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        modePill = pill(StudioTheme.t("فيديو", "Video")) { toggleMode() }.apply { contentDescription = "mode" }
        row.addView(modePill, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(10) })

        shutter = TextView(activity).apply {
            text = StudioTheme.t("التقط", "Shoot")
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(StudioTheme.BG)
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(StudioTheme.ACCENT)
            }
            contentDescription = "shutter"
            setOnClickListener { if (videoMode) toggleRecording() else shootPhoto() }
        }
        row.addView(shutter, LinearLayout.LayoutParams(0, dp(56), 1.6f))
        column.addView(row)

        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermission.launch(Manifest.permission.CAMERA)
        } else {
            bind()
        }
        return root
    }

    private fun lensLabel(): String =
        if (useFront) StudioTheme.t("أمامية", "Front") else StudioTheme.t("خلفية", "Back")

    private fun pill(label: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = label
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(StudioTheme.INK)
        background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(StudioTheme.PANEL)
        }
        setPadding(dp(16), 0, dp(16), 0)
        minHeight = dp(40)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
        setOnClickListener { onClick() }
    }

    private fun bind() {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            val p = future.get()
            provider = p
            val selector = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            if (!p.hasCamera(selector)) {
                if (useFront) {
                    useFront = false
                    bind()
                } else {
                    Toast.makeText(activity, StudioTheme.t("مفيش كاميرا متاحة", "No camera available"), Toast.LENGTH_SHORT).show()
                    onClose()
                }
                return@addListener
            }
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(Quality.HD, FallbackStrategy.higherQualityOrLowerThan(Quality.SD))
                )
                .build()
            val video = VideoCapture.withOutput(recorder)
            try {
                p.unbindAll()
                p.bindToLifecycle(activity, selector, preview, capture, video)
                imageCapture = capture
                videoCapture = video
            } catch (t: Throwable) {
                Toast.makeText(activity, StudioTheme.t("تعذر تشغيل الكاميرا", "Could not start the camera"), Toast.LENGTH_SHORT).show()
                onClose()
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    /** Front/back switch: rebinds the same use cases on the other lens and relabels itself. */
    private fun toggleLens() {
        if (recording != null) return
        useFront = !useFront
        lensPill.text = lensLabel()
        bind()
    }

    private fun toggleMode() {
        if (recording != null) return
        videoMode = !videoMode
        modePill.text = if (videoMode) StudioTheme.t("صورة", "Photo") else StudioTheme.t("فيديو", "Video")
        shutter.text = if (videoMode) StudioTheme.t("سجّل", "Record") else StudioTheme.t("التقط", "Shoot")
    }

    private fun shootPhoto() {
        val capture = imageCapture ?: return
        val dir = File(activity.cacheDir, "captures").apply { mkdirs() }
        val file = File(dir, "capture_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(options, ContextCompat.getMainExecutor(activity),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    val uri = androidx.core.content.FileProvider.getUriForFile(
                        activity, "${activity.packageName}.fileprovider", file
                    )
                    onPhoto(uri)
                }

                override fun onError(exception: ImageCaptureException) {
                    Toast.makeText(activity, StudioTheme.t("تعذر التصوير", "Could not take the photo"), Toast.LENGTH_SHORT).show()
                }
            })
    }

    private fun toggleRecording() {
        val active = recording
        if (active != null) {
            active.stop()
            recording = null
            shutter.text = StudioTheme.t("سجّل", "Record")
            return
        }
        val capture = videoCapture ?: return
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestAudio.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val name = "LensStudio_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/LensStudio")
            }
        }
        val output = MediaStoreOutputOptions.Builder(activity.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values)
            .build()
        recording = capture.output
            .prepareRecording(activity, output)
            .withAudioEnabled()
            .start(ContextCompat.getMainExecutor(activity)) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    recording = null
                    shutter.text = StudioTheme.t("سجّل", "Record")
                    val uri = event.outputResults.outputUri
                    if (event.hasError()) {
                        Toast.makeText(activity, StudioTheme.t("تعذر حفظ الفيديو", "Could not save the video"), Toast.LENGTH_SHORT).show()
                    } else {
                        onVideoSaved(uri)
                    }
                }
            }
        shutter.text = StudioTheme.t("إيقاف", "Stop")
    }

    private val requestAudio = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) toggleRecording()
        else Toast.makeText(activity, StudioTheme.t("الفيديو من غير صوت", "Recording without sound"), Toast.LENGTH_SHORT).show()
    }

    fun release() {
        runCatching { recording?.stop() }
        recording = null
        runCatching { provider?.unbindAll() }
        provider = null
        imageCapture = null
        videoCapture = null
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
}
