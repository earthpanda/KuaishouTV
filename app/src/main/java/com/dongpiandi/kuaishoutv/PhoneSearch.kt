package com.dongpiandi.kuaishoutv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source

private const val MAX_KEYWORD_LENGTH = 120
private const val MAX_FORM_BYTES = 2048

internal suspend fun runPhoneSearch(
    context: Context,
    onReady: (String, Bitmap) -> Unit,
    onKeyword: (String) -> Unit,
) = withContext(Dispatchers.IO) {
    val address = searchLanAddress(context) ?: return@withContext
    val path = "/search/${UUID.randomUUID()}"
    try {
        ServerSocket().use { server ->
            server.bind(InetSocketAddress(address, 0), 4)
            server.soTimeout = 500
            val url = "http://${address.hostAddress}:${server.localPort}$path"
            val qr = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 360, 360)
            val pixels = IntArray(qr.width * qr.height) { index ->
                if (qr[index % qr.width, index / qr.width]) Color.BLACK else Color.WHITE
            }
            val bitmap = Bitmap.createBitmap(pixels, qr.width, qr.height, Bitmap.Config.ARGB_8888)
            withContext(Dispatchers.Main.immediate) { onReady(url, bitmap) }
            while (true) {
                ensureActive()
                val client = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                try {
                    client.use { socket ->
                        socket.serveSearch(path) { keyword ->
                            withContext(Dispatchers.Main.immediate) { onKeyword(keyword) }
                        }
                    }
                } catch (_: IOException) {
                    // A mobile browser can open a connection and close it before sending a request.
                }
            }
        }
    } catch (_: IOException) {
        // The address may no longer be assigned by the time the socket binds.
    }
}

@Suppress("DEPRECATION")
private fun searchLanAddress(context: Context): Inet4Address? {
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val networks = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks
    return networks.asSequence().distinct().mapNotNull { network ->
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@mapNotNull null
        connectivity.getLinkProperties(network)?.linkAddresses?.asSequence()
            ?.map { it.address }?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
    }.firstOrNull()
}

private suspend fun Socket.serveSearch(path: String, submit: suspend (String) -> Unit) {
    soTimeout = 3000
    val input = source().buffer()
    input.timeout().deadline(3, TimeUnit.SECONDS)
    val request = input.readUtf8LineStrict(1024).split(' ')
    if (request.size != 3 || request[2] !in setOf("HTTP/1.0", "HTTP/1.1")) return
    if (request[1] != path) {
        respond("404 Not Found", "链接无效，请重新扫描电视上的二维码。")
        return
    }

    val headers = mutableMapOf<String, String>()
    var headerBytes = 0L
    while (true) {
        val header = input.readUtf8LineStrict(2048)
        if (header.isEmpty()) break
        headerBytes += header.length + 2
        if (headerBytes > 8192) return
        val separator = header.indexOf(':')
        if (separator <= 0) return
        val name = header.substring(0, separator).trim().lowercase(Locale.ROOT)
        if (headers.put(name, header.substring(separator + 1).trim()) != null && name == "content-length") return
    }
    when (request[0]) {
        "GET" -> respondWithForm("200 OK", path)
        "POST" -> {
            val wantsText = headers["accept"].orEmpty().split(',').any {
                it.substringBefore(';').trim().equals("text/plain", ignoreCase = true)
            }
            fun result(status: String, message: String) {
                if (wantsText) respond(status, message) else respondWithForm(status, path, message)
            }
            val length = headers["content-length"]?.toLongOrNull()
            if (length == null || length !in 1L..MAX_FORM_BYTES.toLong() || "transfer-encoding" in headers ||
                !headers["content-type"].orEmpty().substringBefore(';').trim()
                    .equals("application/x-www-form-urlencoded", ignoreCase = true)) {
                result("400 Bad Request", "请从扫码页面填写并提交关键词。")
                return
            }
            val field = input.readUtf8(length).substringBefore('&')
            val keyword = try {
                if (field.startsWith("keyword=")) URLDecoder.decode(field.substringAfter('='), "UTF-8").trim() else ""
            } catch (_: IllegalArgumentException) {
                ""
            }
            if (keyword.isEmpty() || keyword.length > MAX_KEYWORD_LENGTH || keyword.any(Char::isISOControl)) {
                result("400 Bad Request", "请输入有效的搜索关键词。")
                return
            }
            submit(keyword)
            result("200 OK", "已发送到电视，搜索结果会显示在电视上。")
        }
        else -> respond("405 Method Not Allowed", "请在浏览器打开电视上的扫码链接。")
    }
}

