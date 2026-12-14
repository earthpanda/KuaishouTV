package com.dongpiandi.kuaishoutv

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

private const val ROUTE_PROBE_TIMEOUT_MS = 850L
private const val ROUTE_PREFERENCE_MS = 90_000L
private val routeProbeClient = mediaHttpClient.newBuilder().callTimeout(ROUTE_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()

/** Selects the candidate order for one player. Its preference is updated on the main thread. */
internal class MediaRouteSelector {
    private var preferredHost: String? = null
    private var preferredUntil = 0L

    suspend fun order(urls: List<String>): List<String> {
        if (urls.size < 2) return urls
        val started = SystemClock.elapsedRealtime()
        val preferred = urls.singleOrNull { it.routeHost() == preferredHost }
        if (preferred != null && started < preferredUntil) {
            Log.i("KuaishouMediaProxy", "route mode=remembered candidates=${urls.size}")
            return listOf(preferred) + (urls - preferred)
        }

        val winner = coroutineScope {
            val probes = urls.take(3)
            val results = Channel<String?>(probes.size)
            val jobs = probes.map { candidate ->
                launch { results.send(candidate.takeIf { probeRoute(candidate) }) }
            }
            try {
                withTimeoutOrNull(ROUTE_PROBE_TIMEOUT_MS) {
                    repeat(probes.size) { results.receive()?.let { return@withTimeoutOrNull it } }
                    null
                }
            } finally {
                jobs.forEach { it.cancel() }
                results.cancel()
            }
        }
        Log.i("KuaishouMediaProxy", "route mode=${if (winner == null) "original" else "probe"} candidates=${urls.size} elapsedMs=${SystemClock.elapsedRealtime() - started}")
        return if (winner == null) urls else listOf(winner) + (urls - winner)
    }

    fun recordStart(url: String, elapsedMs: Long) {
        if (elapsedMs <= 1_500) {
            preferredHost = url.routeHost()
            preferredUntil = SystemClock.elapsedRealtime() + ROUTE_PREFERENCE_MS
        } else recordFailure(url)
    }

    fun recordFailure(url: String) {
        if (url.routeHost() == preferredHost) preferredUntil = 0
    }

    private fun String.routeHost() = toHttpUrlOrNull()?.host
}

private suspend fun probeRoute(rawUrl: String): Boolean {
    var url = rawUrl.toHttpUrlOrNull() ?: return false
    repeat(6) {
        if (!safeUpstream(url)) return false
        val result = routeProbeClient.newCall(mediaRequest(url, range = "bytes=0-1")).probe(url)
        if (result.readable) return true
        url = result.redirect ?: return false
    }
    return false
}

private data class ProbeResult(val readable: Boolean = false, val redirect: HttpUrl? = null)

private suspend fun Call.probe(url: HttpUrl): ProbeResult = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resume(ProbeResult())
        }

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use {
                    if (it.code in MEDIA_REDIRECT_CODES) {
                        ProbeResult(redirect = it.header("Location")?.let(url::resolve))
                    } else {
                        val type = it.header("Content-Type").orEmpty()
                        val partialStartsAtZero = it.header("Content-Range")?.startsWith("bytes 0-", ignoreCase = true) == true
                        val mediaResponse = (it.code == 200 || it.code == 206 && partialStartsAtZero) &&
                            !type.contains("json", ignoreCase = true) && !type.contains("html", ignoreCase = true)
                        ProbeResult(readable = mediaResponse && it.body?.source()?.request(1) == true)
                    }
                }
            } catch (_: IOException) {
                ProbeResult()
            }
            continuation.resume(result)
        }
    })
}
