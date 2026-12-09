package com.dongpiandi.kuaishoutv.network

import com.dongpiandi.kuaishoutv.model.ShortVideo
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal const val KUAISHOU_ORIGIN = "https://www.kuaishou.com/"

// Kuaishou's GraphQL rejects the default okhttp UA: without a browser UA the service
// answers data.visionNewRecoFeed = null ("Cannot read property 'map' of undefined").
internal const val KUAISHOU_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

internal class FeedRequestTimeoutException : IOException("快手视频列表请求超时")

internal class RecommendationPageEndedException(val result: Long) : IOException("快手推荐页返回 result=$result")

internal class KuaishouFeed {

    private val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

    /** Anonymous-friendly recommendation feed (page based). */
    suspend fun recommendations(page: Int, useCookie: Boolean = true): List<ShortVideo> {
        android.util.Log.i("KuaishouFeed", "reco page=$page public=${!useCookie}")
        try {
            val body = postFeed("visionNewRecoFeed", FEED_QUERY, buildJsonObject { put("page", page.toString()) }, useCookie)
            val payload = parseFeedPage(body, "visionNewRecoFeed")
            val videos = payload.videos()
            val rawCount = (payload["feeds"] as JsonArray).size
            android.util.Log.i("KuaishouFeed", "reco page=$page raw=$rawCount playable=${videos.size}")
            return videos
        } catch (error: IOException) {
            android.util.Log.w("KuaishouFeed", "reco page=$page failed=${error.javaClass.simpleName}")
            throw error
        }
    }

    suspend fun publicProfile(userId: String): JsonObject? {
        val body = postFeed("visionProfile", PROFILE_QUERY, buildJsonObject { put("userId", userId) })
        val profile = (Json.parseToJsonElement(body) as? JsonObject)?.obj("data")?.obj("visionProfile")
        val account = profile?.obj("userProfile")?.obj("profile")
        android.util.Log.i("KuaishouLogin", "visionProfile HTTP=200 result=${profile?.number("result")} fields=${account?.keys}")
        return account
    }

    private suspend fun postFeed(operation: String, query: String, variables: JsonObject, useCookie: Boolean = true): String {
        val payload = buildJsonObject {
            put("operationName", operation)
            put("query", query)
            put("variables", variables)
        }
        val request = Request.Builder()
            .url("${KUAISHOU_ORIGIN}graphql")
            .header("User-Agent", KUAISHOU_UA)
            .header("Referer", KUAISHOU_ORIGIN)
            .header("Origin", KUAISHOU_ORIGIN.trimEnd('/'))
            .header("Accept", "application/json")
            .apply {
                if (useCookie) KuaishouSession.wwwCookieHeader().takeIf { it.isNotBlank() }?.let { header("Cookie", it) }
            }
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            client.newCall(request).awaitBody()
        } catch (error: IOException) {
            if (error !is InterruptedIOException) throw error
            throw FeedRequestTimeoutException()
        }
    }
}

internal fun parseFeed(body: String, key: String): List<ShortVideo> = parseFeedPage(body, key).videos()

private fun parseFeedPage(body: String, key: String): JsonObject {
    val root = Json.parseToJsonElement(body) as? JsonObject
        ?: throw IOException("$key: response is not a JSON object")
    val errors = (root["errors"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val code = errors.firstOrNull()?.obj("extensions")?.text("code")
    val page = root.obj("data")?.obj(key)
        ?: throw IOException(if (code == null) "快手未返回视频列表" else "快手返回 $code")
    val result = page.number("result")
    if (result != 1L) {
        if (key == "visionNewRecoFeed" && result != null) throw RecommendationPageEndedException(result)
        throw IOException("$key: request failed (result=$result)")
    }
    return page
}

private fun JsonObject.videos(): List<ShortVideo> {
    val feeds = this["feeds"] as? JsonArray ?: throw IOException("快手未返回 feeds")
    val videos = feeds.mapNotNull { element -> element.toShortVideo() }
    if (feeds.isNotEmpty() && videos.isEmpty()) throw IOException("快手未返回可播放的视频")
    return videos
}

internal fun parseRecommendations(body: String): List<ShortVideo> = parseFeed(body, "visionNewRecoFeed")

private fun kotlinx.serialization.json.JsonElement.toShortVideo(): ShortVideo? {
    val feed = this as? JsonObject ?: return null
    val photo = feed.obj("photo") ?: return null
    val author = feed.obj("author")
    val id = photo.text("id")?.takeIf(String::isNotBlank) ?: return null
    val url = photo.text("photoUrl")?.toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return null
    val ratio = (photo["videoRatio"] as? JsonPrimitive)?.doubleOrNull
    val (width, height) = when {
        ratio == null || !ratio.isFinite() || ratio <= 0 -> 0 to 0
        ratio >= 1 -> 1080 to (1080 / ratio).roundToInt().coerceAtLeast(1)
        else -> (1080 * ratio).roundToInt().coerceAtLeast(1) to 1080
    }
    return ShortVideo(
        id = id,
        description = photo.text("caption").orEmpty(),
        authorName = author?.text("name").orEmpty(),
        authorSecUid = author?.text("id").orEmpty(),
        authorAvatarUrl = author?.text("headerUrl"),
        playUrls = listOf(url.toString()),
        coverUrl = photo.text("coverUrl"),
        videoWidth = width,
        videoHeight = height,
        durationMs = photo.number("duration") ?: 0L,
        likeCount = photo.number("likeCount") ?: 0L,
        commentCount = 0L,
    )
}

internal suspend fun Call.awaitBody(): String = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (!continuation.isActive) {
                response.close()
                return
            }
            continuation.resumeWith(runCatching {
                response.use {
                    if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                    it.body?.string() ?: throw IOException("empty response body")
                }
            })
        }
    })
}

private fun JsonObject.obj(name: String) = this[name] as? JsonObject
private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.longOrNull

private val FEED_QUERY = """
    query visionNewRecoFeed(${'$'}page: String) {
      visionNewRecoFeed(page: ${'$'}page) {
        result
        feeds {
          photo {
            ... on PhotoEntity {
              id caption duration coverUrl photoUrl videoRatio likeCount
            }
          }
          author { id name headerUrl }
        }
      }
    }
""".trimIndent()

private val PROFILE_QUERY = """
    query visionProfile(${'$'}userId: String) {
      visionProfile(userId: ${'$'}userId) {
        result
        userProfile { profile { user_id user_name headurl } }
      }
    }
""".trimIndent()
