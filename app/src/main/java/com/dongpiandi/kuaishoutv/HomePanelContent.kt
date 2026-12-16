package com.dongpiandi.kuaishoutv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.dongpiandi.kuaishoutv.data.mergeRecommendationCache
import com.dongpiandi.kuaishoutv.model.ShortVideo
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal class HomePanelContent(private val app: KuaishouTvApplication) {
    data class CoverCard(val video: ShortVideo, val image: String?, val progress: Double?)
    data class Panel(
        val lead: CoverCard? = null,
        val resume: Boolean = false,
        val recommendations: List<CoverCard> = emptyList(),
    ) {
        val ready: Boolean
            get() = lead?.image != null && recommendations.size == 2 && recommendations.all { it.image != null }
    }
    private data class CoverKey(val url: String, val duration: String, val lead: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val covers = File(app.cacheDir, "home-covers")
    private val tokens = LinkedHashMap<CoverKey, String>(50, 0.75f, true)
    @Volatile private var panel = Panel()
    private var nextRefresh = 0L
    private var refreshing = false

    @Synchronized
    fun snapshot(): Panel {
        val now = SystemClock.elapsedRealtime()
        if (!refreshing && now >= nextRefresh) {
            refreshing = true
            scope.launch { refresh() }
        }
        return panel
    }

    suspend fun recommendation(id: String): ShortVideo? {
        val current = panel
        return current.lead?.video?.takeIf { !current.resume && it.id == id }
            ?: current.recommendations.firstOrNull { it.video.id == id }?.video
            ?: app.content.cachedRecommendations().firstOrNull { it.id == id }
    }

    private suspend fun refresh() {
        try {
            val repository = app.content
            val history = repository.history(0).videos.firstOrNull()
            val cached = repository.cachedRecommendations()
            if (history != null || cached.isNotEmpty()) publish(history, cached)
            if (!panel.ready) {
                val cacheScope = repository.recommendationCacheScope()
                val videos = repository.recommendations(1)
                repository.saveRecommendations(videos, cacheScope)
                publish(history, mergeRecommendationCache(videos, cached))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w("KuaishouHome", "Recommendation panel refresh failed", error)
        } finally {
            synchronized(this) {
                nextRefresh = SystemClock.elapsedRealtime() + if (panel.ready) 20_000 else 5_000
                refreshing = false
            }
        }
    }

    private suspend fun publish(history: ShortVideo?, videos: List<ShortVideo>) {
        val (lead, recommendations) = selectHomeVideos(history, videos)
        val previous = panel
        // 已经有两张完整推荐时，不允许被风控小结果降级成一张或零张。
        if (previous.ready && (lead == null || recommendations.size < 2)) return
        val leadCard = lead?.let { card(it, previous.lead) }
        val videoCards = recommendations.map { video ->
            card(video, previous.recommendations.firstOrNull { it.video.id == video.id })
        }
        panel = Panel(leadCard, history != null, videoCards)
        val renderedLead = leadCard?.let { it.copy(image = cover(it.video, lead = true) ?: it.image) }
        panel = panel.copy(lead = renderedLead)
        val renderedCards = videoCards.toMutableList()
        for ((index, card) in videoCards.withIndex()) {
            renderedCards[index] = card.copy(image = cover(card.video, lead = false) ?: card.image)
            panel = panel.copy(recommendations = renderedCards.toList())
        }
    }

    private suspend fun card(video: ShortVideo, previous: CoverCard?): CoverCard {
        val progress = app.content.localProgress(video.id)?.let {
            if (it.durationMs > 0 && it.positionMs > 0) {
                (it.positionMs.toDouble() / it.durationMs).coerceIn(0.0, 1.0)
            } else null
        }
        val image = previous?.takeIf {
            it.video.id == video.id && it.video.coverUrl == video.coverUrl && it.video.durationMs == video.durationMs
        }?.image
        return CoverCard(video, image, progress)
    }

    private fun cover(video: ShortVideo, lead: Boolean): String? =
        cover(video.coverUrl, homeDuration(video.durationMs), lead)

    private fun cover(url: String?, duration: String = "", lead: Boolean = false): String? {
        val source = url?.takeIf { it.startsWith("https://") } ?: return null
        val key = CoverKey(source, duration, lead)
        val token = tokens[key] ?: newCoverToken()
        val file = File(covers, "$token.jpg")
        if (!file.isFile && !renderCover(key, file)) return null

        file.setLastModified(System.currentTimeMillis())
        tokens[key] = token
        if (tokens.size > 50) tokens.remove(tokens.keys.first())
        covers.listFiles { candidate -> candidate.extension == "jpg" }
            ?.sortedByDescending { it.lastModified() }?.drop(50)?.forEach { it.delete() }
        return coverUri(token)
    }

    private fun coverUri(token: String) = "content://${app.packageName}.homecovers/$token"

    private fun newCoverToken() = UUID.randomUUID().toString().replace("-", "")

    private fun renderCover(key: CoverKey, destination: File): Boolean {
        val manager = Glide.with(app)
        // Glide reads the upstream cover. Provider JPEGs are output files only.
        val request = manager.asBitmap().load(key.url).transform(CenterCrop()).submit(640, if (key.lead) 800 else 400)
        val temporary = File(covers, "${destination.name}.tmp")
        return try {
            val source = request.get(3, TimeUnit.SECONDS)
            val bitmap = source.copy(Bitmap.Config.ARGB_8888, true)
            try {
                val duration = key.duration
                if (duration.isNotEmpty()) {
                    val canvas = Canvas(bitmap)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = 26f
                        typeface = Typeface.DEFAULT_BOLD
                        color = 0xb3000000.toInt()
                    }
                    val right = bitmap.width - 20f
                    val baseline = bitmap.height - 27f
                    val left = right - paint.measureText(duration) - 20f
                    canvas.drawRoundRect(left, baseline - 30f, right, baseline + 9f, 7f, 7f, paint)
                    paint.color = Color.WHITE
                    canvas.drawText(duration, left + 10f, baseline, paint)
                }
                covers.mkdirs()
                temporary.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it) } &&
                    temporary.renameTo(destination)
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) {
            false
        } finally {
            temporary.delete()
            manager.clear(request)
        }
    }
}

internal fun selectHomeVideos(history: ShortVideo?, videos: List<ShortVideo>): Pair<ShortVideo?, List<ShortVideo>> {
    val candidates = videos.asSequence().filter {
        it.id.isNotBlank() && it.id.length <= 70 && it.id.none(::isUnsupportedHomeCharacter)
    }.filter { cardForVideo(it) != null }.distinctBy { it.id }.take(3).toList()
    val lead = history ?: candidates.firstOrNull()
    return lead to candidates.filterNot { it.id == lead?.id }.take(2)
}

internal fun homeDuration(durationMs: Long): String {
    if (durationMs <= 0) return ""
    val seconds = durationMs / 1000
    return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}

internal fun isUnsupportedHomeCharacter(character: Char): Boolean =
    Character.isISOControl(character) || character in '\u202a'..'\u202e' || character in '\u2066'..'\u2069'

internal fun homeCardTitle(title: String, fallback: String): String {
    val cleaned = title.map { if (isUnsupportedHomeCharacter(it)) ' ' else it }
        .joinToString("").trim().take(80).trimEnd()
    return cleaned.dropLastWhile { it.isHighSurrogate() }.ifBlank { fallback }
}
