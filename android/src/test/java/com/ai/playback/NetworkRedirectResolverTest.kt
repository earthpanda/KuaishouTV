package com.ai.playback

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private class TestServer : AutoCloseable {
    private val socket = ServerSocket(0)
    val base = "http://127.0.0.1:${socket.localPort}"
    val requests = mutableListOf<String>()
    val lastRange = AtomicReference<String?>()
    val started = CountDownLatch(1)
    val unblock = CountDownLatch(1)
    private val worker = thread(isDaemon = true) {
        try {
            while (!socket.isClosed) {
                val client = socket.accept()
                thread(isDaemon = true) {
                    client.use {
                        val reader = it.getInputStream().bufferedReader()
                        val path = reader.readLine().split(" ")[1]
                        synchronized(requests) { requests.add(path) }
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) lastRange.set(line.substringAfter(":").trim())
                        }
                        val (status, location) = when {
                            path == "/start" -> 302 to "/video?token=a%2Fb&n=1&n=2"
                            path == "/scheme" -> 302 to "file:///tmp/video"
                            path == "/host" -> 302 to "http://localhost:${socket.localPort}/target"
                            path == "/loop" -> 302 to "/loop"
                            path.startsWith("/chain?") -> 302 to "/chain?${path.substringAfter("?").toInt() + 1}"
                            path == "/missing" -> 404 to null
                            else -> 200 to null
                        }
                        if (path == "/blocked") { started.countDown(); unblock.await(3, TimeUnit.SECONDS) }
                        val header = "HTTP/1.1 $status Test\r\n" +
                            (location?.let { destination -> "Location: $destination\r\n" } ?: "") +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n"
                        try { it.getOutputStream().write(header.toByteArray(Charsets.US_ASCII)) } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: SocketException) { /* closed by owner */ }
    }
    override fun close() { unblock.countDown(); socket.close(); worker.join(2000) }
}

class NetworkRedirectResolverTest {
    @Test fun relativeRedirectPreservesEscapedQueryAndRequestsOnlyOneByte() = TestServer().use { s ->
        val result = runBlocking { RedirectRequest.resolve("${s.base}/start") { true } }
        assertEquals(NetworkRedirectResult.Resolved("${s.base}/video?token=a%2Fb&n=1&n=2"), result)
        assertEquals("bytes=0-0", s.lastRange.get())
        assertFalse(result.toString().contains("token"))
    }

    @Test fun rejectedHostsDoNotReceiveRequestsAndBadSchemesAreRejected() = TestServer().use { s ->
        assertEquals(NetworkRedirectFailure.INVALID_URI,
            (runBlocking { RedirectRequest.resolve("${s.base}/start") { false } } as NetworkRedirectResult.Failed).reason)
        assertEquals(NetworkRedirectFailure.INVALID_URI,
            (runBlocking { RedirectRequest.resolve("file:///tmp/a") { true } } as NetworkRedirectResult.Failed).reason)
        assertTrue(synchronized(s.requests) { s.requests.isEmpty() })
    }

    @Test fun redirectToInvalidSchemeOrUnapprovedHostIsRejected() = TestServer().use { s ->
        for (path in listOf("scheme", "host")) {
            val result = runBlocking { RedirectRequest.resolve("${s.base}/$path") { it == "127.0.0.1" } }
            assertEquals(NetworkRedirectFailure.REDIRECT_REJECTED, (result as NetworkRedirectResult.Failed).reason)
        }
        assertFalse(synchronized(s.requests) { s.requests.any { it == "/target" } })
    }

    @Test fun loopsLimitAndHttpFailuresAreDistinct() = TestServer().use { s ->
        assertEquals(NetworkRedirectFailure.REDIRECT_REJECTED,
            (runBlocking { RedirectRequest.resolve("${s.base}/loop") { true } } as NetworkRedirectResult.Failed).reason)
        assertEquals(NetworkRedirectFailure.TOO_MANY_REDIRECTS,
            (runBlocking { RedirectRequest.resolve("${s.base}/chain?0") { true } } as NetworkRedirectResult.Failed).reason)
        assertEquals(NetworkRedirectResult.Failed(NetworkRedirectFailure.HTTP_ERROR, 404),
            runBlocking { RedirectRequest.resolve("${s.base}/missing") { true } })
    }

    @Test fun cancellationDoesNotPublishAStaleResolution() = TestServer().use { s ->
        runBlocking {
            val task = async(Dispatchers.Default) { RedirectRequest.resolve("${s.base}/blocked") { true } }
            assertTrue(s.started.await(2, TimeUnit.SECONDS))
            task.cancel()
            try { withTimeout(2_000) { task.cancelAndJoin() } }
            finally { s.unblock.countDown() }
            assertTrue(task.isCancelled)
        }
    }
}
