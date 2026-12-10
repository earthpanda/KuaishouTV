package com.dongpiandi.kuaishoutv.player.host

import android.app.Activity
import android.os.Binder
import com.dongpiandi.kuaishoutv.CardItem
import com.dongpiandi.kuaishoutv.model.CommentPage
import com.dongpiandi.kuaishoutv.model.DanmakuMessage
import com.dongpiandi.kuaishoutv.model.LivePlayback
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.ShortVideo
import kotlinx.coroutines.flow.Flow

/** In-process app integration carried by PlayRequest.extras. Direct URL callers omit it. */
class PlaybackHost(
    val items: List<CardItem>,
    val index: Int,
    val queue: PlaybackHostQueue?,
    val resolveLive: suspend (LiveRoom, Boolean, Int) -> LivePlayback,
    val resumePosition: suspend (ShortVideo) -> Long,
    val saveProgress: suspend (ShortVideo, Long, Long) -> Unit,
    val comments: suspend (String, Long) -> CommentPage,
    val danmaku: suspend (String, Long) -> List<DanmakuMessage>,
    val openAuthor: (Activity, String) -> Unit,
) : Binder() {
    companion object {
        const val EXTRA = "com.dongpiandi.kuaishoutv.player.HOST"
    }
}

class PlaybackHostQueue(
    val keepsOrderOnPrepend: Boolean,
    val current: () -> PlaybackQueuePage?,
    val pages: Flow<PlaybackQueuePage>,
    val requestMore: (Int) -> Unit,
)

data class PlaybackQueuePage(
    val cards: List<CardItem>,
    val loading: Boolean,
    val hasMore: Boolean,
    val error: String?,
)
