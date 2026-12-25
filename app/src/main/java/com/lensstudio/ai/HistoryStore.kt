package com.lensstudio.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class HistoryItem(
    val path: String,
    val preset: String,
    val time: Long,
    val upscaled: Boolean
)

class HistoryStore(private val context: Context) {
    val items: MutableList<HistoryItem> = mutableListOf()
    var customApiUrl: String = ""
    var customApiKey: String = ""

    private fun histFile() = File(context.filesDir, "history.json")
    private fun prefs() = context.getSharedPreferences("lensstudio_prefs", Context.MODE_PRIVATE)

    fun load() {
        val sp = prefs()
        StudioTheme.isArabic = sp.getBoolean("arabic", true)
        customApiUrl = sp.getString("api_url", "").orEmpty()
        customApiKey = sp.getString("api_key", "").orEmpty()

        items.clear()
        val f = histFile()
        if (!f.exists()) return
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(HistoryItem(o.getString("path"), o.optString("preset"), o.optLong("time"), o.optBoolean("upscaled")))
            }
        }
    }

    fun savePrefs() {
        prefs().edit()
            .putBoolean("arabic", StudioTheme.isArabic)
            .putString("api_url", customApiUrl)
            .putString("api_key", customApiKey)
            .apply()
    }

    fun add(path: String, preset: String, upscaled: Boolean) {
        items.add(0, HistoryItem(path, preset, System.currentTimeMillis(), upscaled))
        if (items.size > 40) items.removeAt(items.lastIndex)
        val arr = JSONArray()
        for (it in items) {
            arr.put(JSONObject().put("path", it.path).put("preset", it.preset).put("time", it.time).put("upscaled", it.upscaled))
        }
        histFile().writeText(arr.toString())
    }

    fun clear() {
        items.clear()
        histFile().delete()
    }
}
