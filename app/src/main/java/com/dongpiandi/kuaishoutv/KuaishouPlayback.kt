package com.dongpiandi.kuaishoutv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.dongpiandi.kuaishoutv.player.api.KuaishouPlayer
import com.dongpiandi.kuaishoutv.player.api.PlayRequest
import com.dongpiandi.kuaishoutv.network.KuaishouLiveFeed
import com.dongpiandi.kuaishoutv.player.host.PlaybackHost
import com.dongpiandi.kuaishoutv.player.host.PlaybackHostQueue
import com.dongpiandi.kuaishoutv.player.host.PlaybackQueuePage
import kotlinx.coroutines.flow.mapNotNull

private val liveDanmakuFeed by lazy { KuaishouLiveFeed() }

internal fun Activity.playKuaishou(
    cards: List<CardItem>,
    index: Int,
    feed: HomeViewModel? = null,
    onLiveExit: (String) -> Unit = {},
) {
    val card = cards.getOrNull(index) ?: return
    val app = application as KuaishouTvApplication
    val api = app.content
    val queue = feed?.let {
        val selection = it.state.value
        fun HomePageState.playbackPage() = takeIf { page ->
            page.section == selection.section && page.liveCategoryId == selection.liveCategoryId
        }?.let { page -> PlaybackQueuePage(page.cards, page.loading, page.hasMore, page.error) }
        PlaybackHostQueue(
            keepsOrderOnPrepend = selection.section == HomeSection.RECOMMEND,
            current = { it.state.value.playbackPage() },
            pages = it.state.mapNotNull { page -> page.playbackPage() },
            requestMore = it::requestMore,
        )
    }
    val host = PlaybackHost(
        items = cards,
        index = index,
        queue = queue,
        resolveLive = api::resolveLive,
        resumePosition = { video -> maxOf(api.localProgress(video.id)?.positionMs ?: 0L, video.remoteProgressMs) },
        saveProgress = { video, positionMs, durationMs ->
            api.rememberVideo(video)
            api.saveLocalProgress(video.id, positionMs, durationMs)
        },
        comments = api::comments,
        danmaku = api::danmaku,
        openAuthor = { context, id ->
            context.startActivity(Intent(context, AuthorActivity::class.java).putExtra("author_sec_uid", id))
        },
        followState = { item -> app.follows.isFollowing(item).takeIf { app.follows.canFollow(item) } },
        toggleFollow = app.follows::toggle,
        liveCategoryName = if (card.live && feed != null) {
            val categoryId = feed.state.value.liveCategoryId
            feed.liveCategories.value.firstOrNull { it.id == categoryId }?.name
                ?: "热门".takeIf { categoryId == null }
        } else null,
        onLiveExit = onLiveExit,
        liveDanmaku = { room -> liveDanmakuFeed.events(room.id) },
    )
    KuaishouPlayer.play(this, PlayRequest(
        urls = (listOf(card.url) + card.video?.playUrls.orEmpty()).filter(String::isNotBlank).distinct(),
        title = card.title,
        subtitle = card.author,
        isLive = card.live,
        extras = Bundle().apply { putBinder(PlaybackHost.EXTRA, host) },
    ))
}
