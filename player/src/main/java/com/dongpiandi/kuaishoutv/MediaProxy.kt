package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.network.KUAISHOU_ORIGIN
import com.dongpiandi.kuaishoutv.network.KUAISHOU_UA
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.logging.Logger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Share only transport connections; credentials remain scoped to each request.
internal val mediaHttpClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
    .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
private val mediaResponseCleanup = Executors.newFixedThreadPool(2) { task ->
    Thread(task, "media-response-cleanup").apply { isDaemon = true }
}
private fun closeMediaResponse(response: okhttp3.Response) {
    mediaResponseCleanup.execute { runCatching { response.close() } }
}
private val mediaLogger = Logger.getLogger("KuaishouMediaProxy")
private const val PREFETCH_PREFIX_BYTES = 2 * 1024 * 1024

internal fun mediaRequest(url: HttpUrl, method: String = "GET",
    range: String? = null, ifRange: String? = null): Request {
    val builder = Request.Builder().url(url).header("Referer", KUAISHOU_ORIGIN)
        .header("User-Agent", KUAISHOU_UA)
        .header("Accept-Encoding", "identity")
    if (method == "HEAD") builder.head()
    range?.let { builder.header("Range", it) }
    ifRange?.let { builder.header("If-Range", it) }
    return builder.build()
}

internal val MEDIA_REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