private fun Socket.respondWithForm(status: String, path: String, message: String = "") {
    val nonce = UUID.randomUUID().toString()
    respond(status, searchForm(path, message, nonce), "text/html", "script-src 'nonce-$nonce'; ")
}

private fun Socket.respond(status: String, content: String, contentType: String = "text/plain", scriptPolicy: String = "") {
    val body = content.toByteArray(Charsets.UTF_8)
    val headers = "HTTP/1.1 $status\r\nContent-Type: $contentType; charset=utf-8\r\n" +
        "Content-Length: ${body.size}\r\nConnection: close\r\nCache-Control: no-store\r\n" +
        "Referrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n" +
        "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; ${scriptPolicy}connect-src 'self'; " +
        "form-action 'self'; frame-ancestors 'none'; base-uri 'none'\r\n\r\n"
    getOutputStream().apply {
        write(headers.toByteArray(Charsets.US_ASCII))
        write(body)
        flush()
    }
}

private fun searchForm(path: String, message: String, nonce: String) = """
    <!doctype html>
    <html lang="zh-CN">
    <head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>快手 TV 搜索</title>
    <style>
      :root { color-scheme: dark; font: 17px Roboto, system-ui, sans-serif; background: #101010; color: #fff }
      * { box-sizing: border-box }
      main { max-width: 34rem; margin: min(10vh, 3rem) auto 0; padding: 0 1.25rem 2rem }
      h1 { font-size: 1.5rem; margin: 0 0 1rem }
      input, button { font: inherit; width: 100%; border-radius: .65rem; padding: .8rem; min-height: 3rem }
      input { color: inherit; background: #202020; border: 1px solid #757575 }
      input::placeholder { color: #b3b3b3 }
      :is(input, button):focus-visible { outline: 2px solid #fff; outline-offset: 2px }
      button { margin-top: .75rem; border: 0; color: #171717; background: #fff; font-weight: 600 }
      button:disabled { opacity: .7 }
      #status { color: #ccc; line-height: 1.5 }
      #status.error { color: #ffc1ae }
    </style>
    </head>
    <body>
    <main>
      <h1>快手 TV 搜索</h1>
      <form method="post" action="$path">
        <input name="keyword" type="search" aria-label="搜索关键词" placeholder="输入搜索关键词"
               enterkeyhint="search" maxlength="$MAX_KEYWORD_LENGTH" autocomplete="off" required>
        <button type="submit">发送到电视</button>
      </form>
      <p id="status" role="status">$message</p>
    </main>
    <script nonce="$nonce">
      const form = document.querySelector('form');
      const input = form.elements.keyword;
      const button = form.querySelector('button');
      const feedback = document.getElementById('status');
      if (window.fetch && window.URLSearchParams && window.AbortController) {
        form.addEventListener('submit', async (event) => {
          event.preventDefault();
          if (button.disabled) return;
          const keyword = input.value.trim();
          if (!keyword) {
            feedback.classList.add('error');
            feedback.textContent = '请输入搜索关键词。';
            input.focus();
            return;
          }
          input.value = keyword;
          input.blur();
          button.disabled = true;
          feedback.classList.remove('error');
          feedback.textContent = '正在发送…';
          const controller = new AbortController();
          const timeout = setTimeout(() => controller.abort(), 8000);
          try {
            const response = await fetch(form.action, {
              method: 'POST',
              headers: { Accept: 'text/plain' },
              body: new URLSearchParams({ keyword }),
              signal: controller.signal
            });
            feedback.textContent = await response.text();
            feedback.classList.toggle('error', !response.ok);
          } catch {
            feedback.classList.add('error');
            feedback.textContent = '未收到电视响应。请确认电视仍显示扫码页面，再重试。';
          } finally {
            clearTimeout(timeout);
            button.disabled = false;
          }
        });
      }
    </script>
    </body>
    </html>
""".trimIndent()
