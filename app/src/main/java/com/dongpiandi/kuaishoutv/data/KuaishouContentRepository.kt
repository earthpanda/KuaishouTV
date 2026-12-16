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
    private val follows: LocalFollowStore? = null,
) : TvContentGateway {
    override val localLibrary = true
    private val appContext = context.applicationContext
    private val recommendationCache = context.getSharedPreferences("kuaishou_tv_recommendation", Context.MODE_PRIVATE)

    /** 本地收藏（与播放页共用同一份 SharedPreferences，纯本机数据）。 */
    private val favoriteStore = FavoriteStore(appContext)

    @Serializable
    private data class RecommendationSnapshot(val scope: String, val savedAt: Long, val videos: List<ShortVideo>)

    override fun hasSession() = login?.hasSession() == true
    override fun accountUidHint(): String? = login?.accountDisplayHint()
    override fun networkState(): String = KuaishouSession.networkState(appContext)

    override suspend fun recommendations(page: Int) = observeRecommendations(feed.recommendations(page))

    private suspend fun observeRecommendations(videos: List<ShortVideo>): List<ShortVideo> {
        withContext(Dispatchers.IO) { follows?.observeVideos(videos) }
        return videos
    }

    override suspend fun cachedRecommendations(): List<ShortVideo> = withContext(Dispatchers.IO) {
        val scope = recommendationCacheScope() ?: return@withContext emptyList()
        val raw = recommendationCache.getString(scope, null) ?: return@withContext emptyList()
        val snapshot = runCatching { Json.decodeFromString(RecommendationSnapshot.serializer(), raw) }.getOrNull()
        snapshot?.takeIf { it.scope == scope }?.videos.orEmpty()
    }

    override suspend fun saveRecommendations(videos: List<ShortVideo>, expectedScope: String?) {
        withContext(Dispatchers.IO) {
            if (expectedScope == null || videos.isEmpty() || recommendationCacheScope() != expectedScope) return@withContext
            val merged = mergeRecommendationCache(videos, cachedRecommendations())
            if (merged.isEmpty()) return@withContext
            val snapshot = RecommendationSnapshot(expectedScope, System.currentTimeMillis(), merged)
            val saved = recommendationCache.edit()
                .putString(expectedScope, Json.encodeToString(RecommendationSnapshot.serializer(), snapshot))
                .commit()
            if (!saved) android.util.Log.w("KuaishouFeed", "reco cache write failed")
        }
    }

    override fun recommendationCacheScope(): String? =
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
    override suspend fun selfProfile(): UserProfile = login?.profile() ?: unavailable("快手账号")
    override suspend fun authorProfile(authorSecUid: String): UserProfile = unavailable("作者")
    override suspend fun authorVideos(authorSecUid: String, cursor: Long): VideoPage = unavailable("作者作品")
    override suspend fun authorCollections(authorSecUid: String, cursor: Long): CollectionPage = unavailable("作者合集")
    override suspend fun collectionVideos(collectionId: String, cursor: Long): VideoPage = unavailable("合集")
    override suspend fun favorites(cursor: Long): VideoPage = withContext(Dispatchers.IO) {
        val entries = if (cursor == 0L) favoriteStore.all() else emptyList()
        val videos = entries.map { entry ->
            ShortVideo(
                id = entry.id,
                description = entry.title,
                authorName = entry.author,
                authorSecUid = "",
                authorAvatarUrl = null,
                playUrls = entry.urls,
                coverUrl = entry.cover,
                durationMs = entry.durationMs,
                likeCount = 0,
                commentCount = 0,
            )
        }
        VideoPage(videos, 0L, false)
    }
    override suspend fun watchLater(cursor: Long): VideoPage = unavailable("稍后再看")
    override suspend fun comments(videoId: String, cursor: Long): CommentPage = unavailable("评论")
    override suspend fun danmaku(videoId: String, durationMs: Long): List<DanmakuMessage> = unavailable("弹幕")
    override suspend fun liveRooms(): List<LiveRoom> = live.rooms()

    override suspend fun liveRoomsPage(offset: Long): LiveRoomPage {
        val page = offset.coerceIn(0, (Int.MAX_VALUE - 1).toLong()).toInt() + 1
        return live.hotRooms(page).also { response ->
            withContext(Dispatchers.IO) { follows?.observeRooms(response.rooms) }
        }
    }

    override suspend fun liveCategories() = live.categories()

    override suspend fun liveCategoryRooms(gameId: String, cursor: String?) =
        live.categoryRooms(gameId, cursor).also { response ->
            withContext(Dispatchers.IO) { follows?.observeRooms(response.rooms) }
        }

    override suspend fun resolveLive(room: LiveRoom): LivePlayback = live.resolve(room)
    override suspend fun resolveLive(room: LiveRoom, forceRefresh: Boolean, candidateIndex: Int): LivePlayback =
        live.resolve(room, forceRefresh, candidateIndex)
    override suspend fun setFavorite(videoId: String, favorite: Boolean) {
        withContext(Dispatchers.IO) {
            // 收藏的写入由播放页直接完成（它持有完整条目）；这里只负责"取消收藏"。
            if (!favorite) favoriteStore.remove(videoId)
            android.util.Log.i(
                "KuaishouFavorite",
                "favorite sync id=$videoId favorite=$favorite total=${favoriteStore.size()}"
            )
        }
    }
    override suspend fun setWatchLater(videoId: String, add: Boolean) = unavailable("稍后再看")
    override suspend fun setFollow(authorUid: String, authorSecUid: String, follow: Boolean): Boolean = unavailable("关注")
    override suspend fun writeHistory(videoId: String, authorId: String, previousVideoId: String, previousSeen: Int) =
        unavailable("快手历史同步")
    override suspend fun writeProgress(videoId: String, durationMs: Long, positionMs: Long) = unavailable("快手进度同步")

    private fun unavailable(feature: String): Nothing = throw UnsupportedOperationException("${feature}暂不可用")

}

/**
 * 推荐缓存合并：新结果排在前面，旧缓存补在后面，按 id 去重，上限 240 条。
 * 风控时接口只返回 1-2 条，也不能把之前攒下的缓存冲掉。
 */
internal fun mergeRecommendationCache(incoming: List<ShortVideo>, existing: List<ShortVideo>): List<ShortVideo> {
    if (incoming.isEmpty()) return existing
    if (existing.isEmpty()) return incoming.filter { it.id.isNotBlank() }.distinctBy { it.id }.take(240)
    return (incoming + existing).filter { it.id.isNotBlank() }.distinctBy { it.id }.take(240)
}
