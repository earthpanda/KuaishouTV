package com.dongpiandi.kuaishoutv

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

internal enum class HomeShortcut(val section: HomeSection, val actionId: String, val title: Int) {
    RECOMMEND(HomeSection.RECOMMEND, "recommend", R.string.home_shortcut_recommend),
    HISTORY(HomeSection.HISTORY, "history", R.string.home_shortcut_history),
    RESUME(HomeSection.HISTORY, "resume", R.string.home_panel_resume),
    HOT_LIVE(HomeSection.LIVE, "hot-live", R.string.home_panel_live),
    HISTORY_LIST(HomeSection.HISTORY, "history-list", R.string.home_panel_history),
    FAVORITES(HomeSection.FAVORITES, "favorites", R.string.home_panel_favorites),
    LIVE_CATEGORIES(HomeSection.LIVE, "live-categories", R.string.home_panel_live_categories);

    companion object {
        const val ACTION_EXTRA = "com.gentv.tv.home.ACTION_ID"
        const val VIDEO_PREFIX = "video:"
        const val LIVE_PREFIX = "live:"
    }
}

class KuaishouHomeContentService : Service() {
    private val launcher by lazy { ComponentName(this, KuaishouActivity::class.java) }
    private val content get() = (application as KuaishouTvApplication).homePanel
    private val handler = Handler(Looper.getMainLooper(), ::reply)
    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent): android.os.IBinder {
        Log.i(TAG, "path=bind waitedMs=0 items=0")
        readPanel()
        return messenger.binder
    }

    private fun reply(request: Message): Boolean {
        val started = SystemClock.uptimeMillis()
        Log.i(TAG, "path=request waitedMs=0 items=0")
        val caller = request.replyTo
        val protocol = request.data.getInt("protocolMajor")
        val component = request.data.getString("component")
        if (caller == null || request.what != 1 ||
            protocol != 1 ||
            component?.let(ComponentName::unflattenFromString) != launcher
        ) {
            Log.i(TAG, "path=rejected waitedMs=${SystemClock.uptimeMillis() - started} items=0 what=${request.what} protocolMajor=$protocol component=$component hasCaller=${caller != null}")
            return true
        }

        val token = request.arg1
        val initial = readPanel()
        if (initial?.ready == true) {
            sendSnapshot(caller, token, started, "cache-hit", panel = initial)
            return true
        }

        Log.i(TAG, "path=waiting waitedMs=${SystemClock.uptimeMillis() - started} items=0")
        val sent = java.util.concurrent.atomic.AtomicBoolean(false)
        val deadline = Runnable {
            if (!sent.compareAndSet(false, true)) return@Runnable
            val latest = readPanel() ?: initial
            val path = when {
                latest?.ready == true -> "cache-hit"
                latest?.lead != null || !latest?.recommendations.isNullOrEmpty() -> "timeout-cache"
                else -> "no-data"
            }
            sendSnapshot(caller, token, started, path, panel = latest)
        }
        val poll = Runnable {
            if (sent.get()) return@Runnable
            val latest = readPanel()
            Log.i(TAG, "path=poll waitedMs=${SystemClock.uptimeMillis() - started} items=0")
            if (latest?.ready == true && sent.compareAndSet(false, true)) {
                handler.removeCallbacks(deadline)
                sendSnapshot(caller, token, started, "cache-hit", panel = latest)
            }
        }
        handler.postAtTime(poll, started + 300L)
        handler.postAtTime(poll, started + 600L)
        handler.postAtTime(deadline, started + 850L)
        return true
    }

    private fun readPanel(): HomePanelContent.Panel? = runCatching { content.snapshot() }
        .onFailure { Log.w(TAG, "Panel cache unavailable", it) }.getOrNull()

    private fun sendSnapshot(
        caller: Messenger,
        token: Int,
        started: Long,
        path: String,
        panel: HomePanelContent.Panel?,
    ) {
        try {
            val payload = try {
                snapshot(path, panel, gridItems(panel))
            } catch (error: Exception) {
                Log.w(TAG, "Panel build failed; sending local grid", error)
                snapshot("local-error", null, gridItems(null))
            }
            caller.send(Message.obtain(null, 2).apply {
                arg1 = token
                data = Bundle().apply { putString("snapshot", payload.toString()) }
            })
            val sentPath = payload.getString("snapshotId").removePrefix("kuaishou-panel-v13-")
            Log.i(TAG, "path=$sentPath waitedMs=${SystemClock.uptimeMillis() - started} items=${payload.optJSONArray("items")?.length() ?: 0}")
        } catch (error: Exception) {
            Log.e(TAG, "path=$path waitedMs=${SystemClock.uptimeMillis() - started} items=0 sendFailed=true", error)
        }
    }

    private fun snapshot(path: String, panel: HomePanelContent.Panel?, items: JSONArray) = JSONObject()
        .put("protocolMajor", 1)
        .put("snapshotId", "kuaishou-panel-v13-$path")
        .put("template", "media_grid")
        .put("title", getString(R.string.app_name))
        .put("privacy", if (panel?.lead != null || !panel?.recommendations.isNullOrEmpty() ||
                !panel?.favorites.isNullOrEmpty() || !panel?.recents.isNullOrEmpty()) "personal" else "public")
        .put("ttlSeconds", if (panel?.ready == true) 20 else 3)
        .put("items", items)

    private fun gridItems(panel: HomePanelContent.Panel?): JSONArray {
        val items = JSONArray()
        items.put(leadItem(panel?.lead))
        val recommendations = panel?.recommendations.orEmpty()
        for (index in 0 until 2) {
            val card = recommendations.getOrNull(index)
            items.put(
                if (card != null && card.image != null) videoItem(card, "recommend-$index", showCaption = true, group = null)
                else placeholderItem("recommend-$index", showCaption = true, group = null)
            )
        }
        val favorites = panel?.favorites.orEmpty()
        val favoritesGroup = getString(R.string.home_panel_favorites)
        for (index in 0 until 3) {
            val card = favorites.getOrNull(index)
            items.put(
                if (card != null && card.image != null) videoItem(card, "favorite-$index", showCaption = false, group = favoritesGroup)
                else placeholderItem("favorite-$index", showCaption = false, group = favoritesGroup)
            )
        }
        val recents = panel?.recents.orEmpty()
        val recentsGroup = getString(R.string.home_shortcut_history)
        for (index in 0 until 3) {
            val card = recents.getOrNull(index)
            items.put(
                if (card != null && card.image != null) videoItem(card, "recent-$index", showCaption = false, group = recentsGroup)
                else placeholderItem("recent-$index", showCaption = false, group = recentsGroup)
            )
        }
        return items
    }

    /** 第一主卡：直播页第一个视频；拿不到时用默认封面 +「热门直播」占位，点开直播页。 */
    private fun leadItem(lead: HomePanelContent.LeadCard?): JSONObject {
        val title = homeCardTitle(lead?.title.orEmpty(), getString(R.string.home_panel_live))
        val result = JSONObject()
            .put("id", "lead-live")
            .put("title", title.take(80))
            .put("activity", launcher.flattenToShortString())
            .put("actionId", lead?.room?.let { HomeShortcut.LIVE_PREFIX + it.id } ?: HomeShortcut.HOT_LIVE.actionId)
            .put("image", lead?.image ?: content.fallbackLeadImage() ?: shortcutImage(HomeShortcut.HOT_LIVE))
        homeCardTitle(lead?.author.orEmpty(), "").takeIf { it.isNotBlank() }?.let { result.put("subtitle", it) }
        return result
    }

    private fun placeholderItem(slotId: String, showCaption: Boolean, group: String?): JSONObject {
        val result = JSONObject()
            .put("id", slotId)
            .put("title", getString(R.string.home_panel_recommend_video))
            .put("activity", launcher.flattenToShortString())
            .put("actionId", slotId)
            .put("image", content.fallbackRecommendImage() ?: shortcutImage(HomeShortcut.RECOMMEND))
        if (showCaption) result.put("showCaption", true)
        if (group != null) result.put("group", group)
        return result
    }

    private fun shortcutImage(shortcut: HomeShortcut) =
        "content://$packageName.homecovers/shortcut/${shortcut.actionId}"

    private fun videoItem(
        card: HomePanelContent.CoverCard,
        slotId: String,
        showCaption: Boolean,
        group: String?,
    ): JSONObject {
        val video = card.video
        val title = homeCardTitle(video.description.ifBlank { video.authorName }, getString(R.string.home_panel_recommend_video))
        val author = homeCardTitle(video.authorName, "")
        val result = JSONObject()
            .put("id", slotId)
            .put("title", title.take(80))
            .put("activity", launcher.flattenToShortString())
            .put("actionId", HomeShortcut.VIDEO_PREFIX + video.id)
            .put("image", card.image ?: content.fallbackRecommendImage() ?: shortcutImage(HomeShortcut.RECOMMEND))
        if (showCaption) result.put("showCaption", true)
        if (group != null) result.put("group", group)
        if (author.isNotBlank()) result.put("subtitle", author)
        card.progress?.let { result.put("progress", it) }
        return result
    }
}

private const val TAG = "KuaishouHome"
