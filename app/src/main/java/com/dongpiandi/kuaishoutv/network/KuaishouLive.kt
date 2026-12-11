package com.dongpiandi.kuaishoutv.network

import com.dongpiandi.kuaishoutv.model.LiveCategory
import com.dongpiandi.kuaishoutv.model.LiveCategoryPage
import com.dongpiandi.kuaishoutv.model.LiveFailureKind
import com.dongpiandi.kuaishoutv.model.LivePlayback
import com.dongpiandi.kuaishoutv.model.LiveQuality
import com.dongpiandi.kuaishoutv.model.LiveResolutionException
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.LiveRoomPage
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger
import java.util.Collections
import java.util.LinkedHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal const val KUAISHOU_LIVE_ORIGIN = "https://live.kuaishou.com/"

internal class KuaishouLive {
    private val origin = KUAISHOU_LIVE_ORIGIN.toHttpUrl()
    private val client = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).build()
    private val requests = Semaphore(2, true)
    private val cooldownUntil = AtomicLong()
    private val streamCache = ConcurrentHashMap<String, CachedStreams>()
    private val roomListings = Collections.synchronizedMap(object : LinkedHashMap<String, Listing>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Listing>?) = size > 512
    })
    private val logger = Logger.getLogger("KuaishouLive")

    suspend fun rooms(): List<LiveRoom> = withContext(Dispatchers.IO) {
        val listing = Listing("home/list", emptyList())
        parseRooms(loadEntries(listing), listing)
    }

    suspend fun categories(): List<LiveCategory> = withContext(Dispatchers.IO) {
        parseLiveCategories(data("home/category"))
    }

    suspend fun categoryRooms(gameId: String, cursor: String?): LiveCategoryPage =
        withContext(Dispatchers.IO) {
            // PureLive TV uses the game board for IDs shorter than seven digits.
            val common = arrayOf("gameId" to gameId, "filterType" to "0", "pageSize" to "20")
            val numbered = gameId.length < 7
            val page = cursor?.toIntOrNull()?.takeIf { it > 0 } ?: 1
            val listing = if (numbered) {
                Listing("gameboard/list", common.toList() + ("page" to page.toString()))
            } else {
                val position = if (cursor == null) "page" to "1" else "cursor" to cursor
                Listing("non-gameboard/list", common.toList() + position)
            }
            val result = data(listing.path, *listing.params.toTypedArray())
            val rooms = parseRooms(result.objects("list"), listing)
            val next = if (result.text("hasMore") != "true" || rooms.isEmpty()) null
                else if (numbered) (page + 1).toString()
                else result.text("cursor")?.takeIf { it.isNotBlank() && it != cursor && it != "no_more" }
            LiveCategoryPage(rooms, next)
        }

    suspend fun hotRooms(page: Int): LiveRoomPage = withContext(Dispatchers.IO) {
        val listing = Listing("hot/list", listOf("type" to "HOT", "filterType" to "0", "page" to page.toString(),
            "pageSize" to "24", "cursor" to ""))
        val result = data(listing.path, *listing.params.toTypedArray())
        val rooms = parseRooms(result.objects("list"), listing)
        LiveRoomPage(rooms, page.toLong(), rooms.isNotEmpty() && result.text("hasMore") == "true")
    }

    suspend fun resolve(room: LiveRoom, forceRefresh: Boolean = false, candidateIndex: Int = 0): LivePlayback =
        withContext(Dispatchers.IO) {
            require(candidateIndex >= 0)
            val now = System.currentTimeMillis()
            val cached = streamCache[room.id]
            val cachedStreams = cached?.validStreams(now).orEmpty()
            val authorId = room.webRid.takeIf { it.isNotBlank() && it != room.id }
            val needsRoomPage = forceRefresh || cachedStreams.isEmpty()
            var httpCode: Int? = null
            fun log(candidates: Int, failure: LiveResolutionException? = null) {
                val reason = failure?.cause?.javaClass?.simpleName ?: failure?.javaClass?.simpleName ?: "none"
                logger.info("live parse room=${room.id} author=${authorId ?: "-"} candidates=$candidates " +
                    "http=${failure?.httpCode ?: httpCode ?: "none"} reason=$reason kind=${failure?.kind ?: "success"} " +
                    "host=${origin.host}")
            }
            val streams = if (authorId != null && needsRoomPage) {
                try {
                    val entry = loadRoom(authorId) { httpCode = it }
                    val refreshed = entry.validStreams(System.currentTimeMillis())
                    if (refreshed.isEmpty()) {
                        throw LiveResolutionException(LiveFailureKind.NO_CANDIDATES, httpCode, roomRefreshFailed = true,
                            cause = NoLiveCandidatesException())
                    }
                    streamCache[room.id] = entry
                    refreshed
                } catch (error: LiveResolutionException) {
                    log(0, error)
                    if (error.kind == LiveFailureKind.OFFLINE || error.httpCode in listOf(403, 429)) throw error
                    val fallback = try {
                        refreshFromListing(room)
                    } catch (listingError: LiveHttpException) {
                        if (listingError.code == 403 || listingError.code == 429) {
                            val failure = LiveResolutionException(LiveFailureKind.NETWORK, listingError.code,
                                roomRefreshFailed = true, cause = listingError)
                            log(0, failure)
                            throw failure
                        }
                        emptyList()
                    } catch (_: IOException) {
                        emptyList()
                    } catch (_: IllegalArgumentException) {
                        emptyList()
                    }
                    if (fallback.isEmpty()) throw error
                    httpCode = 200
                    fallback
                }
            } else if (forceRefresh) {
                emptyList()
            } else {
                cachedStreams
            }
            val index = candidateIndex.takeIf { it in streams.indices } ?: 0
            val source = streams.getOrNull(index) ?: run {
                val error = LiveResolutionException(LiveFailureKind.NO_CANDIDATES, httpCode, cause = NoLiveCandidatesException())
                log(0, error)
                throw error
            }
            log(streams.size)
            LivePlayback(room.id, source.url, room.title, room.ownerName, streams.map { it.quality }, index)
        }

    private fun loadRoom(authorId: String, onHttpStatus: (Int) -> Unit): CachedStreams {
        val url = origin.newBuilder().addPathSegment("u").addPathSegment(authorId).build()
        var status: Int? = null
        val html = try {
            httpGet(url, "text/html,application/xhtml+xml", referer = url.toString()) { code ->
                status = code
                onHttpStatus(code)
            }
        } catch (error: IOException) {
            val kind = if (status == null || status == 401 || status == 403 || status == 408 || status == 429 || status >= 500) {
                LiveFailureKind.NETWORK
            } else LiveFailureKind.NO_CANDIDATES
            throw LiveResolutionException(kind, status, roomRefreshFailed = true, cause = error)
        }
        val streams = try {
            parseRoomPageStreams(html, authorId)
        } catch (error: RoomOfflineException) {
            throw LiveResolutionException(LiveFailureKind.OFFLINE, status, cause = error)
        } catch (error: IllegalArgumentException) {
            throw LiveResolutionException(LiveFailureKind.NO_CANDIDATES, status, roomRefreshFailed = true, cause = error)
        }
        if (streams.isEmpty()) {
            throw LiveResolutionException(LiveFailureKind.NO_CANDIDATES, status, roomRefreshFailed = true,
                cause = NoLiveCandidatesException())
        }
        return CachedStreams(streams, System.currentTimeMillis(), fromRoomPage = true)
    }

    private data class Listing(val path: String, val params: List<Pair<String, String>>)

    private fun loadEntries(listing: Listing): List<JsonObject> {
        val path = listing.path
        val list = data(path, *listing.params.toTypedArray()).objects("list")
        return if (path == "home/list") {
            list.flatMap { section -> section.objects("gameLiveInfo").flatMap { it.objects("liveInfo") } }
        } else list
    }

    private fun refreshFromListing(room: LiveRoom): List<StreamCandidate> {
        val listing = roomListings[room.id] ?: Listing("home/list", emptyList())
        val entry = loadEntries(listing).firstOrNull { it.text("id") == room.id } ?: return emptyList()
        val now = System.currentTimeMillis()
        val cache = CachedStreams(parseLiveStreamCandidates(entry), now, fromRoomPage = false)
        return cache.validStreams(now).also { if (it.isNotEmpty()) streamCache[room.id] = cache }
    }

    private fun parseRooms(objects: List<JsonObject>, listing: Listing): List<LiveRoom> {
        val now = System.currentTimeMillis()
        streamCache.entries.removeIf { it.value.validStreams(now).isEmpty() }
        return objects.mapNotNull { entry ->
            val id = entry.text("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            roomListings[id] = listing
            val author = entry.obj("author")
            val owner = author?.text("name").orEmpty()
            val streams = parseLiveStreamCandidates(entry)
            if (streams.isNotEmpty()) {
                streamCache.compute(id) { _, previous ->
                    if (previous?.fromRoomPage == true && previous.validStreams(now).isNotEmpty()) previous
                    else CachedStreams(streams, now, fromRoomPage = false)
                }
            }
            LiveRoom(id, author?.text("id").orEmpty(),
                entry.text("caption").orEmpty().ifBlank { owner.ifBlank { "快手直播 $id" } },
                owner, author?.text("avatar") ?: author?.text("headerUrl") ?: author?.text("portrait"),
                entry.text("poster"), formatViewers(entry.number("watchingCount")))
        }.distinctBy(LiveRoom::id)
    }

    private fun data(path: String, vararg params: Pair<String, String>): JsonObject {
        val builder = origin.newBuilder().addPathSegments("live_api/$path")
        params.forEach { (name, value) -> builder.addQueryParameter(name, value) }
        return (Json.parseToJsonElement(httpGet(builder.build(), "application/json")) as? JsonObject)
            ?.obj("data") ?: throw IOException("快手直播列表数据缺失")
    }

    private fun httpGet(url: HttpUrl, accept: String, referer: String = KUAISHOU_LIVE_ORIGIN, onHttpStatus: (Int) -> Unit = {}): String {
        val request = Request.Builder().url(url).header("User-Agent", KUAISHOU_UA)
            .header("Referer", referer).header("Accept", accept)
            .apply { KuaishouSession.liveCookieHeader(url.toString()).takeIf { it.isNotBlank() }?.let { header("Cookie", it) } }
            .build()
        requests.acquire()
        try {
            if (android.os.SystemClock.elapsedRealtime() < cooldownUntil.get()) {
                onHttpStatus(429)
                throw LiveHttpException(429)
            }
            return client.newCall(request).execute().use { response ->
                onHttpStatus(response.code)
                if (response.code == 403 || response.code == 429) {
                    val waitSeconds = (response.header("Retry-After")?.toLongOrNull() ?: 5L).coerceIn(5L, 86_400L)
                    val until = android.os.SystemClock.elapsedRealtime() + waitSeconds * 1_000L
                    cooldownUntil.accumulateAndGet(until, ::maxOf)
                }
                if (!response.isSuccessful) throw LiveHttpException(response.code)
                response.body?.string() ?: throw IOException("快手直播接口返回空响应")
            }
        } finally {
            requests.release()
        }
    }

    private fun formatViewers(count: Long?): String = when {
        count == null || count <= 0 -> ""
        count >= 10000 -> String.format("%.1f万", count / 10000.0)
        else -> count.toString()
    }

    private data class CachedStreams(val streams: List<StreamCandidate>, val receivedAt: Long, val fromRoomPage: Boolean) {
        fun validStreams(now: Long): List<StreamCandidate> {
            if (now - receivedAt >= 120_000L) return emptyList()
            return streams.filter { stream ->
                val expiry = stream.url.toHttpUrlOrNull()?.queryParameter("txTime")?.toLongOrNull(16)
                expiry == null || expiry > now / 1000 + 20
            }
        }
    }
}

