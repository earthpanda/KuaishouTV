package com.dongpiandi.kuaishoutv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.app.Activity
import com.dongpiandi.kuaishoutv.player.api.PlayRequest
import com.dongpiandi.kuaishoutv.player.host.PlaybackHost
import com.dongpiandi.kuaishoutv.data.appendUniqueFeedItems
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.ShortComment
import com.dongpiandi.kuaishoutv.model.ShortVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class PlaybackCommentsState(
    val videoId: String? = null,
    val items: List<ShortComment> = emptyList(),
    val cursor: Long = 0,
    val total: Long = 0,
    val hasMore: Boolean = false,
    val loading: Boolean = false,
    val failed: Boolean = false,
)

internal class PlaybackDataViewModel(
    private val request: PlayRequest?,
    private val host: PlaybackHost?,
) : ViewModel() {
    private val direct = request?.let(::DirectPlayback)
    val homeFeed = host?.queue
    val directRequest = request.takeIf { host == null }
    var items = host?.items ?: listOfNotNull(direct?.card)
    var index = host?.index ?: 0
    private val mutableComments = MutableStateFlow(PlaybackCommentsState())
    val comments = mutableComments.asStateFlow()
    private var commentJob: Job? = null
    suspend fun resumePosition(video: ShortVideo): Long =
        host?.resumePosition?.invoke(video) ?: 0L

    suspend fun resolveLive(room: LiveRoom, forceRefresh: Boolean, candidateIndex: Int) =
        host?.resolveLive?.invoke(room, forceRefresh, candidateIndex)
            ?: requireNotNull(direct).resolveLive(candidateIndex)

    fun openComments(videoId: String) {
        closeComments()
        mutableComments.value = PlaybackCommentsState(videoId = videoId, hasMore = true)
        loadComments()
    }

    fun loadComments() {
        val current = mutableComments.value
        val videoId = current.videoId ?: return
        val provider = host ?: return
        if (current.loading || !current.hasMore) return
        mutableComments.value = current.copy(loading = true, failed = false)
        commentJob = viewModelScope.launch {
            try {
                val next = provider.comments(videoId, current.cursor)
                ensureActive()
                val merged = appendUniqueFeedItems(current.items, next.comments, ShortComment::id)
                mutableComments.value = current.copy(
                    items = merged,
                    cursor = next.cursor,
                    hasMore = next.hasMore && next.cursor > current.cursor && merged.size > current.items.size,
                    total = maxOf(current.total, next.total),
                    failed = false,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ensureActive()
                mutableComments.value = current.copy(failed = true)
            }
        }
    }

    fun closeComments() {
        commentJob?.cancel()
        commentJob = null
        mutableComments.value = PlaybackCommentsState()
    }
    suspend fun danmaku(videoId: String, durationMs: Long) = host?.danmaku?.invoke(videoId, durationMs).orEmpty()

    suspend fun saveProgress(video: ShortVideo, positionMs: Long, durationMs: Long) {
        host?.saveProgress?.invoke(video, positionMs, durationMs)
    }

    fun openAuthor(activity: Activity, uid: String) {
        host?.openAuthor?.invoke(activity, uid)
    }
}
