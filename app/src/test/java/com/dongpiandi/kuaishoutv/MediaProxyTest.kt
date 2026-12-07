package com.dongpiandi.kuaishoutv

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MediaProxyTest {
    @Test fun playlistSegmentsStayOnLoopbackAndReachTheirOrigin() {
        val origin = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        val requests = executor.submit<List<String>> {
            val seen = mutableListOf<String>()
            repeat(2) {
                origin.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val line = reader.readLine(); seen += line
                    while (true) { val header = reader.readLine() ?: break; if (header.isEmpty()) break }
                    val playlist = line.contains(" /master.m3u8 ")
                    val content = if (playlist) "#EXTM3U\n#EXTINF:2,\nsegment.ts\n" else "media"
                    val contentType = if (playlist) "application/vnd.apple.mpegurl" else "video/mp2t"
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nContent-Length: ${content.length}\r\nConnection: close\r\n\r\n$content".toByteArray())
                }
            }
            seen
        }
        try {
            MediaProxy("http://127.0.0.1:${origin.localPort}/master.m3u8", { true }).use { proxy ->
                val playlist = URL(proxy.url).readText()
                val segment = playlist.lineSequence().first { it.startsWith("http://127.0.0.1:") }
                assertTrue(segment.startsWith(proxy.url + "/"))
                assertEquals("media", URL(segment).readText())
                assertTrue(requests.get(5, TimeUnit.SECONDS)[1].contains(" /segment.ts "))
            }
        } finally { origin.close(); executor.shutdownNow() }
    }
    @Test fun redirectsAreResolvedOnceForThePlaybackSession() {
        val origin = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        val paths = executor.submit<List<String>> {
            val requests = mutableListOf<String>()
            repeat(3) {
                origin.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader()
                    val first = input.readLine(); requests += first
                    while (true) { val line = input.readLine() ?: break; if (line.isEmpty()) break }
                    val response = if (first.contains(" /origin "))
                        "HTTP/1.1 302 Found\r\nLocation: /media\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    else "HTTP/1.1 200 OK\r\nContent-Length: 3\r\nConnection: close\r\n\r\nabc"
                    socket.getOutputStream().write(response.toByteArray())
                }
            }
            requests
        }
        try {
            MediaProxy("http://127.0.0.1:${origin.localPort}/origin", { true }).use { proxy ->
                repeat(2) { assertEquals("abc", URL(proxy.url).readText()) }
                val actual = paths.get(5, TimeUnit.SECONDS)
                assertTrue(actual[0].contains(" /origin "))
                assertTrue(actual[1].contains(" /media "))
                assertTrue(actual[2].contains(" /media "))
            }
        } finally { origin.close(); executor.shutdownNow() }
    }
    @Test fun forwardsRangeAndProtectsRoute() {
        val origin = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        val observed = executor.submit<String> {
            origin.accept().use { socket ->
                socket.soTimeout = 5000
                val input = socket.getInputStream().bufferedReader()
                val lines = mutableListOf<String>()
                while (true) { val line = input.readLine() ?: break; if (line.isEmpty()) break; lines += line }
                socket.getOutputStream().write("HTTP/1.1 206 Partial Content\r\nContent-Length: 3\r\nContent-Range: bytes 2-4/8\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\ncde".toByteArray())
                lines.joinToString("\n")
            }
        }
        try {
            MediaProxy("http://127.0.0.1:${origin.localPort}/video", { true }).use { proxy ->
                val unauthorized = URL(proxy.url.substringBeforeLast('/') + "/wrong").openConnection() as java.net.HttpURLConnection
                assertEquals(404, unauthorized.responseCode)
                unauthorized.disconnect()
                val connection = URL(proxy.url).openConnection() as java.net.HttpURLConnection
                connection.setRequestProperty("Range", "bytes=2-4")
                assertEquals(206, connection.responseCode)
                assertEquals("bytes 2-4/8", connection.getHeaderField("Content-Range"))
                assertEquals("cde", connection.inputStream.bufferedReader().readText())
                connection.disconnect()
                val request = observed.get(5, TimeUnit.SECONDS)
                assertTrue(request.contains("Range: bytes=2-4", ignoreCase = true))
                assertFalse(request.contains("private=secret"))
            }
        } finally { origin.close(); executor.shutdownNow() }
    }
}
