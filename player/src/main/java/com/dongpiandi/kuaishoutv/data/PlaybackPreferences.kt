package com.dongpiandi.kuaishoutv.data

import android.content.Context

/** User playback preferences are independent of the content provider. */
internal class PlaybackPreferences(context: Context) {
    private val values = context.applicationContext.getSharedPreferences("playback_preferences", Context.MODE_PRIVATE)
    var autoNext: Boolean
        get() = values.getBoolean("auto_next", true)
        set(value) { values.edit().putBoolean("auto_next", value).apply() }
    var speed: Float
        get() = values.getFloat("speed", 1f).takeIf { it in 0.5f..2f } ?: 1f
        set(value) { values.edit().putFloat("speed", value).apply() }
    var danmakuEnabled: Boolean
        get() = values.getBoolean("danmaku_enabled", false)
        set(value) { values.edit().putBoolean("danmaku_enabled", value).apply() }
    var liveDanmakuEnabled: Boolean
        get() = values.getBoolean("live_danmaku_enabled", values.getBoolean("danmaku_enabled", true))
        set(value) { values.edit().putBoolean("live_danmaku_enabled", value).apply() }
    var liveDanmakuRegion: Int
        get() = values.getInt("live_danmaku_region", 0).coerceIn(0, 2)
        set(value) { values.edit().putInt("live_danmaku_region", value.coerceIn(0, 2)).apply() }
    var liveDanmakuBlockedWords: Set<String>
        get() = values.getStringSet("live_danmaku_blocked_words", null)?.toSet().orEmpty()
        set(value) { values.edit().putStringSet("live_danmaku_blocked_words", value).apply() }
    var danmakuSpeed: Int
        get() = values.getInt("danmaku_speed", 1).coerceIn(0, 2)
        set(value) { values.edit().putInt("danmaku_speed", value.coerceIn(0, 2)).apply() }
    var danmakuSize: Int
        get() = values.getInt("danmaku_size", 1).coerceIn(0, 2)
        set(value) { values.edit().putInt("danmaku_size", value.coerceIn(0, 2)).apply() }
    var danmakuOpacity: Int
        get() = values.getInt("danmaku_opacity", 2).coerceIn(0, 2)
        set(value) { values.edit().putInt("danmaku_opacity", value.coerceIn(0, 2)).apply() }
}