internal fun parseLiveCategories(data: JsonObject): List<LiveCategory> =
    data.objects("list").flatMap { it.objects("gameInfos") }
        .sortedByDescending { it.number("roomCount") ?: 0 }
        .mapNotNull { game ->
            val id = game.text("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val name = game.text("name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            LiveCategory(id, name)
        }.distinctBy(LiveCategory::id)

internal class RoomOfflineException : IOException("房间已下播")
private class NoLiveCandidatesException : IOException("直播流解析失败（0 候选）")
private class LiveHttpException(val code: Int) : IOException("快手直播请求失败（HTTP $code）")

internal fun parseRoomPageStreams(html: String, authorId: String): List<StreamCandidate> {
    val entries = parseInitialState(html).obj("liveroom")?.objects("playList").orEmpty()
    val room = entries.firstOrNull { it.obj("author")?.text("id") == authorId }
        ?: entries.singleOrNull()?.takeIf { it.obj("author")?.text("id").isNullOrBlank() }
        ?: throw IllegalArgumentException("快手直播房间数据缺失或主播不匹配")
    val stream = room.obj("liveStream")
    val candidates = stream?.let(::parseLiveStreamCandidates).orEmpty()
    val flags = listOfNotNull(room.text("isLiving"), room.text("living")).map(String::lowercase)
    val offline = flags.none { it == "true" || it == "1" } && flags.any { it == "false" || it == "0" }
    if (offline && candidates.isEmpty() && stream?.text("id").isNullOrBlank() &&
        room.obj("author")?.text("id") == authorId) {
        throw RoomOfflineException()
    }
    return candidates
}

private val initialStateStart = Regex("""window\.__INITIAL_STATE__\s*=\s*""")
private val scriptToken = Regex(""""(?:[^"\\]++|\\.)*"|\bundefined\b|;|</script\s*>""")

internal fun parseInitialState(html: String): JsonObject {
    val start = initialStateStart.find(html)?.range?.last?.plus(1)
        ?: throw IllegalArgumentException("缺少直播房间状态")
    var cursor = start
    val state = buildString {
        for (token in scriptToken.findAll(html, start)) {
            append(html, cursor, token.range.first)
            if (token.value == ";" || token.value.startsWith("</script")) return@buildString
            append(if (token.value == "undefined") "null" else token.value)
            cursor = token.range.last + 1
        }
        append(html, cursor, html.length)
    }
    return Json.parseToJsonElement(state) as? JsonObject
        ?: throw IllegalArgumentException("直播房间状态无效")
}

internal fun parseLiveStreamUrls(stream: JsonObject): List<String> = parseLiveStreamCandidates(stream).map { it.url }

private fun parseLiveStreamCandidates(stream: JsonObject): List<StreamCandidate> {
    val found = mutableListOf<StreamCandidate>()
    fun add(raw: String?, hevc: Boolean, representation: JsonObject? = null) {
        val url = raw?.toHttpUrlOrNull() ?: return
        val priority = when {
            url.encodedPath.endsWith(".m3u8", ignoreCase = true) -> 0
            hevc || url.encodedPath.contains("hevc", ignoreCase = true) ||
                url.encodedPath.contains("h265", ignoreCase = true) -> 2
            else -> 1
        }
        val bitrate = representation?.number("bitrate")?.takeIf { it > 0 }
        val name = representation?.text("name")?.takeIf(String::isNotBlank)
            ?: when (representation?.text("qualityType")) {
                "STANDARD" -> "标清"
                "HIGH" -> "高清"
                "SUPER" -> "超清"
                "BLUE_RAY" -> "蓝光"
                else -> "直播线路"
            }
        val format = when (priority) {
            0 -> "HLS"
            2 -> "HEVC"
            else -> "FLV"
        }
        val quality = LiveQuality(name, bitrate, format)
        found += StreamCandidate(raw, priority, bitrate ?: representation?.number("level") ?: 0, quality)
    }
    fun parseDescriptor(descriptor: JsonObject, hevc: Boolean) {
        val sets = listOfNotNull(descriptor.obj("adaptationSet")) + descriptor.objects("adaptationSets")
        for (set in sets.ifEmpty { listOf(descriptor) }) {
            val representations = set.objects("representation") + set.objects("representations")
            for (item in representations.ifEmpty { listOf(set) }) {
                add(item.text("url"), hevc, item)
            }
        }
    }
    add(stream.text("hlsPlayUrl"), false)
    val descriptors = when (val playUrls = stream["playUrls"]) {
        is JsonArray -> playUrls.filterIsInstance<JsonObject>()
        is JsonObject -> listOf(playUrls)
        else -> emptyList()
    }
    for (descriptor in descriptors) {
        parseDescriptor(descriptor, false)
        for (codec in listOf("h264", "avc", "hevc", "h265")) {
            val hevc = codec == "hevc" || codec == "h265"
            descriptor.obj(codec)?.let { parseDescriptor(it, hevc) }
            descriptor.objects(codec).forEach { parseDescriptor(it, hevc) }
        }
    }
    return found.sortedWith(compareBy<StreamCandidate> { it.priority }.thenByDescending { it.bitrate })
        .distinctBy { it.url }
}

internal data class StreamCandidate(val url: String, val priority: Int, val bitrate: Long, val quality: LiveQuality)
private fun JsonObject.obj(name: String) = this[name] as? JsonObject
private fun JsonObject.objects(name: String) = (this[name] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.longOrNull
