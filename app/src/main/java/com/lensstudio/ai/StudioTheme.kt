package com.lensstudio.ai

import android.graphics.Color

/**
 * Exact dark-studio color system measured from https://lensai.pro/static/css/site.css
 */
object StudioTheme {
    val BG = Color.parseColor("#101110")
    val PANEL = Color.parseColor("#191b18")
    val PANEL_LIGHT = Color.parseColor("#20231e")
    val LINE = Color.parseColor("#30332c")
    val INK = Color.parseColor("#f2f3ed")
    val MUTED = Color.parseColor("#959a8f")
    val ACCENT = Color.parseColor("#d3f36b")
    val ON_ACCENT = Color.parseColor("#171b10")

    var isArabic: Boolean = true

    fun t(ar: String, en: String): String = if (isArabic) ar else en
}
