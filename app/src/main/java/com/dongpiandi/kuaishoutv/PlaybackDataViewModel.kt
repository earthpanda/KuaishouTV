package com.dongpiandi.kuaishoutv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dongpiandi.kuaishoutv.contract.TvContentGateway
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
    private val api: TvContentGateway,
    val homeFeed: HomeViewModel?,
    initialItems: List<CardItem>,
    initialIndex: Int,
) : ViewModel() {
    val homeSection = homeFeed?.state?.value?.section
    var items = initialItems
    var index = initialIndex
    private val mutableComments = MutableStateFlow(PlaybackCommentsState())
    val comments = mutableComments.asStateFlow()
    private var commentJob: Job? = null
    suspend fun resumePosition(video: ShortVideo): Long =
        maxOf(api.localProgress(video.id)?.positionMs ?: 0L, video.remoteProgressMs)

    suspend fun resolveLive(room: LiveRoom, forceRefresh: Boolean, candidateIndex: Int) =
        api.resolveLive(room, forceRefresh, candidateIndex)

    fun openComments(videoId: String) {
        closeComments()
        mutableComments.value = PlaybackCommentsState(videoId = videoId, hasMore = true)
        loadComments()
    }

    fun loadComments() {
        val current = mutableComments.value
        val videoId = current.videoId ?: return
        if (current.loading || !current.hasMore) return
        mutableComments.value = current.copy(loading = true, failed = false)
        commentJob = viewModelScope.launch {
            try {
                val next = api.comments(videoId, current.cursor)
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
    suspend fun danmaku(videoId: String, durationMs: Long) = api.danmaku(videoId, durationMs)
    suspend fun saveProgress(video: ShortVideo, positionMs: Long, durationMs: Long) {
        api.rememberVideo(video)
        api.saveLocalProgress(video.id, positionMs, durationMs)
    }
}
