package com.lensstudio.ai

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.Executors

/**
 * Two screens and one job: pick a photo, watch it get processed, compare, save.
 * Black base, a single accent, one primary action per screen.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var store: HistoryStore
    private lateinit var compareView: BeforeAfterView
    private lateinit var statusTv: TextView
    private lateinit var root: LinearLayout

    private var originalBmp: Bitmap? = null
    private var enhancedBmp: Bitmap? = null
    private var cameraUri: Uri? = null
    private var lastMillis: Long = 0
    private var strength = 1.0f
    private var engine = LightRestorer.Engine.AUTO
    private val pool = Executors.newSingleThreadExecutor()

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { loadAndEnhance(it) }
    }

    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { saved: Boolean ->
        if (saved) cameraUri?.let { loadAndEnhance(it) }
    }

    override fun onDestroy() {
        cameraScreen?.release()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = HistoryStore(this).apply { load() }
        strength = getSharedPreferences("lensstudio_prefs", MODE_PRIVATE).getFloat("strength_v3", 1.0f)
        engine = LightRestorer.Engine.of(
            getSharedPreferences("lensstudio_prefs", MODE_PRIVATE).getString("engine_v2", "auto")
        )
        window.statusBarColor = StudioTheme.BG
        window.navigationBarColor = StudioTheme.BG
        // Deterministic path for the emulator check: process a bundled photo through the real
        // decode -> engine -> result flow. Invisible unless the extra is passed.
        val demo = intent?.getBooleanExtra("demo_photo", false) == true ||
            intent?.getStringExtra("demo_photo") == "true"
        val demoBmp = if (demo) loadAsset("demo_before.jpg") else null
        if (demoBmp != null) {
            originalBmp = demoBmp
            rerunWithEngine(demoBmp)
        } else {
            showHome()
        }
    }

    // ---------------------------------------------------------------- screens

    private fun newRoot(): LinearLayout {
        cameraScreen?.release()
        cameraScreen = null
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(StudioTheme.BG)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(22), dp(18), dp(22), dp(22))
        }
        setContentView(l)
        root = l
        return l
    }

    private fun showHome() {
        val l = newRoot()

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(textPill(StudioTheme.t("الإعدادات", "Settings")) { showSettings() })
        top.addView(textPill(StudioTheme.t("السجل", "Recent")) { showHistory() })
        val spacer = View(this)
        top.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(tv("LensStudio", 15f, StudioTheme.MUTED, true))
        l.addView(top)

        val gap = View(this)
        l.addView(gap, LinearLayout.LayoutParams(1, 0, 0.7f))

        l.addView(tv(StudioTheme.t("لحظتك، أفضل", "Your moment, just better"), 34f, StudioTheme.INK, true))
        l.addView(tv(StudioTheme.t("تحسين على الجهاز، بدون إنترنت وبدون حدود", "On-device, offline, unlimited"), 14f, StudioTheme.MUTED)
            .apply { setPadding(0, dp(10), 0, 0) })

        val gap2 = View(this)
        l.addView(gap2, LinearLayout.LayoutParams(1, 0, 0.5f))

        val hero = BeforeAfterView(this).apply {
            val before = loadAsset("demo_before.jpg")
            val after = loadAsset("demo_after.jpg")
            if (before != null && after != null) {
                beforeBitmap = before
                afterBitmap = after
            } else {
                val demo = ImageEnhancer.createDemoBitmap(720, 520)
                beforeBitmap = demo
                afterBitmap = demo
            }
            split = 0.45f
        }
        // a fixed share of the screen, so a short phone cannot push the primary action off-screen
        val heroHeight = (resources.displayMetrics.heightPixels * 0.34f).toInt().coerceIn(dp(180), dp(420))
        l.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroHeight).apply {
            topMargin = dp(14); bottomMargin = dp(16)
        })

        l.addView(engineRow())
        l.addView(primary(StudioTheme.t("اختر صورة", "Choose a photo")) { pickImage.launch("image/*") },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply { topMargin = dp(10) })
        l.addView(secondary(StudioTheme.t("التقط صورة", "Take a photo")) { capturePhoto() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(10) })
    }

    /** The engine picker: a visible choice in Arabic, with each engine's trade-off in one line. */
    private fun engineRow(): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val prefs = getSharedPreferences("lensstudio_prefs", MODE_PRIVATE)
        for (e in LightRestorer.Engine.entries) {
            val selected = e == engine
            val chip = TextView(this).apply {
                text = StudioTheme.t(e.labelAr, e.labelEn)
                textSize = 14f
                gravity = Gravity.CENTER
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) StudioTheme.BG else StudioTheme.INK)
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(if (selected) StudioTheme.ACCENT else StudioTheme.PANEL)
                }
                setOnClickListener {
                    if (engine != e) {
                        engine = e
                        prefs.edit().putString("engine_v2", e.id).apply()
                        val src = originalBmp
                        if (src != null) rerunWithEngine(src) else showHome()
                    }
                }
            }
            row.addView(chip, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        }
        return row
    }

    /** Switch engine on a photo already open: no re-import, the same source is rendered again. */
    private fun rerunWithEngine(src: Bitmap) {
        showProcessing(0, 2)
        val started = System.currentTimeMillis()
        pool.execute {
            val task = LightRestorer.Task()
            lightTask = task
            val face = if (engine == LightRestorer.Engine.AUTO) FaceGate.detect(this, src) else null
            val res = LightRestorer.restore(src, strength, engine, task, face = face) { f ->
                val elapsed = System.currentTimeMillis() - started
                val eta = if (f > 0.05f) ((elapsed / f) * (1 - f) / 1000).toLong() else 0L
                runOnUiThread { showProcessing((f * 100).toInt().coerceIn(0, 99), eta) }
            }
            lastMillis = System.currentTimeMillis() - started
            runOnUiThread {
                if (res == null) showHome() else { enhancedBmp = res.bitmap; showResult() }
            }
        }
    }

    private fun showProcessing(percent: Int, etaSeconds: Long) {
        val l = newRoot()
        val wrap = FrameLayout(this)
        l.addView(wrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(StudioTheme.PANEL)
                cornerRadius = dp(24).toFloat()
            }
            setPadding(dp(28), dp(28), dp(28), dp(28))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        card.addView(tv(StudioTheme.t("المحرك يعمل… $percent%", "Enhancing… $percent%"), 20f, StudioTheme.INK, true))
        card.addView(tv(
            StudioTheme.t("متبقٍ حوالي ${etaSeconds}ث • اضغط للإلغاء", "about ${etaSeconds}s left • tap to cancel"),
            13f, StudioTheme.MUTED
        ).apply { setPadding(0, dp(10), 0, 0) })
        card.setOnClickListener { lightTask?.cancelled = true }

        wrap.addView(card, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
    }

    private fun showResult() {
        val bmp = enhancedBmp ?: return
        val l = newRoot()

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(tv(StudioTheme.t("النتيجة", "Result"), 16f, StudioTheme.MUTED, true))
        val sp = View(this)
        top.addView(sp, LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(textPill(StudioTheme.t("رجوع", "Back")) { showHome() })
        l.addView(top)

        l.addView(tv(StudioTheme.t("النتيجة", "Result"), 24f, StudioTheme.INK, true)
            .apply { setPadding(0, dp(10), 0, dp(10)) })
        l.addView(engineRow().apply { setPadding(0, 0, 0, dp(10)) })

        compareView = BeforeAfterView(this).apply {
            beforeBitmap = originalBmp
            afterBitmap = bmp
            split = 0.5f
        }
        l.addView(compareView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            bottomMargin = dp(12)
        })

        statusTv = tv(
            StudioTheme.t(
                "اسحب للمقارنة • تم في ${String.format(java.util.Locale.US, "%.1f", lastMillis / 1000f)} ث • ${bmp.width}×${bmp.height}",
                "Drag to compare • ${String.format(java.util.Locale.US, "%.1f", lastMillis / 1000f)}s • ${bmp.width}×${bmp.height}"
            ),
            12.5f, StudioTheme.MUTED
        ).apply { gravity = Gravity.CENTER }
        l.addView(statusTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(14) })

        l.addView(primary(StudioTheme.t("حفظ في المعرض", "Save to gallery")) { saveAndConfirm(bmp) })
        l.addView(secondary(StudioTheme.t("مشاركة", "Share")) { share(bmp) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(10) })
        l.addView(secondary(StudioTheme.t("صورة جديدة", "New photo")) { showHome() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(10) })
    }

    // ---------------------------------------------------------------- actions

    /** A real before/after pair shipped in assets, so the first screen shows the actual gain. */
    private fun loadAsset(name: String): Bitmap? =
        runCatching { assets.open(name).use { BitmapFactory.decodeStream(it) } }.getOrNull()

    /** Opens the in-app camera: live preview, one shutter, a photo/video switch and a lens switch. */
    private fun capturePhoto() {
        cameraScreen?.release()
        val screen = CameraScreen(
            this,
            onPhoto = { uri ->
                cameraScreen?.release()
                cameraScreen = null
                loadAndEnhance(uri)
            },
            onVideoSaved = { uri ->
                toast(StudioTheme.t("الفيديو اتحفظ في المعرض", "Video saved to the gallery"))
            },
            onClose = { showHome() }
        )
        cameraScreen = screen
        setContentView(screen.view())
    }

    private fun loadAndEnhance(uri: Uri) {
        showProcessing(0, 2)
        val started = System.currentTimeMillis()
        pool.execute {
            val decoded = runCatching { decodeSampled(uri) }.getOrNull()
            if (decoded == null) {
                runOnUiThread {
                    toast(StudioTheme.t("تعذر فتح الصورة", "Could not open the image"))
                    showHome()
                }
                return@execute
            }
            originalBmp = decoded
            runOnUiThread { showProcessing(5, 2) }

            val task = LightRestorer.Task()
            lightTask = task
            val face = if (engine == LightRestorer.Engine.AUTO) FaceGate.detect(this, decoded) else null
            val res = LightRestorer.restore(decoded, strength, engine, task, face = face) { f ->
                val elapsed = System.currentTimeMillis() - started
                val eta = if (f > 0.05f) ((elapsed / f) * (1 - f) / 1000).toLong() else 0L
                runOnUiThread { showProcessing((f * 100).toInt().coerceIn(0, 99), eta) }
            }
            lastMillis = System.currentTimeMillis() - started
            runOnUiThread {
                if (res == null) {
                    toast(StudioTheme.t("تم الإلغاء", "Cancelled"))
                    showHome()
                } else {
                    enhancedBmp = res.bitmap
                    showResult()
                }
            }
        }
    }

    private var lightTask: LightRestorer.Task? = null
    private var cameraScreen: CameraScreen? = null

    private fun decodeSampled(uri: Uri, maxPixels: Int = LightRestorer.MAX_PIXELS): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = LightRestorer.sampleSizeFor(bounds.outWidth, bounds.outHeight, maxPixels)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun saveAndConfirm(bmp: Bitmap) {
        val uri = saveToGallery(bmp)
        if (uri != null) {
            toast(StudioTheme.t("تم الحفظ في المعرض", "Saved to gallery"))
            statusTv.text = StudioTheme.t("تم الحفظ في المعرض ✓", "Saved to gallery ✓")
        } else {
            toast(StudioTheme.t("تعذر الحفظ", "Could not save"))
        }
    }

    private fun saveToGallery(bmp: Bitmap): Uri? = runCatching {
        val name = "LensStudio_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LensStudio")
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        contentResolver.openOutputStream(uri)?.use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }
        store.add(name, "camera", bmp.width > (originalBmp?.width ?: 0))
        uri
    }.getOrNull()

    private fun share(bmp: Bitmap) {
        val uri = saveToGallery(bmp) ?: return
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, "LensStudio"))
    }

    private fun showHistory() {
        val items = store.items.take(20)
        val l = newRoot()
        l.addView(tv(StudioTheme.t("آخر الصور", "Recent"), 26f, StudioTheme.INK, true))
        if (items.isEmpty()) {
            l.addView(tv(StudioTheme.t("لا توجد صور بعد", "Nothing yet"), 14f, StudioTheme.MUTED)
                .apply { setPadding(0, dp(16), 0, 0) })
        } else {
            items.forEach {
                l.addView(tv(it.path, 13f, StudioTheme.INK).apply { setPadding(0, dp(12), 0, dp(12)) })
            }
        }
        l.addView(primary(StudioTheme.t("رجوع", "Back")) { showHome() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply { topMargin = dp(20) })
    }

    private fun showSettings() {
        val l = newRoot()
        l.addView(tv(StudioTheme.t("الإعدادات", "Settings"), 26f, StudioTheme.INK, true))
        val label = tv(
            StudioTheme.t("قوة المعالجة: ${(strength * 100).toInt()}%", "Processing strength: ${(strength * 100).toInt()}%"),
            14f, StudioTheme.MUTED
        ).apply { setPadding(0, dp(16), 0, dp(8)) }
        l.addView(label)
        val bar = SeekBar(this).apply {
            max = 100
            progress = (strength * 100).toInt()
            setPadding(0, dp(4), 0, dp(4))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    val v = (value.coerceIn(0, 100)) / 100f
                    strength = v
                    label.text = StudioTheme.t("قوة المعالجة: ${value}%", "Processing strength: ${value}%")
                    if (fromUser) getSharedPreferences("lensstudio_prefs", MODE_PRIVATE)
                        .edit().putFloat("strength_v3", v).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        l.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        l.addView(tv(StudioTheme.t("الافتراضي 100%، وتقدر تخففها لـ 75%", "Default 100%, and you can ease it back to 75%"), 12f, StudioTheme.MUTED)
            .apply { setPadding(0, 0, 0, dp(14)) })
        l.addView(secondary(StudioTheme.t("رجوع", "Back")) { showHome() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(18) })
    }

    private fun setStrength(v: Float) {
        strength = v
        getSharedPreferences("lensstudio_prefs", MODE_PRIVATE).edit().putFloat("strength", v).apply()
        showSettings()
    }

    // ---------------------------------------------------------------- widgets

    private fun primary(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(StudioTheme.ON_ACCENT)
        background = GradientDrawable().apply { setColor(StudioTheme.ACCENT); cornerRadius = dp(28).toFloat() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58))
        setOnClickListener { onClick() }
    }

    private fun secondary(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(StudioTheme.INK)
        background = GradientDrawable().apply {
            setColor(StudioTheme.PANEL)
            cornerRadius = dp(25).toFloat()
            setStroke(dp(1), StudioTheme.LINE)
        }
        setOnClickListener { onClick() }
    }

    private fun textPill(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTextColor(StudioTheme.MUTED)
        background = GradientDrawable().apply { setColor(StudioTheme.PANEL); cornerRadius = dp(18).toFloat() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply {
            marginEnd = dp(8)
            setPadding(dp(14), 0, dp(14), 0)
        }
        setOnClickListener { onClick() }
    }

    private fun tv(text: String, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
