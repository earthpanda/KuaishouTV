package com.dongpiandi.kuaishoutv.contract

import com.dongpiandi.kuaishoutv.model.CollectionPage
import com.dongpiandi.kuaishoutv.model.CommentPage
import com.dongpiandi.kuaishoutv.model.DanmakuMessage
import com.dongpiandi.kuaishoutv.model.LiveCategory
import com.dongpiandi.kuaishoutv.model.LiveCategoryPage
import com.dongpiandi.kuaishoutv.model.LivePlayback
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.LiveRoomPage
import com.dongpiandi.kuaishoutv.model.PlaybackProgress
import com.dongpiandi.kuaishoutv.model.SearchPage
import com.dongpiandi.kuaishoutv.model.ShortVideo
import com.dongpiandi.kuaishoutv.model.UserProfile
import com.dongpiandi.kuaishoutv.model.VideoPage

/** UI-facing data contract. Reads do not mutate account data; writes require an explicit call. */
interface TvContentGateway {
    val localLibrary: Boolean get() = false
    fun hasSession(): Boolean
    fun accountUidHint(): String? = null
    fun networkState(): String = "unknown"
    suspend fun rememberVideo(video: ShortVideo) = Unit
    suspend fun recommendations(page: Int): List<ShortVideo>
    suspend fun cachedRecommendations(): List<ShortVideo> = emptyList()
    fun recommendationCacheScope(): String? = null
    suspend fun saveRecommendations(videos: List<ShortVideo>, expectedScope: String?) = Unit
    suspend fun search(keyword: String, cursor: Long = 0, searchId: String = "", backtrace: String = ""): SearchPage
    suspend fun selfProfile(): UserProfile
    suspend fun authorProfile(authorSecUid: String): UserProfile
    suspend fun authorVideos(authorSecUid: String, cursor: Long = 0): VideoPage
    suspend fun authorLikedVideos(authorSecUid: String, cursor: Long = 0): VideoPage =
        throw UnsupportedOperationException("喜欢列表暂不可用")
    suspend fun selfLikedVideos(accountSecUid: String, cursor: Long = 0): VideoPage =
        authorLikedVideos(accountSecUid, cursor)
    suspend fun authorCollections(authorSecUid: String, cursor: Long = 0): CollectionPage
    suspend fun collectionVideos(collectionId: String, cursor: Long = 0): VideoPage
    suspend fun favorites(cursor: Long = 0): VideoPage
    suspend fun watchLater(cursor: Long = 0): VideoPage
    suspend fun history(cursor: Long = 0): VideoPage
    suspend fun comments(videoId: String, cursor: Long = 0): CommentPage
    suspend fun danmaku(videoId: String, durationMs: Long): List<DanmakuMessage>
    suspend fun liveRooms(): List<LiveRoom>
    /** Offset belongs to this listing; unsupported implementations expose one page only. */
    suspend fun liveRoomsPage(offset: Long = 0): LiveRoomPage =
        if (offset == 0L) LiveRoomPage(liveRooms(), 0, false) else LiveRoomPage(emptyList(), offset, false)
    suspend fun liveCategories(): List<LiveCategory> = emptyList()
    suspend fun liveCategoryRooms(gameId: String, cursor: String?): LiveCategoryPage =
        LiveCategoryPage(emptyList(), null)
    suspend fun resolveLive(room: LiveRoom): LivePlayback
    suspend fun resolveLive(room: LiveRoom, forceRefresh: Boolean, candidateIndex: Int): LivePlayback =
        resolveLive(room)
    suspend fun setFavorite(videoId: String, favorite: Boolean)
    suspend fun setWatchLater(videoId: String, add: Boolean)
    suspend fun setFollow(authorUid: String, authorSecUid: String, follow: Boolean): Boolean
    suspend fun writeHistory(videoId: String, authorId: String, previousVideoId: String = "", previousSeen: Int = 0)
    suspend fun writeProgress(videoId: String, durationMs: Long, positionMs: Long)
    suspend fun localProgress(videoId: String): PlaybackProgress?
    suspend fun saveLocalProgress(videoId: String, positionMs: Long, durationMs: Long)
}
