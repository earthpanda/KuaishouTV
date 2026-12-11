package com.dongpiandi.kuaishoutv.network

import android.os.SystemClock
import android.util.Log
import com.dongpiandi.kuaishoutv.model.LiveDanmakuEvent
import com.dongpiandi.kuaishoutv.model.LiveDanmakuMessage
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Live comments and viewer count share the same, cancellation-aware polling request. */
internal class KuaishouLiveFeed(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .build(),
) {
    fun events(roomId: String): Flow<LiveDanmakuEvent> = flow {
        if (roomId.isBlank()) return@flow
        val poll = DanmakuPoll(roomId)
        var endpoint = 0
        var failures = 0
        while (true) {
            val started = SystemClock.elapsedRealtime()
            val response = try {
                fetch(ENDPOINTS[endpoint], roomId, poll.cursor)
            } catch (error: IOException) {
                failures++
                if (failures == MAX_FAILURES) {
                    Log.w(TAG, "danmaku poll room=$roomId stopped failures=$failures type=${error.javaClass.simpleName}")
                    emit(poll.failure())
                    break
                }
                val seconds = retrySeconds(failures)
                Log.w(TAG, "danmaku poll room=$roomId retry=$failures delay=${seconds}s type=${error.javaClass.simpleName}")
                endpoint = (endpoint + 1) % ENDPOINTS.size
                delay(seconds * 1_000L)
                continue
            }
            failures = 0
            val event = poll.accept(response)
            emit(event)
            delay((event.pullCycleSeconds * 1_000L - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(0L))
        }
    }

    private suspend fun fetch(endpoint: String, roomId: String, cursor: String?): FeedResponse =
        suspendCancellableCoroutine { continuation ->
            val url = endpoint.toHttpUrl().newBuilder().addQueryParameter("liveStreamId", roomId).apply {
                cursor?.let { addQueryParameter("cursor", it) }
            }.build()
            val cookie = KuaishouSession.cookiesAt(url.toString()).entries.joinToString("; ") { (name, value) -> "$name=$value" }
            val request = Request.Builder().url(url)
                .header("User-Agent", MOBILE_USER_AGENT)
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", REFERER)
                .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
                .build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    continuation.resumeWithException(error)
                }

                override fun onResponse(call: Call, response: Response) {
                    val decoded = response.use {
                        if (!continuation.isActive) return
                        runCatching {
                            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                            decode(it.body?.string().orEmpty())
                        }
                    }
                    continuation.resumeWith(decoded)
                }
            })
        }

    companion object {
        private const val TAG = "KuaishouLive"
        private val ENDPOINTS = listOf(
            "https://livev.m.chenzhongtech.com/wap/live/feed",
            "https://m.gifshow.com/wap/live/feed",
        )
        private const val REFERER = "https://livev.m.chenzhongtech.com/"
        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 16; Mobile) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/139.0 Mobile Safari/537.36"
        private const val MAX_FAILURES = 8

        internal fun retrySeconds(failures: Int): Int = 1 shl (failures - 1).coerceIn(0, 3)

        internal fun decode(body: String): FeedResponse {
            val root = try {
                val first = Json.parseToJsonElement(body)
                if (first is JsonPrimitive && first.isString) Json.parseToJsonElement(first.content) else first
            } catch (error: IllegalArgumentException) {
                throw IOException("弹幕返回格式错误", error)
            }
            val reply = root as? JsonObject ?: throw IOException("弹幕返回不是对象")
            val result = reply.text("result")
            if (result != "1") throw IOException("弹幕返回 result=${result?.toIntOrNull()}")
            val feeds = reply["liveStreamFeeds"]
            if (feeds != null && feeds !is JsonArray && feeds !is kotlinx.serialization.json.JsonNull) {
                throw IOException("弹幕列表格式错误")
            }
            val entries = (feeds as? JsonArray).orEmpty()
            val comments = entries.mapNotNull { value ->
                val entry = value as? JsonObject ?: return@mapNotNull null
                if (entry.text("type") != "comment") return@mapNotNull null
                val text = entry.text("content")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                val author = entry["author"] as? JsonObject
                val userId = author?.text("userId").orEmpty()
                val time = entry.text("time").orEmpty()
                val suppliedId = entry.text("id")?.takeIf(String::isNotBlank)
                val id = suppliedId?.let { "id:$it" } ?: "hash:${stableId(time, userId, text)}"
                LiveDanmakuMessage(id, text, author?.text("userName").orEmpty(), userId, time.toLongOrNull() ?: 0L)
            }
            return FeedResponse(
                comments = comments,
                watchingCount = reply.text("currentWatchingCount")?.trim()?.takeIf { it.isNotEmpty() && it != "0" },
                cursor = reply.text("cursor")?.takeIf(String::isNotBlank),
                pullCycleSeconds = reply.text("pullCycleSeconds")?.toLongOrNull()?.coerceIn(1, 10)?.toInt() ?: 3,
                feedCount = entries.size,
            )
        }

        private fun stableId(time: String, userId: String, text: String): String {
            val key = "${time.length}:$time${userId.length}:$userId$text"
            return MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        }

        private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    }
}

internal data class FeedResponse(
    val comments: List<LiveDanmakuMessage>,
    val watchingCount: String?,
    val cursor: String?,
    val pullCycleSeconds: Int,
    val feedCount: Int,
)

internal class DanmakuPoll(private val roomId: String) {
    var cursor: String? = null
        private set
    private var emptyStreak = 0
    private var watchingCount: String? = null
    private val seen = LinkedHashSet<String>()

    fun accept(response: FeedResponse): LiveDanmakuEvent {
        cursor = response.cursor ?: cursor
        emptyStreak = if (response.feedCount == 0) (emptyStreak + 1).coerceAtMost(Int.MAX_VALUE - 1) else 0
        watchingCount = response.watchingCount
        val messages = response.comments.filter { seen.add(it.id) }
        val oldest = seen.iterator()
        repeat((seen.size - 4096).coerceAtLeast(0)) {
            oldest.next()
            oldest.remove()
        }
        return LiveDanmakuEvent(roomId, messages, watchingCount, cursor, response.pullCycleSeconds, emptyStreak,
            feedCount = response.feedCount, commentCount = response.comments.size)
    }

    fun failure() = LiveDanmakuEvent(roomId, emptyList(), watchingCount, cursor, 3, emptyStreak, "弹幕连接失败")
}
