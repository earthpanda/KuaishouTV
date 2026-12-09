package com.dongpiandi.kuaishoutv.network

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class KuaishouLiveDanmakuTest {
    private val plain = "08b60210011a3d0a0234322a250a0363343212081206e5b08fe6988e1a09e4bda0" +
        "e5a5bd20545632072330306161464638012a0a1a0668696464656e38022a041a026f6b"
    private val gzip = "08b60210021a521f8b080000000000020ae3623231d252e5624e363112e210627bbaa1" +
        "ffd98c3e29ce277b173c5dba572124cc885dd9c02031d1cdcd82518b4b8a2d2333252535cf82498b458a293f1b00a45a53e73d000000"

    @Test fun decodesPlainAndGzipFeedAndSkipsHiddenComments() {
        val expected = listOf(
            KuaishouLiveDanmaku.Comment("c42", "小明", "你好 TV", 0x00AAFF),
            KuaishouLiveDanmaku.Comment("", "", "ok", 0xFFFFFF),
        )
        assertEquals(expected, KuaishouLiveDanmaku.decode(plain.bytes()))
        assertEquals(expected, KuaishouLiveDanmaku.decode(gzip.bytes()))
    }

    @Test fun buildsRegistrationAndHeartbeatFrames() {
        val danmaku = KuaishouLiveDanmaku("author", "stream", "wss://example.com/ws", "test-token", "page")
        assertArrayEquals("08c8011a1e0a0a746573742d746f6b656e120673747265616d180020003a0470616765".bytes(),
            danmaku.enterRoomFrame())
        assertArrayEquals("08011a03089601".bytes(), danmaku.heartbeatFrame(150))
    }

    @Test(expected = IOException::class)
    fun rejectsTruncatedFrame() {
        KuaishouLiveDanmaku.decode(plain.dropLast(2).bytes())
    }

    private fun String.bytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
