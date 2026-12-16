package com.dongpiandi.kuaishoutv

/** Timeline movement follows the TV player: one-percent tap and an accelerating hold. */
internal object RemoteSeekMath {
    fun target(originMs: Long, durationMs: Long, forward: Boolean, movingForMs: Long): Long? {
        if (durationMs <= 0) return null
        val tap = (durationMs / 100).coerceIn(1_000, 10_000)
        val seconds = movingForMs.coerceAtLeast(0) / 1_000.0
        val ramp = seconds.coerceAtMost(4.0)
        val progress = ramp / 4.0
        val distance = ramp * (0.02 + (0.18 - 0.02) * progress * progress / 3) + (seconds - ramp) * 0.18
        val offset = (tap + durationMs * distance).coerceAtMost(durationMs.toDouble()).toLong()
        return (originMs.toDouble() + if (forward) offset else -offset).coerceIn(0.0, durationMs.toDouble()).toLong()
    }
}
