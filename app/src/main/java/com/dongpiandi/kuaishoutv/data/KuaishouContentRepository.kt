package com.dongpiandi.kuaishoutv.data

import android.content.Context
import com.dongpiandi.kuaishoutv.contract.TvContentGateway
import com.dongpiandi.kuaishoutv.model.CollectionPage
import com.dongpiandi.kuaishoutv.model.CommentPage
import com.dongpiandi.kuaishoutv.model.DanmakuMessage
import com.dongpiandi.kuaishoutv.model.LivePlayback
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.LiveRoomPage
import com.dongpiandi.kuaishoutv.model.SearchPage
import com.dongpiandi.kuaishoutv.model.ShortVideo
import com.dongpiandi.kuaishoutv.model.UserProfile
import com.dongpiandi.kuaishoutv.model.VideoPage
import com.dongpiandi.kuaishoutv.network.KuaishouFeed
import com.dongpiandi.kuaishoutv.network.KuaishouLive
import com.dongpiandi.kuaishoutv.network.KuaishouLogin
import com.dongpiandi.kuaishoutv.network.KuaishouSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class KuaishouContentRepository(
    context: Context,
    private val feed: KuaishouFeed,
    private val progress: PlaybackProgressStore,
    private val live: KuaishouLive = KuaishouLive(),
    private val login: KuaishouLogin? = null,
) : TvContentGateway {
    override val localLibrary = true
    private val recommendationCache = context.getSharedPreferences("kuaishou_tv_recommendation", Context.MODE_PRIVATE)

    @Serializable
    private data class RecommendationSnapshot(val scope: String, val savedAt: Long, val videos: List<ShortVideo>)

    override fun hasSession() = login?.hasSession() == true

    override suspend fun recommendations(page: Int) = feed.recommendations(page)

    override suspend fun publicRecommendations() = feed.recommendations(page = 1, useCookie = false)

    override suspend fun cachedRecommendations(): List<ShortVideo> = withContext(Dispatchers.IO) {
        val scope = recommendationCacheScope() ?: return@withContext emptyList()
        val raw = recommendationCache.getString(scope, null) ?: return@withContext emptyList()
        val snapshot = runCatching { Json.decodeFromString(RecommendationSnapshot.serializer(), raw) }.getOrNull()
        val age = snapshot?.let { System.currentTimeMillis() - it.savedAt }
        if (snapshot?.scope == scope && age != null && age in 0 until RECOMMENDATION_CACHE_AGE_MS) {
            snapshot.videos
        } else emptyList()
    }

    override suspend fun saveRecommendations(videos: List<ShortVideo>) = withContext(Dispatchers.IO) {
        val scope = recommendationCacheScope() ?: return@withContext
        val snapshot = RecommendationSnapshot(scope, System.currentTimeMillis(), videos)
        recommendationCache.edit()
            .clear()
            .putString(scope, Json.encodeToString(RecommendationSnapshot.serializer(), snapshot))
            .apply()
    }

    private fun recommendationCacheScope(): String? =
        if (KuaishouSession.hasWwwLogin()) KuaishouSession.wwwCookies()["userId"]?.let { "account:$it" } else "visitor"

    override suspend fun history(cursor: Long) = withContext(Dispatchers.IO) {
        val videos = if (cursor == 0L) progress.history().map { it.video } else emptyList()
        VideoPage(videos, 0, false)
    }

    override suspend fun localProgress(videoId: String) = withContext(Dispatchers.IO) {
        progress.load(listOf(videoId))[videoId]
    }

    override suspend fun rememberVideo(video: ShortVideo) = withContext(Dispatchers.IO) {
        progress.remember(video)
    }

    override suspend fun saveLocalProgress(videoId: String, positionMs: Long, durationMs: Long) =
        withContext(Dispatchers.IO) { progress.save(videoId, positionMs, durationMs) }

    override suspend fun search(keyword: String, cursor: Long, searchId: String, backtrace: String): SearchPage =
        unavailable("搜索")
    override suspend fun selfProfile(): UserProfile = login?.profile(feed) ?: unavailable("快手账号")
    override suspend fun authorProfile(authorSecUid: String): UserProfile = unavailable("作者")
    override suspend fun authorVideos(authorSecUid: String, cursor: Long): VideoPage = unavailable("作者作品")
    override suspend fun authorCollections(authorSecUid: String, cursor: Long): CollectionPage = unavailable("作者合集")
    override suspend fun collectionVideos(collectionId: String, cursor: Long): VideoPage = unavailable("合集")
    override suspend fun favorites(cursor: Long): VideoPage = unavailable("快手收藏")
    override suspend fun watchLater(cursor: Long): VideoPage = unavailable("稍后再看")
    override suspend fun comments(videoId: String, cursor: Long): CommentPage = unavailable("评论")
    override suspend fun danmaku(videoId: String, durationMs: Long): List<DanmakuMessage> = unavailable("弹幕")
    override suspend fun liveRooms(): List<LiveRoom> = live.rooms()

    override suspend fun liveRoomsPage(offset: Long): LiveRoomPage {
        val page = offset.coerceIn(0, (Int.MAX_VALUE - 1).toLong()).toInt() + 1
        return live.hotRooms(page)
    }

    override suspend fun liveCategories() = live.categories()

    override suspend fun liveCategoryRooms(gameId: String, cursor: String?) = live.categoryRooms(gameId, cursor)

    override suspend fun resolveLive(room: LiveRoom): LivePlayback = live.resolve(room)
    override suspend fun resolveLive(room: LiveRoom, forceRefresh: Boolean, candidateIndex: Int): LivePlayback =
        live.resolve(room, forceRefresh, candidateIndex)
    override suspend fun setFavorite(videoId: String, favorite: Boolean) = unavailable("快手收藏")
    override suspend fun setWatchLater(videoId: String, add: Boolean) = unavailable("稍后再看")
    override suspend fun setFollow(authorUid: String, authorSecUid: String, follow: Boolean): Boolean = unavailable("关注")
    override suspend fun writeHistory(videoId: String, authorId: String, previousVideoId: String, previousSeen: Int) =
        unavailable("快手历史同步")
    override suspend fun writeProgress(videoId: String, durationMs: Long, positionMs: Long) = unavailable("快手进度同步")

    private fun unavailable(feature: String): Nothing = throw UnsupportedOperationException("${feature}暂不可用")

    private companion object {
        const val RECOMMENDATION_CACHE_AGE_MS = 30 * 60 * 1_000L
    }
}
