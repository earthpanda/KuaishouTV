package com.dongpiandi.kuaishoutv.model

import kotlinx.serialization.Serializable

@Serializable
data class ShortVideo(
    val id: String,
    val description: String,
    val authorName: String,
    val authorSecUid: String,
    val authorAvatarUrl: String?,
    val playUrls: List<String>,
    val coverUrl: String?,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val durationMs: Long,
    val likeCount: Long,
    val commentCount: Long,
    val authorUid: String = "",
    val authorFollowStatus: Int = 0,
    val remoteProgressMs: Long = 0,
) {
    val aspectRatio: Float?
        get() = if (videoWidth > 0 && videoHeight > 0) {
            videoWidth.toFloat() / videoHeight.toFloat()
        } else {
            null
        }
}

data class ShortComment(
    val id: String,
    val text: String,
    val nickname: String,
    val avatarUrl: String?,
    val likeCount: Long,
    val replyCount: Long,
    val ipLabel: String,
)

data class DanmakuMessage(
    val id: String,
    val text: String,
    val offsetMs: Long,
)

data class LiveDanmakuMessage(
    val id: String,
    val text: String,
    val userName: String,
    val userId: String,
    val timeMs: Long,
)

data class LiveDanmakuEvent(
    val roomId: String,
    val messages: List<LiveDanmakuMessage>,
    val watchingCount: String?,
    val cursor: String?,
    val pullCycleSeconds: Int,
    val emptyStreak: Int = 0,
    val errorMessage: String? = null,
    val feedCount: Int = messages.size,
    val commentCount: Int = messages.size,
)

data class CommentPage(
    val comments: List<ShortComment>,
    val cursor: Long,
    val hasMore: Boolean,
    val total: Long,
)

data class VideoPage(
    val videos: List<ShortVideo>,
    val cursor: Long,
    val hasMore: Boolean,
)

data class VideoCollection(
    val id: String,
    val name: String,
    val description: String,
    val coverUrl: String?,
    val videoCount: Int,
    val playCount: Long,
)

data class CollectionPage(
    val collections: List<VideoCollection>,
    val cursor: Long,
    val hasMore: Boolean,
)

data class SearchPage(
    val videos: List<ShortVideo>,
    val cursor: Long,
    val hasMore: Boolean,
    val searchId: String,
    val backtrace: String,
    val verificationRequired: Boolean = false,
    val fallbackAllowed: Boolean = true,
)


data class LiveCategory(val id: String, val name: String)

data class LiveCategoryPage(val rooms: List<LiveRoom>, val nextCursor: String?)

data class UserProfile(
    val nickname: String,
    val uniqueId: String,
    val secUid: String,
    val avatarUrl: String?,
    val followerCount: Long,
    val followingCount: Long,
    val totalFavorited: Long,
    val likingCount: Long,
    val signature: String,
    val uid: String = "",
    val followStatus: Int = 0,
    val awemeCount: Long? = null,
)

@Serializable
data class LiveRoom(
    val id: String,
    val webRid: String,
    val title: String,
    val ownerName: String,
    val ownerAvatarUrl: String?,
    val coverUrl: String?,
    val viewerText: String,
)

data class LiveQuality(val name: String, val bitrateKbps: Long?, val format: String)

data class LivePlayback(
    val roomId: String,
    val streamUrl: String,
    val title: String,
    val ownerName: String,
    val qualities: List<LiveQuality> = emptyList(),
    val qualityIndex: Int = 0,
)

data class LiveRoomPage(
    val rooms: List<LiveRoom>,
    val nextOffset: Long,
    val hasMore: Boolean,
)
