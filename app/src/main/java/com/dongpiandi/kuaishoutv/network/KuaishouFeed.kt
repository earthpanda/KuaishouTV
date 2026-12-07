package com.dongpiandi.kuaishoutv.network

import com.dongpiandi.kuaishoutv.model.ShortVideo
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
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
internal class FeedRequestTimeoutException : IOException("列表请求超时，请稍后重试")

internal class KuaishouFeed {
    private val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

    suspend fun recommendations(page: Int): List<ShortVideo> {
        val payload = buildJsonObject {
            put("operationName", "visionNewRecoFeed")
            put("query", FEED_QUERY)
            put("variables", buildJsonObject { put("page", page.toString()) })
        }
        val request = Request.Builder()
            .url("${KUAISHOU_ORIGIN}graphql")
            .header("Referer", KUAISHOU_ORIGIN)
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val body = try {
            client.newCall(request).awaitBody()
        } catch (_: InterruptedIOException) {
            throw FeedRequestTimeoutException()
        }
        return parseRecommendations(body)
    }
}

internal fun parseRecommendations(body: String): List<ShortVideo> {
    val root = Json.parseToJsonElement(body) as? JsonObject
    val page = root?.obj("data")?.obj("visionNewRecoFeed")
        ?: throw IOException("快手暂时无法提供推荐，请稍后重试")
    if (page.number("result") != 1L) throw IOException("快手推荐请求失败，请稍后重试")
    val feeds = page["feeds"] as? JsonArray ?: throw IOException("快手推荐响应缺少视频列表")
    val videos = feeds.mapNotNull { element ->
        val feed = element as? JsonObject ?: return@mapNotNull null
        val photo = feed.obj("photo") ?: return@mapNotNull null
        val author = feed.obj("author")
        val id = photo.text("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val url = photo.text("photoUrl")?.toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return@mapNotNull null
        val ratio = (photo["videoRatio"] as? JsonPrimitive)?.doubleOrNull
        val (width, height) = when {
            ratio == null || !ratio.isFinite() || ratio <= 0 -> 0 to 0
            ratio >= 1 -> 1080 to (1080 / ratio).roundToInt().coerceAtLeast(1)
            else -> (1080 * ratio).roundToInt().coerceAtLeast(1) to 1080
        }
        ShortVideo(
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
    }.distinctBy(ShortVideo::id)
    if (feeds.isNotEmpty() && videos.isEmpty()) throw IOException("快手暂未返回可播放的视频，请稍后重试")
    return videos
}

private suspend fun Call.awaitBody(): String = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWith(Result.failure(e))
        }

        override fun onResponse(call: Call, response: Response) {
            continuation.resumeWith(runCatching {
                response.use {
                    if (!it.isSuccessful) throw IOException("快手请求失败（HTTP ${it.code}）")
                    it.body?.string() ?: throw IOException("快手返回了空响应")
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
