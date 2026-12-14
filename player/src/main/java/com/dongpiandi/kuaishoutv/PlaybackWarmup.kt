package com.dongpiandi.kuaishoutv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodecList
import android.view.Surface
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal const val SHORT_VIDEO_BUFFER_TARGET_MS = 1_500

/** Owns the next item's route and, when supported, a prepared playback session. */
internal class PlaybackWarmup(val itemId: String, val urls: List<String>, val bridge: MediaProxy) : Closeable {
    @Volatile var warmed: Boolean = false
        private set
    private var standbyPlayer: AndroidPlayer? = null
    private var standbyTexture: SurfaceTexture? = null
    private var standbySurface: Surface? = null
    private var standbyReady = false
    val hasPreparedPlayer: Boolean get() = standbyReady && standbyPlayer != null

    suspend fun warm() {
        bridge.beginPrefixPreparation()
        warmed = withContext(Dispatchers.IO) { bridge.preparePrefix() }
    }

    fun cancelRequest() { bridge.cancelPrefixPreparation() }
    fun promoteRequest() { bridge.promotePrefixPreparation() }

    /** Prepare a paused next item only when an AVC decoder advertises two instances. */
    suspend fun prepareDecoder(context: Context): Boolean {
        if (!supportsConcurrentAvc()) return false
        val startedAt = android.os.SystemClock.elapsedRealtime()
        try {
            val texture = SurfaceTexture(false)
            standbyTexture = texture
            val output = Surface(texture)
            standbySurface = output
            val instance = AndroidPlayer.create(context.applicationContext)
            standbyPlayer = instance
            if (instance.setSurface(output) is CommandResult.Rejected ||
                instance.loadNetwork(bridge.url, PlaybackOptions(playWhenReady = false), SHORT_VIDEO_BUFFER_TARGET_MS) is CommandResult.Rejected) return false
            val result = withTimeoutOrNull(8_000) {
                instance.state.first { it.phase == PlaybackPhase.PAUSED || it.phase == PlaybackPhase.FAILED }
            }
            standbyReady = result?.phase == PlaybackPhase.PAUSED
            android.util.Log.i("KuaishouPlayback", "standby ready=$standbyReady elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            return standbyReady
        } finally {
            if (!standbyReady) discardDecoder()
        }
    }

    fun takePreparedPlayer(output: Surface?): AndroidPlayer? {
        val instance = standbyPlayer
        if (!standbyReady || instance == null || output == null || instance.setSurface(output) is CommandResult.Rejected) {
            discardDecoder()
            return null
        }
        standbyPlayer = null
        standbyReady = false
        releaseStandbySurface()
        return instance
    }

    private fun discardDecoder() {
        standbyPlayer?.setSurface(null)
        standbyPlayer?.close()
        standbyPlayer = null
        standbyReady = false
        releaseStandbySurface()
    }

    private fun releaseStandbySurface() {
        standbySurface?.release(); standbySurface = null
        standbyTexture?.release(); standbyTexture = null
    }

    override fun close() { cancelRequest(); discardDecoder(); bridge.close() }

    private fun supportsConcurrentAvc(): Boolean = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
            !codec.isEncoder && (if (android.os.Build.VERSION.SDK_INT >= 29) codec.isHardwareAccelerated
                else !codec.name.startsWith("OMX.google.", true) && !codec.name.startsWith("c2.android.", true)) &&
                codec.supportedTypes.any { it.equals("video/avc", true) } &&
                codec.getCapabilitiesForType("video/avc").maxSupportedInstances >= 2
        }
    }.getOrDefault(false)
}
