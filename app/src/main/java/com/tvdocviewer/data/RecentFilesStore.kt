package com.tvdocviewer.data

import android.content.Context
import com.tvdocviewer.model.DocFormat
import org.json.JSONArray
import org.json.JSONObject

data class RecentFile(
    val uriString: String,
    val displayName: String,
    val format: DocFormat,
    val lastOpenedMs: Long
)

class RecentFilesStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getAll(): List<RecentFile> {
        val raw = prefs.getString(KEY_ITEMS, "[]") ?: "[]"
        val list = mutableListOf<RecentFile>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val format = runCatching { DocFormat.valueOf(obj.getString("format")) }
                    .getOrDefault(DocFormat.UNKNOWN)
                list.add(
                    RecentFile(
                        uriString = obj.getString("uri"),
                        displayName = obj.getString("name"),
                        format = format,
                        lastOpenedMs = obj.optLong("ts", 0L)
                    )
                )
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return list.sortedByDescending { it.lastOpenedMs }
    }

    fun addOrUpdate(uriString: String, displayName: String, format: DocFormat) {
        val current = getAll().filterNot { it.uriString == uriString }.toMutableList()
        current.add(0, RecentFile(uriString, displayName, format, System.currentTimeMillis()))
        val trimmed = current.take(MAX_ITEMS)
        val arr = JSONArray()
        trimmed.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("uri", item.uriString)
                    put("name", item.displayName)
                    put("format", item.format.name)
                    put("ts", item.lastOpenedMs)
                }
            )
        }
        prefs.edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_ITEMS).apply()
    }

    companion object {
        private const val PREFS_NAME = "tv_doc_viewer_recent"
        private const val KEY_ITEMS = "recent_items"
        private const val MAX_ITEMS = 25
    }
}