/** One playback's loopback-only bridge. URLs and account cookies never leave this process. */
internal class MediaProxy(private val upstream: String,
    private val validateUpstream: (HttpUrl) -> Boolean = ::safeUpstream) : Closeable {
    private val server = ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4) }
    private val token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
    private val workers = Executors.newFixedThreadPool(3)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private class Route(val upstream: String) { @Volatile var resolved: HttpUrl? = null }
    private val routes = ConcurrentHashMap<String, Route>()
    private val routeIds = ConcurrentHashMap<String, String>()
    private val rootRoute = Route(upstream)
    private val client = mediaHttpClient
    private class Prefetched(val response: okhttp3.Response, val bytes: ByteArray)
    private val prefetchLock = Any()
    private var prefetchCall: Call? = null
    private var prefetchResponse: okhttp3.Response? = null
    private var prefetched: Prefetched? = null
    private var prefetchCancelled = false
    private var prefetchStarted = false
    private var prefetchPromoted = false
    private val prefetchDone = CountDownLatch(1)
    val url = "http://127.0.0.1:${server.localPort}/$token"
    @Volatile var upstreamFailureCode: Int? = null
        private set
    @Volatile private var closed = false

    init {
        Thread({
            while (!closed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                if (closed) { socket.close(); break }
                sockets.add(socket)
                try { workers.execute { serve(socket) } } catch (_: java.util.concurrent.RejectedExecutionException) { sockets.remove(socket); socket.close() }
            }
        }, "media-proxy-accept").apply { isDaemon = true; start() }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = socket.getInputStream().buffered()
            val output = socket.getOutputStream().buffered()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            val route = if (parts.size == 3 && parts[1] == "/$token") rootRoute
                else if (parts.size == 3 && parts[1].startsWith("/$token/")) routes[parts[1].substringAfterLast('/')]
                else null
            if (parts.size != 3 || parts[0] !in setOf("GET", "HEAD") || route == null) {
                writeError(output, 404); return
            }
            var total = requestLine.length
            var range: String? = null
            var ifRange: String? = null
            while (true) {
                val line = readLine(input) ?: return
                total += line.length
                if (total > 16_384) { writeError(output, 431); return }
                if (line.isEmpty()) break
                val index = line.indexOf(':')
                if (index <= 0) { writeError(output, 400); return }
                val name = line.substring(0, index).trim().lowercase()
                val value = line.substring(index + 1).trim()
                if (name == "range") range = value
                if (name == "if-range") ifRange = value
            }
            if (range != null && !range.matches(Regex("bytes=\\d*-\\d*"))) { writeError(output, 416); return }
            // A completed prefetch owns the original 200 response and its still-open
            // body. The player consumes that same response, so bytes cannot be spliced
            // across different representations or redirects.
            val eligible = route === rootRoute && parts[0] == "GET" && range == null && ifRange == null
            val waitForPrefetch = eligible && synchronized(prefetchLock) {
                prefetchStarted && prefetchPromoted && !prefetchCancelled && prefetched == null
            }
            if (waitForPrefetch) {
                val waitingSince = System.nanoTime()
                val finished = try { prefetchDone.await(1200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt(); return
                }
                mediaLogger.info("prefetch handoff waitedMs=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitingSince)} finished=$finished")
                if (!finished) cancelPrefixPreparation()
            }
            val cached = if (eligible) {
                synchronized(prefetchLock) { prefetched.also { prefetched = null } }
            } else null
            if (cached != null) {
                cached.response.use { response ->
                    writeMediaHeaders(output, response, 200)
                    output.write(cached.bytes)
                    output.flush()
                    mediaLogger.info("prefetch reused bytes=${cached.bytes.size}")
                    copyMedia(route, response, output, cached.bytes.size.toLong())
                    output.flush()
                }
                return
            }
            if (route === rootRoute && parts[0] == "GET" && (range != null || ifRange != null)) {
                // An arbitrary seek cannot consume a sequential prefetch stream.
                synchronized(prefetchLock) { prefetched.also { prefetched = null } }?.response?.close()
            }
            val response = fetch(route, parts[0], range, ifRange)
            response.use {
                val status = it.code
                if (status !in setOf(200, 206, 416)) {
                    upstreamFailureCode = status
                    mediaLogger.warning("upstream HTTP status=$status host=${it.request.url.host}")
                    writeError(output, 502); return
                }
                mediaLogger.info("upstream status=$status length=${it.body?.contentLength() ?: -1} ranged=${range != null} acceptsRanges=${it.header("Accept-Ranges").equals("bytes", ignoreCase = true)} validator=${it.header("ETag") != null || it.header("Last-Modified") != null} host=${it.request.url.host}")
                val isManifest = it.request.url.encodedPath.endsWith(".m3u8", ignoreCase = true) ||
                    it.header("Content-Type").orEmpty().let { type -> type.contains("mpegurl", ignoreCase = true) }
                if (isManifest && status == 200 && parts[0] == "GET") {
                    val body = it.body ?: throw IOException("empty playlist")
                    val text = body.byteStream().use { stream ->
                        val bytes = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            if (bytes.size() + count > 2 * 1024 * 1024) throw IOException("playlist too large")
                            bytes.write(buffer, 0, count)
                        }
                        bytes.toString("UTF-8")
                    }
                    val rewritten = rewritePlaylist(text, it.request.url).toByteArray(Charsets.UTF_8)
                    output.write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${rewritten.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.write(rewritten); output.flush(); return
                }
                writeMediaHeaders(output, it, status)
                if (parts[0] == "GET") copyMedia(route, it, output)
                output.flush()
            }
        } catch (e: IOException) {
            // The player can also close the socket during seek. Never log URLs or headers.
            if (!closed) mediaLogger.warning("stream interrupted: ${e.javaClass.simpleName}")
        } finally { sockets.remove(socket); try { socket.close() } catch (_: IOException) {} }
    }

    private fun writeMediaHeaders(output: java.io.OutputStream, response: okhttp3.Response, status: Int) {
        val reason = when (status) { 200 -> "OK"; 206 -> "Partial Content"; else -> "Range Not Satisfiable" }
        output.write("HTTP/1.1 $status $reason\r\nConnection: close\r\n".toByteArray(Charsets.US_ASCII))
        for (header in listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "ETag", "Last-Modified")) {
            response.header(header)?.takeIf { value -> value.none { ch -> ch == '\r' || ch == '\n' } }?.let { value ->
                output.write("$header: $value\r\n".toByteArray(Charsets.US_ASCII))
            }
        }
        output.write("\r\n".toByteArray(Charsets.US_ASCII))
    }

    private fun copyMedia(route: Route, initial: okhttp3.Response, output: java.io.OutputStream, alreadyReceived: Long = 0) {
        val body = initial.body ?: return
        val length = body.contentLength()
        val contentRange = initial.header("Content-Range")?.let {
            Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(it)
        }
        val start = when (initial.code) {
            200 -> 0L
            206 -> contentRange?.groupValues?.get(1)?.toLongOrNull()
            else -> null
        }
        val total = if (initial.code == 200) length else contentRange?.groupValues?.get(3)?.toLongOrNull()
        val strongEtag = initial.header("ETag")?.takeUnless { it.startsWith("W/", ignoreCase = true) }
        val validatorHeader = if (strongEtag != null) "ETag" else "Last-Modified"
        val validator = strongEtag ?: initial.header(validatorHeader)
        val canResume = start != null && length > 0 && total != null && total > 0 &&
            start <= total - length && validator != null &&
            (initial.code != 206 || contentRange?.groupValues?.get(2)?.toLongOrNull() == start + length - 1) &&
            (initial.code == 206 || initial.header("Accept-Ranges").equals("bytes", ignoreCase = true))
        val buffer = ByteArray(32 * 1024)
        val started = System.nanoTime()
        var received = alreadyReceived
        var retries = 0
        var retryCheckpoint = 0L
        var response = initial
        try {
            while (true) {
                val stream = response.body?.byteStream() ?: throw IOException("empty upstream body")
                var readFailure: IOException? = null
                while (true) {
                    val count = try { stream.read(buffer) } catch (e: IOException) {
                        readFailure = e
                        break
                    }
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    received += count
                    if (retries > 0 && received - retryCheckpoint >= 1024 * 1024) retries = 0
                }
                if (length < 0 || received == length) {
                    if (readFailure != null) throw readFailure
                    return
                }
                mediaLogger.warning("upstream interrupted type=${readFailure?.javaClass?.simpleName ?: "EOF"} bytes=$received expected=$length elapsedMs=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)}")
                if (!canResume || retries >= 2 || closed || received > length) throw readFailure ?: IOException("incomplete upstream body")
                retries++
                retryCheckpoint = received
                response.close()
                val nextStart = start + received
                val end = start + length - 1
                val next = fetch(route, "GET", "bytes=$nextStart-$end", validator)
                val resumedRange = next.header("Content-Range")?.let {
                    Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(it)
                }
                if (next.code != 206 || resumedRange?.groupValues?.get(1)?.toLongOrNull() != nextStart ||
                    resumedRange.groupValues[2].toLongOrNull() != end || resumedRange.groupValues[3].toLongOrNull() != total ||
                    next.body?.contentLength() != length - received || next.header(validatorHeader) != validator) {
                    next.close()
                    throw IOException("upstream cannot safely resume")
                }
                mediaLogger.info("upstream resumed bytes=$received attempt=$retries")
                response = next
            }
        } finally {
            if (response !== initial) response.close()
        }
    }

    private fun fetch(route: Route, method: String, range: String?, ifRange: String?, registerCall: ((Call) -> Unit)? = null): okhttp3.Response {
        var current = route.resolved ?: route.upstream.toHttpUrlOrNull() ?: throw IOException("invalid URL")
        for (step in 0..5) {
            if (!validateUpstream(current)) throw IOException("invalid upstream")
            val call = client.newCall(mediaRequest(current, method, range, ifRange)); calls.add(call)
            registerCall?.invoke(call)
            val response = try { call.execute() } finally { calls.remove(call) }
            if (response.code !in MEDIA_REDIRECT_CODES) {
                if (response.isSuccessful) route.resolved = current
                return response
            }
            val next = response.header("Location")?.let(current::resolve)
            response.close()
            current = next ?: throw IOException("invalid redirect")
        }
        throw IOException("too many redirects")
    }

    fun beginPrefixPreparation() = synchronized(prefetchLock) { prefetchStarted = true }

    fun promotePrefixPreparation() = synchronized(prefetchLock) { prefetchPromoted = true }

    /** Retains a bounded prefix and the same upstream response for the next playback. */
    fun preparePrefix(): Boolean {
        var response: okhttp3.Response? = null
        try {
            val upstreamResponse = fetch(rootRoute, "GET", null, null) { call ->
                synchronized(prefetchLock) {
                    if (prefetchCancelled || closed) call.cancel() else prefetchCall = call
                }
            }
            response = upstreamResponse
            val body = upstreamResponse.body ?: return false
            val length = body.contentLength()
            val isManifest = upstreamResponse.request.url.encodedPath.endsWith(".m3u8", ignoreCase = true) ||
                upstreamResponse.header("Content-Type").orEmpty().contains("mpegurl", ignoreCase = true)
            if (upstreamResponse.code != 200 || length <= 0 || isManifest) return false
            synchronized(prefetchLock) {
                if (prefetchCancelled || closed) return false
                prefetchResponse = upstreamResponse
            }
            val target = minOf(length, PREFETCH_PREFIX_BYTES.toLong()).toInt()
            val bytes = ByteArray(target)
            val stream = body.byteStream()
            var count = 0
            while (count < target && !synchronized(prefetchLock) { prefetchPromoted }) {
                val read = stream.read(bytes, count, target - count)
                if (read <= 0) break
                count += read
            }
            synchronized(prefetchLock) {
                if (prefetchCancelled || closed) return false
                prefetched = Prefetched(upstreamResponse, if (count == target) bytes else bytes.copyOf(count))
                prefetchCall = null
                prefetchResponse = null
                response = null // Ownership passes to the foreground request.
            }
            mediaLogger.info("prefetch ready bytes=$count")
            return count > 0
        } catch (_: IOException) {
            return false
        } finally {
            synchronized(prefetchLock) { prefetchCall = null; prefetchResponse = null }
            response?.close()
            prefetchDone.countDown()
        }
    }

    fun cancelPrefixPreparation() {
        val pending: Pair<Call?, okhttp3.Response?> = synchronized(prefetchLock) {
            if (prefetched != null) return
            prefetchCancelled = true
            prefetchCall to prefetchResponse
        }
        pending.first?.cancel()
        pending.second?.let(::closeMediaResponse)
        prefetchDone.countDown()
    }

    private fun rewritePlaylist(content: String, base: HttpUrl): String {
        if (!content.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U")) throw IOException("invalid playlist")
        fun local(raw: String): String {
            val remote = base.resolve(raw) ?: throw IOException("invalid playlist URL")
            if (!validateUpstream(remote)) throw IOException("invalid playlist URL")
            val key = remote.toString()
            val routeId = routeIds[key] ?: synchronized(routeIds) {
                routeIds[key] ?: run {
                    if (routes.size >= 10_000) throw IOException("playlist too large")
                    val id = UUID.randomUUID().toString().replace("-", "")
                    routes[id] = Route(key); routeIds[key] = id; id
                }
            }
            return "$url/$routeId"
        }
        val uriAttribute = Regex("URI=\"([^\"]+)\"")
        return content.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> uriAttribute.replace(line) { match -> "URI=\"${local(match.groupValues[1])}\"" }
                else -> local(trimmed)
            }
        }
    }

    override fun close() {
        closed = true
        val pending = synchronized(prefetchLock) {
            prefetchCancelled = true
            val all = listOfNotNull(prefetchResponse, prefetched?.response)
            prefetchResponse = null; prefetched = null
            prefetchCall to all
        }
        pending.first?.cancel()
        pending.second.forEach(::closeMediaResponse)
        prefetchDone.countDown()
        try { server.close() } catch (_: IOException) {}
        calls.forEach { it.cancel() }
        sockets.forEach { try { it.close() } catch (_: IOException) {} }
        workers.shutdownNow()
    }

    private fun readLine(input: java.io.InputStream): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() <= 8192) {
            val b = input.read()
            if (b < 0) return null
            if (b == 10) return bytes.toString("US-ASCII").trimEnd('\r')
            bytes.write(b)
        }
        throw IOException("header too large")
    }
    private fun writeError(output: java.io.OutputStream, status: Int) {
        output.write("HTTP/1.1 $status Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)); output.flush()
    }
}

internal fun safeUpstream(url: HttpUrl): Boolean = url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
    url.host != "localhost" && !url.host.endsWith(".localhost") && !url.host.contains(':') && !url.host.matches(Regex("[0-9.]+"))
