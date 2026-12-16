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
                snapshot("local-error", null, localGridItems())
            }
            caller.send(Message.obtain(null, 2).apply {
                arg1 = token
                data = Bundle().apply { putString("snapshot", payload.toString()) }
            })
            val sentPath = payload.getString("snapshotId").removePrefix("kuaishou-panel-v13-")
            Log.i(TAG, "path=$sentPath waitedMs=${SystemClock.uptimeMillis() - started} items=8")
        } catch (error: Exception) {
            Log.e(TAG, "path=$path waitedMs=${SystemClock.uptimeMillis() - started} items=0 sendFailed=true", error)
        }
    }

    private fun snapshot(path: String, panel: HomePanelContent.Panel?, items: JSONArray) = JSONObject()
        .put("protocolMajor", 1)
        .put("snapshotId", "kuaishou-panel-v13-$path")
        .put("template", "media_grid")
        .put("title", getString(R.string.app_name))
        .put("privacy", if (panel?.lead != null || !panel?.recommendations.isNullOrEmpty()) "personal" else "public")
        .put("ttlSeconds", if (panel?.ready == true) 20 else 3)
        .put("items", items)

    private fun gridItems(panel: HomePanelContent.Panel?): JSONArray {
        val items = localGridItems()
        if (panel == null) return items
        panel.lead?.let { items.put(0, videoItem(it, resume = panel.resume)) }
        panel.recommendations.take(2).forEachIndexed { index, card ->
            items.put(index + 1, videoItem(card))
        }
        return items
    }

    private fun localGridItems(): JSONArray {
        val items = JSONArray()
        for (slot in GRID_SLOTS) {
            val entry = item(slot.id, getString(slot.title))
                .put("actionId", slot.shortcut.actionId)
                .put("image", shortcutImage(slot.shortcut))
            if (slot.group != null) entry.put("group", getString(slot.group))
            if (slot.showCaption) entry.put("showCaption", true)
            items.put(entry)
        }
        return items
    }

    private fun shortcutImage(shortcut: HomeShortcut) =
        "content://$packageName.homecovers/shortcut/${shortcut.actionId}"

    private fun videoItem(card: HomePanelContent.CoverCard, resume: Boolean = false): JSONObject {
        val video = card.video
        val id = if (resume) "lead-resume" else HomeShortcut.VIDEO_PREFIX + video.id
        val title = homeCardTitle(video.description.ifBlank { video.authorName }, getString(R.string.home_panel_recommend))
        val subtitle = if (resume) title else homeCardTitle(video.authorName, "")
        val result = item(id, if (resume) getString(R.string.home_panel_resume) else title).put("showCaption", true)
        if (resume) result.put("actionId", HomeShortcut.RESUME.actionId)
        result.put("image", card.image ?: shortcutImage(if (resume) HomeShortcut.RESUME else HomeShortcut.RECOMMEND))
        val caption = listOf(subtitle, if (card.image == null) homeDuration(video.durationMs) else "")
            .filter(String::isNotBlank).joinToString(" · ")
        if (caption.isNotEmpty()) result.put("subtitle", caption)
        card.progress?.let { result.put("progress", it) }
        return result
    }

    private fun item(id: String, title: String) = JSONObject()
        .put("id", id)
        .put("title", title.take(80))
        .put("activity", launcher.flattenToShortString())
        .put("actionId", id)
}

private const val TAG = "KuaishouHome"

private data class GridSlot(
    val id: String,
    val shortcut: HomeShortcut,
    val title: Int,
    val group: Int? = null,
    val showCaption: Boolean = false,
)

private val GRID_SLOTS = listOf(
    GridSlot("lead-resume", HomeShortcut.RESUME, R.string.home_panel_resume),
    GridSlot("recommend-placeholder-1", HomeShortcut.RECOMMEND, R.string.home_panel_recommend_placeholder, showCaption = true),
    GridSlot("recommend-placeholder-2", HomeShortcut.RECOMMEND, R.string.home_panel_recommend_placeholder, showCaption = true),
    GridSlot("history-list", HomeShortcut.HISTORY_LIST, R.string.home_panel_history, R.string.home_panel_group_mine),
    GridSlot("favorites", HomeShortcut.FAVORITES, R.string.home_panel_favorites, R.string.home_panel_group_mine),
    GridSlot("hot-live", HomeShortcut.HOT_LIVE, R.string.home_panel_live, R.string.home_panel_group_discover),
    GridSlot("live-categories", HomeShortcut.LIVE_CATEGORIES, R.string.home_panel_live_categories, R.string.home_panel_group_discover),
    GridSlot("recommend", HomeShortcut.RECOMMEND, R.string.home_panel_recommend, R.string.home_panel_group_discover),
)
