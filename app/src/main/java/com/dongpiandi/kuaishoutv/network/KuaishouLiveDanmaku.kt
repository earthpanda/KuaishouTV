package com.dongpiandi.kuaishoutv.network

// 匿名 websocketinfo 目前返回 result=2，无法取得 token。调用方须注入有效的
// WebSocket URL 和 token，再发送 enterRoomFrame() 并定时发送 heartbeatFrame()。

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

internal class KuaishouLiveDanmaku(
    private val authorId: String,
    private val liveStreamId: String,
    private val websocketUrl: String,
    private val token: String,
    private val pageId: String = "",
) {
    init {
        require(authorId.isNotBlank() && liveStreamId.isNotBlank() && token.isNotBlank())
        require(websocketUrl.startsWith("wss://", ignoreCase = true))
    }

    fun request(): Request {
        val origin = KUAISHOU_LIVE_ORIGIN.removeSuffix("/")
        val roomUrl = KUAISHOU_LIVE_ORIGIN.toHttpUrl().newBuilder()
            .addPathSegment("u").addPathSegment(authorId).build()
        return Request.Builder().url(websocketUrl)
            .header("Origin", origin)
            .header("Referer", roomUrl.toString())
            .header("User-Agent", KUAISHOU_UA)
            .build()
    }

    fun enterRoomFrame(): ByteArray = frame(200, ProtoWriter().apply {
        text(1, token)
        text(2, liveStreamId)
        number(3, 0)
        number(4, 0)
        if (pageId.isNotEmpty()) text(7, pageId)
    })

    fun heartbeatFrame(timestampMs: Long = System.currentTimeMillis()): ByteArray =
        frame(1, ProtoWriter().apply { number(1, timestampMs) })

    internal data class Comment(val id: String, val userName: String, val text: String, val rgb: Int)

    companion object {
        private const val MAX_PACKET_BYTES = 2 * 1024 * 1024

        /** 读取 SocketMessage → SCWebFeedPush → WebCommentFeed。 */
        fun decode(frame: ByteArray): List<Comment> {
            require(frame.size <= MAX_PACKET_BYTES) { "快手弹幕包过大" }
            var type = 0L
            var compression = 0L
            var payload = ByteArray(0)
            ProtoReader(frame).readFields { field, wire, reader ->
                when {
                    field == 1 && wire == 0 -> type = reader.varint()
                    field == 2 && wire == 0 -> compression = reader.varint()
                    field == 3 && wire == 2 -> payload = reader.bytes()
                    else -> reader.skip(wire)
                }
            }
            if (type != 310L || payload.isEmpty()) return emptyList()
            val contents = when (compression) {
                0L, 1L -> payload
                2L -> inflate(payload)
                else -> return emptyList()
            }
            return buildList {
                ProtoReader(contents).readFields { field, wire, reader ->
                    if (field == 5 && wire == 2) decodeComment(reader.bytes())?.let(::add)
                    else reader.skip(wire)
                }
            }
        }

        private fun decodeComment(payload: ByteArray): Comment? {
            var id = ""
            var name = ""
            var text = ""
            var color = 0xFFFFFF
            var hidden = false
            ProtoReader(payload).readFields { field, wire, reader ->
                when {
                    field == 1 && wire == 2 -> id = reader.text()
                    field == 2 && wire == 2 -> name = decodeUser(reader.bytes())
                    field == 3 && wire == 2 -> text = reader.text()
                    field == 6 && wire == 2 -> {
                        val raw = reader.text().trim().removePrefix("#")
                        color = raw.takeIf { it.length == 6 }?.toIntOrNull(16) ?: 0xFFFFFF
                    }
                    field == 7 && wire == 0 -> hidden = reader.varint() == 2L
                    else -> reader.skip(wire)
                }
            }
            return if (text.isBlank() || hidden) null else Comment(id, name, text, color)
        }

        private fun decodeUser(payload: ByteArray): String {
            var name = ""
            ProtoReader(payload).readFields { field, wire, reader ->
                if (field == 2 && wire == 2) name = reader.text() else reader.skip(wire)
            }
            return name
        }

        private fun inflate(payload: ByteArray): ByteArray =
            GZIPInputStream(ByteArrayInputStream(payload)).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    if (output.size() + size > MAX_PACKET_BYTES) throw IOException("快手弹幕解压后过大")
                    output.write(buffer, 0, size)
                }
                output.toByteArray()
            }

        private fun frame(type: Long, payload: ProtoWriter): ByteArray = ProtoWriter().apply {
            number(1, type)
            bytes(3, payload.toByteArray())
        }.toByteArray()
    }
}

private class ProtoReader(private val data: ByteArray) {
    private var offset = 0

    fun readFields(visit: (Int, Int, ProtoReader) -> Unit) {
        while (offset < data.size) {
            val tag = varint()
            val field = (tag ushr 3).toInt()
            if (field !in 1..0x1FFFFFFF || tag ushr 32 != 0L) throw IOException("无效 Protobuf 字段")
            visit(field, (tag and 7).toInt(), this)
        }
    }

    fun varint(): Long {
        var value = 0L
        for (shift in 0..63 step 7) {
            if (offset == data.size) throw IOException("Protobuf 数据提前结束")
            val byte = data[offset++].toInt() and 0xFF
            if (shift == 63 && byte > 1) throw IOException("无效 Protobuf varint")
            value = value or ((byte and 0x7F).toLong() shl shift)
            if (byte < 0x80) return value
        }
        throw IOException("无效 Protobuf varint")
    }

    fun bytes(): ByteArray {
        val length = varint()
        val start = offset
        advance(length)
        return data.copyOfRange(start, offset)
    }

    fun text(): String = bytes().toString(Charsets.UTF_8)

    fun skip(wire: Int) {
        when (wire) {
            0 -> varint()
            1 -> advance(8)
            2 -> advance(varint())
            5 -> advance(4)
            else -> throw IOException("不支持的 Protobuf wire type $wire")
        }
    }

    private fun advance(length: Long) {
        if (length < 0 || length > data.size - offset) throw IOException("Protobuf 数据提前结束")
        offset += length.toInt()
    }
}

private class ProtoWriter : ByteArrayOutputStream() {
    fun number(field: Int, value: Long) {
        varint(field.toLong() shl 3)
        varint(value)
    }

    fun text(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun bytes(field: Int, value: ByteArray) {
        varint((field.toLong() shl 3) or 2)
        varint(value.size.toLong())
        write(value, 0, value.size)
    }

    private fun varint(value: Long) {
        var remaining = value
        while (remaining ushr 7 != 0L) {
            write((remaining.toInt() and 0x7F) or 0x80)
            remaining = remaining ushr 7
        }
        write(remaining.toInt())
    }
}
