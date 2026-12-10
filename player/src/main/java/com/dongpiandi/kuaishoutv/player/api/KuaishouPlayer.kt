package com.dongpiandi.kuaishoutv.player.api

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.dongpiandi.kuaishoutv.PlaybackBootstrap
import com.dongpiandi.kuaishoutv.TvPlayerActivity

object KuaishouPlayer {
    fun prepare(context: Context) = PlaybackBootstrap.prepare(context)

    fun play(context: Context, request: PlayRequest) {
        val intent = Intent(context, TvPlayerActivity::class.java)
            .putExtra(REQUEST, request.toBundle())
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}

/** Candidate HTTPS media URLs, in caller preference order within each live format. */
data class PlayRequest(
    val urls: List<String>,
    val title: String,
    val subtitle: String = "",
    val isLive: Boolean = false,
    val badge: String? = "直播中",
    val qualityOptions: List<QualityOption> = emptyList(),
    val extras: Bundle? = null,
)

data class QualityOption(val id: String, val label: String, val urls: List<String>)

internal const val REQUEST = "com.dongpiandi.kuaishoutv.player.REQUEST"

private fun PlayRequest.toBundle() = Bundle().apply {
    putStringArrayList("urls", ArrayList(urls))
    putString("title", title)
    putString("subtitle", subtitle)
    putBoolean("live", isLive)
    putString("badge", badge)
    putParcelableArrayList("qualities", ArrayList(qualityOptions.map { option ->
        Bundle().apply {
            putString("id", option.id)
            putString("label", option.label)
            putStringArrayList("urls", ArrayList(option.urls))
        }
    }))
    putBundle("extras", extras)
}

@Suppress("DEPRECATION")
internal fun Bundle.toPlayRequest(): PlayRequest = PlayRequest(
    urls = getStringArrayList("urls").orEmpty(),
    title = getString("title").orEmpty(),
    subtitle = getString("subtitle").orEmpty(),
    isLive = getBoolean("live"),
    badge = getString("badge"),
    qualityOptions = getParcelableArrayList<Bundle>("qualities").orEmpty().map { option ->
        QualityOption(
            id = option.getString("id").orEmpty(),
            label = option.getString("label").orEmpty(),
            urls = option.getStringArrayList("urls").orEmpty(),
        )
    },
    extras = getBundle("extras"),
)
