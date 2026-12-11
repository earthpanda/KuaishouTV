package com.dongpiandi.kuaishoutv.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 一条本地收藏记录。仅用于点播视频，独立于登录态。 */
data class FavoriteEntry(
    val id: String,
    val title: String,
    val author: String,
    val cover: String?,
    val durationText: String,
    val durationMs: Long,
    val urls: List<String>,
    val savedAt: Long,
    /** video = 推荐页点播；live = 直播间。 */
    val kind: String = "video",
    val roomId: String? = null,
    val category: String? = null,
)

/**
 * 本地收藏存储：SharedPreferences + JSON，纯本机数据。
 * 退出登录不会清除；只有用户主动取消收藏或清除应用数据才会删除。
 */
class FavoriteStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun all(): List<FavoriteEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optString(KEY_ID).trim()
                    if (id.isEmpty()) continue
                    val urlArray = item.optJSONArray(KEY_URLS)
                    val urls = buildList {
                        if (urlArray != null) {
                            for (u in 0 until urlArray.length()) {
                                val value = urlArray.optString(u)
                                if (value.isNotBlank()) add(value)
                            }
                        }
                    }
                    add(
                        FavoriteEntry(
                            id = id,
                            title = item.optString(KEY_TITLE),
                            author = item.optString(KEY_AUTHOR),
                            cover = item.optString(KEY_COVER).takeIf { it.isNotBlank() },
                            durationText = item.optString(KEY_DURATION),
                            durationMs = item.optLong(KEY_DURATION_MS, 0L),
                            urls = urls,
                            savedAt = item.optLong(KEY_SAVED_AT, 0L),
                            kind = item.optString(KEY_KIND, "video"),
                            roomId = item.optString(KEY_ROOM).takeIf { it.isNotBlank() },
                            category = item.optString(KEY_CATEGORY).takeIf { it.isNotBlank() },
                        )
                    )
                }
            }.distinctBy { it.id }.sortedByDescending { it.savedAt }
        }.getOrDefault(emptyList())
    }

    fun contains(id: String): Boolean = all().any { it.id == id }

    /** 直播收藏条目（kind == "live"）。 */
    fun liveEntries(): List<FavoriteEntry> = all().filter { it.kind == "live" }

    /** 点播收藏条目（kind != "live"）。 */
    fun videoEntries(): List<FavoriteEntry> = all().filter { it.kind != "live" }

    fun size(): Int = all().size

    /** 返回操作后是否处于"已收藏"状态。 */
    fun toggle(entry: FavoriteEntry): Boolean =
        if (contains(entry.id)) {
            remove(entry.id)
            false
        } else {
            add(entry)
            true
        }

    fun add(entry: FavoriteEntry): Boolean {
        val current = all()
        if (current.any { it.id == entry.id }) return true
        write(listOf(entry.copy(savedAt = System.currentTimeMillis())) + current)
        return true
    }

    fun remove(id: String): Boolean {
        val current = all()
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return false
        write(next)
        return true
    }

    private fun write(entries: List<FavoriteEntry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            val urls = JSONArray()
            entry.urls.forEach { urls.put(it) }
            array.put(
                JSONObject()
                    .put(KEY_ID, entry.id)
                    .put(KEY_TITLE, entry.title)
                    .put(KEY_AUTHOR, entry.author)
                    .put(KEY_COVER, entry.cover ?: "")
                    .put(KEY_DURATION, entry.durationText)
                    .put(KEY_DURATION_MS, entry.durationMs)
                    .put(KEY_URLS, urls)
                    .put(KEY_SAVED_AT, entry.savedAt)
                    .put(KEY_KIND, entry.kind)
                    .put(KEY_ROOM, entry.roomId ?: "")
                    .put(KEY_CATEGORY, entry.category ?: "")
            )
        }
        prefs.edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    private companion object {
        const val PREFS_NAME = "video_favorites"
        const val KEY_ENTRIES = "entries"
        const val KEY_ID = "id"
        const val KEY_TITLE = "title"
        const val KEY_AUTHOR = "author"
        const val KEY_COVER = "cover"
        const val KEY_DURATION = "duration"
        const val KEY_DURATION_MS = "durationMs"
        const val KEY_URLS = "urls"
        const val KEY_SAVED_AT = "savedAt"
        const val KEY_KIND = "kind"
        const val KEY_ROOM = "roomId"
        const val KEY_CATEGORY = "category"
    }
}