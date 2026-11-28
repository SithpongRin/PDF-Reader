package com.sithpong.pdfreader.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Recent files, last-read page, bookmarks and settings, stored in SharedPreferences. */
class Library(context: Context) {

    data class Recent(val uri: String, val name: String, val page: Int, val pageCount: Int, val time: Long)
    data class Bookmark(val uri: String, val name: String, val page: Int)

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("library", Context.MODE_PRIVATE)

    // ---------------- settings ----------------
    var horizontalMode: Boolean
        get() = prefs.getBoolean("horizontal", false)
        set(v) = prefs.edit().putBoolean("horizontal", v).apply()

    var nightMode: Boolean
        get() = prefs.getBoolean("night", false)
        set(v) = prefs.edit().putBoolean("night", v).apply()

    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean("auto_update", true)
        set(v) = prefs.edit().putBoolean("auto_update", v).apply()

    var lastUpdateCheck: Long
        get() = prefs.getLong("last_update_check", 0)
        set(v) = prefs.edit().putLong("last_update_check", v).apply()

    // ---------------- recents ----------------
    fun recents(): List<Recent> {
        val arr = JSONArray(prefs.getString("recents", "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Recent(o.getString("uri"), o.getString("name"), o.optInt("page"), o.optInt("pages"), o.optLong("time"))
        }
    }

    fun lastPage(uri: String): Int = recents().firstOrNull { it.uri == uri }?.page ?: 0

    fun touch(uri: String, name: String, page: Int, pageCount: Int) {
        val list = recents().filter { it.uri != uri }.toMutableList()
        list.add(0, Recent(uri, name, page, pageCount, System.currentTimeMillis()))
        saveRecents(list.take(MAX_RECENTS))
    }

    fun removeRecent(uri: String) = saveRecents(recents().filter { it.uri != uri })

    private fun saveRecents(list: List<Recent>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject().put("uri", it.uri).put("name", it.name).put("page", it.page)
                    .put("pages", it.pageCount).put("time", it.time)
            )
        }
        prefs.edit().putString("recents", arr.toString()).apply()
    }

    // ---------------- bookmarks ----------------
    fun bookmarks(): List<Bookmark> {
        val arr = JSONArray(prefs.getString("bookmarks", "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Bookmark(o.getString("uri"), o.getString("name"), o.getInt("page"))
        }
    }

    fun bookmarkedPages(uri: String): Set<Int> = bookmarks().filter { it.uri == uri }.map { it.page }.toSet()

    /** Returns true if the page is now bookmarked. */
    fun toggleBookmark(uri: String, name: String, page: Int): Boolean {
        val list = bookmarks().toMutableList()
        val existing = list.indexOfFirst { it.uri == uri && it.page == page }
        val added = if (existing >= 0) {
            list.removeAt(existing); false
        } else {
            list.add(0, Bookmark(uri, name, page)); true
        }
        saveBookmarks(list)
        return added
    }

    fun removeBookmark(b: Bookmark) = saveBookmarks(bookmarks().filter { it != b })

    private fun saveBookmarks(list: List<Bookmark>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("uri", it.uri).put("name", it.name).put("page", it.page)) }
        prefs.edit().putString("bookmarks", arr.toString()).apply()
    }

    companion object {
        private const val MAX_RECENTS = 50
    }
}
