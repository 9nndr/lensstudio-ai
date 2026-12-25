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
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var store: HistoryStore
    private lateinit var root: LinearLayout
    private lateinit var compareView: BeforeAfterView
    private lateinit var statusTv: TextView
    private lateinit var presetRow: LinearLayout

    private var originalBmp: Bitmap? = null
    private var enhancedBmp: Bitmap? = null
    private var activePresetIdx = 0
    private var activeParams = ImageEnhancer.PRESETS[0]
    private var modelBlend = 0.4f
    private var cameraStrength = 1.0f
    private var lightTask: LightRestorer.Task? = null
    private var cameraUri: Uri? = null
    private val pool = Executors.newSingleThreadExecutor()

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { loadFromUri(it) }
    }

    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { saved: Boolean ->
        if (saved) cameraUri?.let { loadFromUri(it) }
    }

    /** Full-resolution capture into a FileProvider URI; TakePicturePreview only returns a thumbnail. */
    private fun capturePhoto() {
        val dir = File(cacheDir, "captures").apply { mkdirs() }
        val file = File(dir, "capture_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        cameraUri = uri
        takePhoto.launch(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = HistoryStore(this).apply { load() }
        buildUi()
        val demo = ImageEnhancer.createDemoBitmap()
        originalBmp = demo
        compareView.beforeBitmap = demo
        runEnhance(activeParams, false)
    }

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(StudioTheme.BG)
            layoutDirection = if (StudioTheme.isArabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        window.statusBarColor = StudioTheme.BG
        window.navigationBarColor = StudioTheme.BG

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tv("LensStudio AI", 20f, StudioTheme.INK, true))
            addView(tv(StudioTheme.t("تحسين الصور بالذكاء الاصطناعي • مجاني وبلا حدود", "AI Photo Studio • Unlimited On-Device"), 11.5f, StudioTheme.MUTED))
        }
        header.addView(brand, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(pillBtn(StudioTheme.t("السجل", "History"), false) { showHistory() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(6) })
        header.addView(pillBtn("⚙", false) { showSettings() },
            LinearLayout.LayoutParams(dp(40), dp(36)))
        root.addView(header)

        // Interactive Before/After canvas
        compareView = BeforeAfterView(this)
        root.addView(compareView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(12) })

        // Status chip
        statusTv = tv(StudioTheme.t("اسحب الخط للمقارنة قبل وبعد", "Drag divider to compare Before / After"), 12f, StudioTheme.MUTED).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(2), 0, dp(10))
        }
        root.addView(statusTv)

        // Scene presets strip (matching lensai.pro hero tabs)
        val pScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        renderPresets()
        pScroll.addView(presetRow)
        root.addView(pScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })

        // Primary action row: Pick Photo / Camera / Fine-Tune
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(pillBtn(StudioTheme.t("اختر صورة", "Gallery"), false) { pickImage.launch("image/*") },
            LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) })
        actionRow.addView(pillBtn(StudioTheme.t("كاميرا", "Camera"), false) { capturePhoto() },
            LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) })
        actionRow.addView(pillBtn(StudioTheme.t("ضبط يدوي", "Tune"), false) { showTuneSheet() },
            LinearLayout.LayoutParams(0, dp(46), 1f))
        root.addView(actionRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        // Main lime-accent CTA row: Enhance 2x / Save & Share
        val ctaRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ctaRow.addView(pillBtn(StudioTheme.t("تحسين + 2x", "Enhance 2x"), true) { runEnhance(activeParams, true) },
            LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(6) })
        ctaRow.addView(pillBtn(StudioTheme.t("حفظ / مشاركة", "Save / Share"), true) { showExportSheet() },
            LinearLayout.LayoutParams(0, dp(50), 1f))
        root.addView(ctaRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setContentView(root)
    }

    private fun renderPresets() {
        presetRow.removeAllViews()
        ImageEnhancer.PRESETS.forEachIndexed { idx, p ->
            val selected = idx == activePresetIdx
            val chip = tv(if (StudioTheme.isArabic) p.nameAr else p.nameEn, 12.5f, if (selected) StudioTheme.ON_ACCENT else StudioTheme.INK, selected).apply {
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    setColor(if (selected) StudioTheme.ACCENT else StudioTheme.PANEL)
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), if (selected) StudioTheme.ACCENT else StudioTheme.LINE)
                }
                setOnClickListener {
                    activePresetIdx = idx
                    activeParams = p
                    renderPresets()
                    runEnhance(p, false)
                }
            }
            presetRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(7) })
        }
    }

    private fun loadFromUri(uri: Uri) {
        statusTv.text = StudioTheme.t("جاري تحميل الصورة…", "Loading image…")
        pool.execute {
            runCatching {
                contentResolver.openInputStream(uri)?.use {
                    val decoded = decodeSampled(uri) ?: return@execute
                    val scaled = scaleWorking(decoded)
                    originalBmp = scaled
                    runOnUiThread {
                        compareView.beforeBitmap = scaled
                        runEnhance(activeParams, false)
                    }
                }
            }.onFailure {
                runOnUiThread { statusTv.text = StudioTheme.t("تعذر فتح الصورة", "Failed to load image") }
            }
        }
    }

    private fun scaleWorking(bmp: Bitmap): Bitmap = bmp

    /** Decodes at a sample size that keeps the working bitmap inside the app's memory budget. */
    private fun decodeSampled(uri: Uri, maxPixels: Int = LightRestorer.MAX_PIXELS): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = LightRestorer.sampleSizeFor(bounds.outWidth, bounds.outHeight, maxPixels)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun runEnhance(p: EnhanceParams, upscale2x: Boolean) {
        val src = originalBmp ?: return
        statusTv.text = StudioTheme.t("جاري التحسين…", "Enhancing…")
        val started = System.currentTimeMillis()
        pool.execute {
            if (!upscale2x) {
                val task = LightRestorer.Task()
                lightTask = task
                runOnUiThread {
                    statusTv.text = StudioTheme.t("جاري المعالجة… 0%", "Processing… 0%")
                    statusTv.setOnClickListener { task.cancelled = true }
                }
                val light = LightRestorer.restore(src, cameraStrength, task) { f ->
                    runOnUiThread {
                        statusTv.text = StudioTheme.t(
                            "جاري المعالجة… ${(f * 100).toInt()}% • اضغط للإلغاء",
                            "Processing… ${(f * 100).toInt()}% • tap to cancel"
                        )
                    }
                }
                runOnUiThread {
                    statusTv.setOnClickListener(null)
                    if (light == null) {
                        statusTv.text = StudioTheme.t("تم الإلغاء", "Cancelled")
                    } else {
                        enhancedBmp = light.bitmap
                        compareView.afterBitmap = light.bitmap
                        statusTv.text = StudioTheme.t(
                            "تم (${light.bitmap.width}×${light.bitmap.height} • ${light.millis}ms)",
                            "Done (${light.bitmap.width}×${light.bitmap.height} • ${light.millis}ms)"
                        )
                    }
                }
                return@execute
            }

            // Optional 2x pass: the model on a capped output, blended with a clean base.
            val res = runCatching {
                ModelEnhancer.enhance(this, src, 2, 2_000_000, modelBlend) { f ->
                    val elapsed = System.currentTimeMillis() - started
                    val eta = if (f > 0.03f) (elapsed / f * (1f - f)).toLong() / 1000 else 0L
                    runOnUiThread {
                        statusTv.text = StudioTheme.t(
                            "جاري التحسين… ${(f * 100).toInt()}% • متبقي ~${eta}ث",
                            "Enhancing… ${(f * 100).toInt()}% • ~${eta}s left"
                        )
                    }
                }
            }
            runOnUiThread {
                res.onSuccess { r ->
                    enhancedBmp = r.bitmap
                    compareView.afterBitmap = r.bitmap
                    statusTv.text = StudioTheme.t(
                        "تحسين ×2 (${r.bitmap.width}×${r.bitmap.height} • ${r.millis}ms)",
                        "2x enhance (${r.bitmap.width}×${r.bitmap.height} • ${r.millis}ms)"
                    )
                }.onFailure {
                    statusTv.text = StudioTheme.t("تعذر تشغيل المحرك", "Model failed")
                }
            }
        }
    }

    private fun newSheet(): Pair<BottomSheetDialog, LinearLayout> {
        val d = BottomSheetDialog(this)
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = if (StudioTheme.isArabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            setPadding(dp(18), dp(14), dp(18), dp(22))
            background = GradientDrawable().apply {
                setColor(StudioTheme.PANEL)
                cornerRadii = floatArrayOf(dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), 0f, 0f, 0f, 0f)
            }
        }
        d.setContentView(l)
        return d to l
    }

    private fun showTuneSheet() {
        val (d, l) = newSheet()
        l.addView(tv(StudioTheme.t("الضبط اليدوي الدقيق", "Fine-Tune Controls"), 18f, StudioTheme.INK, true).apply { setPadding(0, 0, 0, dp(12)) })

        var exp = activeParams.exposure
        var con = activeParams.contrast
        var vib = activeParams.vibrance
        var wrm = activeParams.warmth
        var den = activeParams.denoise
        var shp = activeParams.sharpen

        fun addSlider(labelTxt: String, min: Float, max: Float, current: Float, onChange: (Float) -> Unit) {
            l.addView(tv(labelTxt, 12.5f, StudioTheme.MUTED).apply { setPadding(0, dp(4), 0, dp(2)) })
            val sb = SeekBar(this).apply {
                this.max = 100
                progress = (((current - min) / (max - min)) * 100f).toInt().coerceIn(0, 100)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                        if (fromUser) onChange(min + (v / 100f) * (max - min))
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            l.addView(sb)
        }

        addSlider(StudioTheme.t("السطوع / التعريض", "Exposure"), 0.7f, 1.4f, exp) { exp = it }
        addSlider(StudioTheme.t("التباين", "Contrast"), 0.8f, 1.6f, con) { con = it }
        addSlider(StudioTheme.t("حيوية الألوان", "Vibrance"), -0.4f, 0.8f, vib) { vib = it }
        addSlider(StudioTheme.t("الدفء", "Warmth"), -0.25f, 0.25f, wrm) { wrm = it }
        addSlider(StudioTheme.t("إزالة الضوضاء (Denoise)", "Denoise"), 0f, 1f, den) { den = it }
        addSlider(StudioTheme.t("الحدة والتفاصيل (Sharpen)", "Sharpen"), 0f, 1.5f, shp) { shp = it }

        var blend = cameraStrength
        addSlider(StudioTheme.t("قوة المعالجة", "Processing strength"), 0f, 1f, cameraStrength) { blend = it }

        l.addView(pillBtn(StudioTheme.t("تطبيق التعديلات", "Apply"), true) {
            activeParams = activeParams.copy(exposure = exp, contrast = con, vibrance = vib, warmth = wrm, denoise = den, sharpen = shp)
            cameraStrength = blend
            d.dismiss()
            runEnhance(activeParams, false)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(14) })
        d.show()
    }

    private fun showExportSheet() {
        val bmp = enhancedBmp ?: return
        val (d, l) = newSheet()
        l.addView(tv(StudioTheme.t("حفظ ومشاركة الصورة", "Export & Share"), 18f, StudioTheme.INK, true).apply { setPadding(0, 0, 0, dp(10)) })
        l.addView(tv("${bmp.width} × ${bmp.height} px", 12.5f, StudioTheme.MUTED).apply { setPadding(0, 0, 0, dp(14)) })

        l.addView(pillBtn(StudioTheme.t("حفظ JPEG (جودة 95%)", "Save JPEG (95%)"), true) {
            val uri = saveToGallery(bmp, false, 95)
            if (uri != null) Toast.makeText(this, StudioTheme.t("تم الحفظ في المعرض", "Saved to Gallery"), Toast.LENGTH_SHORT).show()
            d.dismiss()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(8) })

        l.addView(pillBtn(StudioTheme.t("حفظ PNG (بلا فقدان)", "Save PNG (Lossless)"), false) {
            val uri = saveToGallery(bmp, true, 100)
            if (uri != null) Toast.makeText(this, StudioTheme.t("تم الحفظ PNG", "Saved PNG"), Toast.LENGTH_SHORT).show()
            d.dismiss()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { bottomMargin = dp(8) })

        l.addView(pillBtn(StudioTheme.t("مشاركة الصورة", "Share"), false) {
            val uri = saveToGallery(bmp, false, 92)
            if (uri != null) {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, "LensStudio AI"))
            }
            d.dismiss()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
        d.show()
    }

    private fun saveToGallery(bmp: Bitmap, png: Boolean, quality: Int): Uri? = runCatching {
        val ext = if (png) "png" else "jpg"
        val mime = if (png) "image/png" else "image/jpeg"
        val name = "LensStudio_${System.currentTimeMillis()}.$ext"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LensStudio")
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        contentResolver.openOutputStream(uri)?.use { out ->
            bmp.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, quality, out)
        }
        store.add(name, if (StudioTheme.isArabic) activeParams.nameAr else activeParams.nameEn, bmp.width > (originalBmp?.width ?: 0))
        uri
    }.getOrNull()

    private fun showHistory() {
        val (d, l) = newSheet()
        l.addView(tv(StudioTheme.t("سجل الصور المحسّنة (${store.items.size})", "History (${store.items.size})"), 18f, StudioTheme.INK, true).apply { setPadding(0, 0, 0, dp(10)) })
        val fmt = SimpleDateFormat("HH:mm · d MMM", Locale.getDefault())
        if (store.items.isEmpty()) {
            l.addView(tv(StudioTheme.t("لا توجد صور محفوظة بعد", "No enhanced images saved yet"), 13f, StudioTheme.MUTED).apply { setPadding(0, dp(20), 0, dp(20)) })
        } else {
            store.items.take(20).forEach { it ->
                l.addView(tv("${it.path}  •  ${it.preset}\n${fmt.format(Date(it.time))}", 12.5f, StudioTheme.INK).apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = card(StudioTheme.PANEL_LIGHT, StudioTheme.LINE)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
            }
            l.addView(pillBtn(StudioTheme.t("مسح السجل", "Clear History"), false) { store.clear(); d.dismiss() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(8) })
        }
        d.show()
    }

    private fun showSettings() {
        val (d, l) = newSheet()
        l.addView(tv(StudioTheme.t("الإعدادات", "Settings"), 18f, StudioTheme.INK, true).apply { setPadding(0, 0, 0, dp(12)) })
        l.addView(pillBtn(StudioTheme.t("تبديل اللغة إلى English", "Switch to العربية (RTL)"), false) {
            StudioTheme.isArabic = !StudioTheme.isArabic
            store.savePrefs()
            d.dismiss()
            buildUi()
            compareView.beforeBitmap = originalBmp
            compareView.afterBitmap = enhancedBmp
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { bottomMargin = dp(10) })

        val apiUrl = EditText(this).apply {
            hint = StudioTheme.t("رابط API مخصّص (اختياري)", "Optional Custom AI API URL")
            setText(store.customApiUrl); setTextColor(StudioTheme.INK); setHintTextColor(StudioTheme.MUTED)
            setPadding(dp(12), dp(10), dp(12), dp(10)); background = card(StudioTheme.PANEL_LIGHT, StudioTheme.LINE)
        }
        l.addView(apiUrl, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        l.addView(pillBtn(StudioTheme.t("حفظ", "Save"), true) {
            store.customApiUrl = apiUrl.text.toString().trim()
            store.savePrefs()
            Toast.makeText(this, StudioTheme.t("تم الحفظ", "Saved"), Toast.LENGTH_SHORT).show()
            d.dismiss()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
        d.show()
    }

    private fun pillBtn(text: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        setTextColor(if (primary) StudioTheme.ON_ACCENT else StudioTheme.INK)
        setPadding(dp(12), 0, dp(12), 0)
        background = GradientDrawable().apply {
            setColor(if (primary) StudioTheme.ACCENT else StudioTheme.PANEL)
            cornerRadius = dp(14).toFloat()
            if (!primary) setStroke(dp(1), StudioTheme.LINE)
        }
        setOnClickListener { onClick() }
    }

    private fun card(fill: Int, stroke: Int) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(12).toFloat(); setStroke(dp(1), stroke)
    }

    private fun tv(text: String, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = sizeSp; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
