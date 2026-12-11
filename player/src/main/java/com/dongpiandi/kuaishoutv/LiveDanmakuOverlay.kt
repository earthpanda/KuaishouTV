package com.dongpiandi.kuaishoutv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import kotlin.math.ceil

/** Draws bounded, non-interactive lanes above the video with no input or focus interception. */
internal class LiveDanmakuOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private class Batch(var remaining: Int, val report: (Int) -> Unit) {
        var shown = 0

        fun finishComment(drawn: Boolean) {
            if (drawn) shown++
            if (--remaining == 0) report(shown)
        }
    }

    private data class Pending(val text: String, val batch: Batch)
    private data class Comment(val text: String, val lane: Int, val startDistance: Float)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        setShadowLayer(3f, 1f, 1f, android.graphics.Color.BLACK)
    }
    private val pending = ArrayDeque<Pending>()
    private val active = mutableListOf<Comment>()
    private var blockedWords = emptySet<String>()
    private var area = 0
    private var requestedSize = 0f
    private var distance = 0f
    private var lastFrame = 0L

    fun configure(region: Int, sizePoints: Float, opacity: Float, filter: Set<String>) {
        area = region
        requestedSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_PT, sizePoints, resources.displayMetrics)
        alpha = opacity
        blockedWords = filter
        pending.removeAll {
            isBlocked(it.text).also { blocked -> if (blocked) it.batch.finishComment(false) }
        }
        active.removeAll { isBlocked(it.text) }
        invalidate()
    }

    fun submit(messages: List<String>, onShown: (Int) -> Unit) {
        val visibleMessages = messages.filterNot(::isBlocked)
        if (visibleMessages.isEmpty()) {
            onShown(0)
            return
        }
        val batch = Batch(visibleMessages.size, onShown)
        visibleMessages.forEach { pending.addLast(Pending(it.replace('\n', ' ').replace('\r', ' '), batch)) }
        invalidate()
    }

    fun clear() {
        while (pending.isNotEmpty()) pending.removeFirst().batch.finishComment(false)
        active.clear()
        distance = 0f
        lastFrame = 0
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val now = SystemClock.uptimeMillis()
        val areaTop = when (area) { 2 -> height / 2f; else -> 0f }
        val areaBottom = if (area == 0) height / 2f else height.toFloat()
        val areaHeight = areaBottom - areaTop
        paint.textSize = requestedSize.coerceAtLeast(1f)
        val maxRowHeight = (areaHeight / MIN_LANES).toInt().coerceAtLeast(1)
        val preferredRowHeight = paint.fontSpacing * 1.18f
        if (preferredRowHeight > maxRowHeight) paint.textSize *= maxRowHeight / preferredRowHeight
        val rowHeight = ceil(paint.fontSpacing * 1.18f).coerceIn(1f, maxRowHeight.toFloat())
        val laneCount = (areaHeight / rowHeight).toInt().coerceIn(1, MAX_LANES)
        val speed = width / 6_000f * (1f + (pending.size - laneCount).coerceAtLeast(0).toFloat().div(laneCount).coerceAtMost(2f))
        if (lastFrame != 0L) distance += (now - lastFrame).coerceAtMost(100L) * speed
        lastFrame = now
        fun x(comment: Comment) = width - 1f - (distance - comment.startDistance)
        val iterator = active.iterator()
        while (iterator.hasNext()) {
            val comment = iterator.next()
            if (x(comment) + paint.measureText(comment.text) < 0) iterator.remove()
        }
        val occupied = BooleanArray(laneCount)
        for (comment in active) {
            val lane = comment.lane % laneCount
            if (x(comment) + paint.measureText(comment.text) + paint.textSize >= width) occupied[lane] = true
        }
        val entering = mutableListOf<Pending>()
        for (lane in occupied.indices) {
            if (occupied[lane] || pending.isEmpty()) continue
            val message = pending.removeFirst()
            active.add(Comment(message.text, lane, distance))
            entering.add(message)
        }
        val save = canvas.save()
        canvas.clipRect(0f, areaTop, width.toFloat(), areaBottom)
        for (comment in active) {
            val baseline = areaTop + (comment.lane % laneCount) * rowHeight - paint.ascent()
            canvas.drawText(comment.text, x(comment), baseline, paint)
        }
        canvas.restoreToCount(save)
        entering.forEach { it.batch.finishComment(true) }
        if (active.isNotEmpty() || pending.isNotEmpty()) postInvalidateOnAnimation() else {
            lastFrame = 0
            distance = 0f
        }
    }

    private fun isBlocked(message: String): Boolean =
        blockedWords.any { word -> message.contains(word, ignoreCase = true) }

    private companion object {
        const val MIN_LANES = 8
        const val MAX_LANES = 12
    }
}
