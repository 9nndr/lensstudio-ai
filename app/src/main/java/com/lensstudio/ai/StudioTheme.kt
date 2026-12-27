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

    /**
     * The interface is Arabic only. Every string a person reads goes through [t]; the English text
     * stays in the source as a reference for whoever maintains the code and is never shown.
     * Anything functional - keys, endpoints, model names, file extensions, permission names - is
     * never routed through here and stays exactly as the code needs it.
     */
    var isArabic: Boolean = true

    fun t(ar: String, en: String): String = ar
}
