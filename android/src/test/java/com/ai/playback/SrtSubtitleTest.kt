package com.ai.playback

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import org.junit.Assert.*
import org.junit.Test

class SrtSubtitleTest {
    private fun read(value: String) = SrtSubtitle.read(value.byteInputStream(), "测试.srt")
    private fun cue(number: Int, start: String = "00:00:01,000", end: String = "00:00:03,000", text: String = "文字") =
        "$number\n$start --> $end\n$text"
    private fun rejected(action: () -> Unit) {
        try { action(); fail("malformed/over-budget document accepted") } catch (_: IllegalArgumentException) { }
    }

    @Test fun bomCrlfUnicodeMultilineAndOverlapsHaveExactNanosecondIntervals() {
        val document = read("\uFEFF" + (cue(1, "00:00:02,000", "00:00:04,000", "English") + "\n\n" +
            cue(2, "00:00:01,250", "00:00:03,500", "白色 🧩\n第二行")).replace("\n", "\r\n"))
        val input = DataInputStream(ByteArrayInputStream(document.payload))
        assertEquals(2, input.readInt())
        assertEquals(1_250_000_000, input.readLong())
        assertEquals(3_500_000_000, input.readLong())
        val text = ByteArray(input.readInt()).also(input::readFully).toString(Charsets.UTF_8)
        assertEquals("白色 🧩\n第二行", text)
        assertEquals(2_000_000_000, input.readLong())
        assertEquals(4_000_000_000, input.readLong())
        assertEquals("测试.srt", document.title)
    }

    @Test fun invalidEncodingTimesControlsAndEmptyInputAreRejectedRatherThanPartiallyImported() {
        rejected { SrtSubtitle.read(ByteArrayInputStream(byteArrayOf(0xc3.toByte())), "test") }
        for (value in listOf("", "not SRT", cue(0), cue(1, end = "00:00:00,999"),
                cue(1, start = "00:60:01,000"), cue(1, start = "99999999999999999999:00:01,000"),
                cue(1, text = "\u0000"), cue(1, text = " "), cue(1) + "\n\n2\nbad\ntext")) {
            rejected { read(value) }
        }
    }

    @Test fun fileCountTextAndTitleBudgetsRejectInsteadOfTruncating() {
        rejected { read("x".repeat(SrtSubtitle.MAX_BYTES + 1)) }
        rejected { read((1..4097).joinToString("\n\n") { cue(it) }) }
        rejected { read(cue(1, text = "🧩".repeat(4097))) }
        rejected { read((1..257).joinToString("\n\n") { cue(it, text = "x".repeat(4096)) }) }
        rejected { SrtSubtitle.read(cue(1).byteInputStream(), "bad\nname") }
        rejected { SrtSubtitle.read(cue(1).byteInputStream(), "x".repeat(257)) }
        assertNotNull(read(cue(1, text = "🧩".repeat(4096))))
        rejected { read(cue(1, text = "🧩".repeat(2048)) + "\n\n" + cue(2, text = "🧩".repeat(2048))) }
        // End is exclusive: adjacent large cues do not consume each other's display budget.
        assertNotNull(read(cue(1, text = "🧩".repeat(4096)) + "\n\n" +
            cue(2, start = "00:00:03,000", end = "00:00:05,000", text = "🧩".repeat(4096))))
    }

    @Test fun readFailureIsPropagatedAndStreamOwnershipRemainsWithCaller() {
        val stream = object : ByteArrayInputStream(cue(1).toByteArray()) {
            var closed = false
            override fun close() { closed = true; super.close() }
        }
        SrtSubtitle.read(stream, "fixture")
        assertFalse(stream.closed)
        val broken = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("removed")
        }
        try { SrtSubtitle.read(broken, "fixture"); fail("IO failure swallowed") } catch (_: java.io.IOException) { }
    }
}
