package com.dongpiandi.kuaishoutv

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import org.json.JSONArray
import org.json.JSONObject

internal enum class HomeShortcut(val section: HomeSection, val actionId: String, val title: Int) {
    RECOMMEND(HomeSection.RECOMMEND, "recommend", R.string.home_shortcut_recommend),
    HISTORY(HomeSection.HISTORY, "history", R.string.home_shortcut_history);

    companion object {
        const val ACTION_EXTRA = "com.gentv.tv.home.ACTION_ID"
    }
}

/** Publishes public shortcuts. Playback and account data stay in LanternActivity. */
class LanternHomeContentService : Service() {
    private val launcher by lazy { ComponentName(this, LanternActivity::class.java) }
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::reply))

    override fun onBind(intent: Intent) = messenger.binder.takeIf { intent.action == BIND_ACTION }

    private fun isHomeCaller(uid: Int): Boolean {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY).any {
            it.activityInfo.applicationInfo.uid == uid
        }
    }

    private fun reply(request: Message): Boolean {
        val caller = request.replyTo ?: return true
        if (request.what != 1 ||
            !isHomeCaller(request.sendingUid) ||
            request.data.getInt("protocolMajor") != 1 ||
            request.data.getString("component")?.let(ComponentName::unflattenFromString) != launcher
        ) return true

        val items = JSONArray()
        for (shortcut in HomeShortcut.entries) {
            items.put(JSONObject()
                .put("id", shortcut.actionId)
                .put("title", getString(shortcut.title))
                .put("activity", launcher.flattenToShortString())
                .put("actionId", shortcut.actionId))
        }
        val snapshot = JSONObject()
            .put("protocolMajor", 1)
            .put("snapshotId", "kuaishou-shortcuts-v1")
            .put("template", "media_row")
            .put("title", getString(R.string.app_name))
            .put("privacy", "public")
            .put("ttlSeconds", 300)
            .put("items", items)

        try {
            caller.send(Message.obtain(null, 2).apply {
                arg1 = request.arg1
                data = Bundle().apply { putString("snapshot", snapshot.toString()) }
            })
        } catch (_: RemoteException) {
            // The launcher may have already left the focused row.
        }
        return true
    }

    private companion object {
        const val BIND_ACTION = "com.gentv.tv.home.BIND_CONTENT"
    }
}
