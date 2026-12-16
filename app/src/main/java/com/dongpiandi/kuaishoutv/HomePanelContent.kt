package com.dongpiandi.kuaishoutv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.dongpiandi.kuaishoutv.data.mergeRecommendationCache
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.ShortVideo
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * GenTV media_grid 九卡面板数据：
 * lead = 直播页第一个视频（热门直播）；中列 2 张 = 推荐视频（带角标）；
 * 第三列 = 我的收藏、第四列 = 最近观看（各自 3 行，不足由推荐视频补齐，均不挂角标）。
 */
internal class HomePanelContent(private val app: KuaishouTvApplication) {
    enum class Badge { LIVE, RECOMMEND }

    data class CoverCard(
        val video: ShortVideo,
        val image: String?,
        val progress: Double?,
        val badge: Badge? = null,
    )

    data class LeadCard(
        val title: String,
        val author: String,
        val image: String?,
        val room: LiveRoom? = null,
    )

    data class Panel(
        val lead: LeadCard? = null,
        val recommendations: List<CoverCard> = emptyList(),
        val favorites: List<CoverCard> = emptyList(),
        val recents: List<CoverCard> = emptyList(),
    ) {
        val ready: Boolean
            get() = lead?.image != null &&
                recommendations.size == 2 && recommendations.all { it.image != null } &&
                favorites.size == 3 && favorites.all { it.image != null } &&
                recents.size == 3 && recents.all { it.image != null }
    }

    private data class CoverKey(val url: String, val duration: String, val lead: Boolean, val badge: Badge?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val covers = File(app.cacheDir, "home-covers")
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

    fun liveRoom(id: String): LiveRoom? = panel.lead?.room?.takeIf { it.id == id }

    suspend fun recommendation(id: String): ShortVideo? {
        val current = panel
        current.recommendations.firstOrNull { it.video.id == id }?.let { return it.video }
        current.favorites.firstOrNull { it.video.id == id }?.let { return it.video }
        current.recents.firstOrNull { it.video.id == id }?.let { return it.video }
        app.content.cachedRecommendations().firstOrNull { it.id == id }?.let { return it }
        runCatching { app.content.favorites(0).videos.firstOrNull { it.id == id } }.getOrNull()?.let { return it }
        runCatching { app.content.history(0).videos.firstOrNull { it.id == id } }.getOrNull()?.let { return it }
        return null
    }

    /** 直播拿不到第一条时的默认封面（带「热门直播」角标）。 */
    fun fallbackLeadImage(): String? = localCover("fallback-lead", 640, 800, live = true)

    /** 推荐为空时的默认封面（带「推荐视频」角标）。 */
    fun fallbackRecommendImage(): String? = localCover("fallback-recommend", 640, 400, live = false)

    private suspend fun refresh() {
        try {
            val repository = app.content
            val cached = repository.cachedRecommendations()
            val favorites = runCatching { repository.favorites(0).videos }.getOrDefault(emptyList())
            val recents = runCatching { repository.history(0).videos }.getOrDefault(emptyList())
            coroutineScope {
                // 直播首卡网络较慢：先并行去拉，本地缓存先出一版（lead 用占位，等直播回来再补）。
                val liveDeferred = async {
                    runCatching { repository.liveRoomsPage(0).rooms.firstOrNull() }.getOrNull()
                }
                if (cached.isNotEmpty() || favorites.isNotEmpty() || recents.isNotEmpty()) {
                    publish(panel.lead?.room, cached, favorites, recents)
                }
                val live = liveDeferred.await() ?: panel.lead?.room
                if (live != null) publish(live, cached, favorites, recents)
                if (!panel.ready && cached.size < 8) {
                    val cacheScope = repository.recommendationCacheScope()
                    val videos = repository.recommendations(1)
                    repository.saveRecommendations(videos, cacheScope)
                    publish(live, mergeRecommendationCache(videos, cached), favorites, recents)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w("KuaishouHome", "Panel refresh failed", error)
        } finally {
            synchronized(this) {
                nextRefresh = SystemClock.elapsedRealtime() + if (panel.ready) 20_000 else 5_000
                refreshing = false
            }
        }
    }

    private suspend fun publish(
        live: LiveRoom?,
        recommendations: List<ShortVideo>,
        favorites: List<ShortVideo>,
        recents: List<ShortVideo>,
    ) {
        val previous = panel
        val selection = selectPanelVideos(recommendations, favorites, recents)
        // 风控小结果不降级：已有两张推荐时不被更少的结果覆盖。
        if (previous.recommendations.size == 2 && selection.recommendations.size < 2) return

        val leadCard = live?.let {
            LeadCard(
                title = it.title.ifBlank { it.ownerName }.ifBlank { app.getString(R.string.home_panel_live) },
                author = it.ownerName,
                image = null,
                room = it,
            )
        } ?: previous.lead?.takeIf { it.room != null }

        val leadImage = leadCard?.room?.let { room ->
            cover(room.coverUrl, "", lead = true, badge = Badge.LIVE)
        }
        val resolvedLead = leadCard?.copy(image = leadImage)
            ?: previous.lead?.takeIf { it.room != null && it.image != null }

        data class Rendering(val videos: List<ShortVideo>, val badge: Badge?)

        val groups = listOf(
            Rendering(selection.recommendations, Badge.RECOMMEND),
            Rendering(selection.favorites, null),
            Rendering(selection.recents, null),
        )
        val rendered = coroutineScope {
            groups.flatMap { group ->
                group.videos.map { video ->
                    async(Dispatchers.IO) { videoCard(video, group.badge) }
                }
            }.awaitAll()
        }
        var cursor = 0
        val recCards = rendered.subList(cursor, cursor + selection.recommendations.size).also { cursor += it.size }
        val favCards = rendered.subList(cursor, cursor + selection.favorites.size).also { cursor += it.size }
        val recentCards = rendered.subList(cursor, cursor + selection.recents.size)

        panel = Panel(
            lead = resolvedLead,
            recommendations = recCards.toList(),
            favorites = favCards.toList(),
            recents = recentCards.toList(),
        )
    }

    private suspend fun videoCard(video: ShortVideo, badge: Badge?): CoverCard {
        val progress = app.content.localProgress(video.id)?.let {
            if (it.durationMs > 0 && it.positionMs > 0) {
                (it.positionMs.toDouble() / it.durationMs).coerceIn(0.0, 1.0)
            } else null
        }
        val image = cover(video.coverUrl, homeDuration(video.durationMs), lead = false, badge = badge)
        return CoverCard(video, image, progress, badge)
    }

    private fun cover(url: String?, duration: String = "", lead: Boolean = false, badge: Badge? = null): String? {
        val source = url?.takeIf { it.startsWith("https://") } ?: return null
        val key = CoverKey(source, duration, lead, badge)
        val token = tokenFor("${key.url}|${key.duration}|${key.lead}|${key.badge}|v2")
        val file = File(covers, "$token.jpg")
        if (!file.isFile && !renderCover(key, file)) return null
        file.setLastModified(System.currentTimeMillis())
        covers.listFiles { candidate -> candidate.extension == "jpg" }
            ?.sortedByDescending { it.lastModified() }?.drop(80)?.forEach { it.delete() }
        return coverUri(token)
    }

    private fun localCover(name: String, width: Int, height: Int, live: Boolean): String? {
        val token = tokenFor("local:$name")
        val file = File(covers, "$token.jpg")
        if (!file.isFile && !renderLocalCover(file, width, height, live)) return null
        file.setLastModified(System.currentTimeMillis())
        return coverUri(token)
    }

    private fun coverUri(token: String) = "content://${app.packageName}.homecovers/$token"

    private fun tokenFor(raw: String): String =
        MessageDigest.getInstance("MD5").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun renderCover(key: CoverKey, destination: File): Boolean {
        val manager = Glide.with(app)
        // Glide reads the upstream cover. Provider JPEGs are output files only.
        val request = manager.asBitmap().load(key.url).transform(CenterCrop()).submit(640, if (key.lead) 800 else 400)
        val temporary = File(covers, "${destination.name}.tmp")
        return try {
            val source = request.get(3, TimeUnit.SECONDS)
            val bitmap = source.copy(Bitmap.Config.ARGB_8888, true)
            try {
                val canvas = Canvas(bitmap)
                drawDuration(canvas, bitmap, key.duration)
                // lead 的标题被宿主画在左上并占满两行，角标放右上会被标题压住 → lead 的角标贴右下。
                key.badge?.let { drawBadge(canvas, bitmap, it, bottomRight = key.lead) }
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

    private fun renderLocalCover(destination: File, width: Int, height: Int, live: Boolean): Boolean {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = LinearGradient(
                0f, 0f, 0f, height.toFloat(),
                0xFF223047.toInt(), 0xFF0E141F.toInt(), Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            paint.shader = null
            val cx = width / 2f
            val cy = height / 2f
            val radius = width * 0.12f
            paint.color = 0x33FFFFFF
            canvas.drawCircle(cx, cy, radius, paint)
            paint.color = 0xCCFFFFFF.toInt()
            val path = Path().apply {
                moveTo(cx - radius * 0.32f, cy - radius * 0.46f)
                lineTo(cx + radius * 0.48f, cy)
                lineTo(cx - radius * 0.32f, cy + radius * 0.46f)
                close()
            }
            canvas.drawPath(path, paint)
            drawBadge(canvas, bitmap, if (live) Badge.LIVE else Badge.RECOMMEND)
            covers.mkdirs()
            val temporary = File(covers, "${destination.name}.tmp")
            temporary.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 86, it) } &&
                temporary.renameTo(destination)
        } catch (_: Exception) {
            false
        } finally {
            bitmap.recycle()
        }
    }

    private fun drawDuration(canvas: Canvas, bitmap: Bitmap, duration: String) {
        if (duration.isEmpty()) return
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

    /** B 版「玻璃橙边」角标：半透明深底 + 橙描边 + 橙字；推荐贴右上，直播（lead）贴右下躲开宿主标题。 */
    private fun drawBadge(canvas: Canvas, bitmap: Bitmap, badge: Badge, bottomRight: Boolean = false) {
        val live = badge == Badge.LIVE
        val label = if (live) app.getString(R.string.home_panel_live) else app.getString(R.string.home_panel_recommend_video)
        val textSize = if (live) 44f else 32f
        val padH = if (live) 26f else 19f
        val padV = if (live) 13f else 9f
        val margin = if (live) 26f else 22f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.textSize = textSize
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val textWidth = paint.measureText(label)
        val dot = if (live) textSize * 0.34f else 0f
        val gap = if (live) textSize * 0.30f else 0f
        val width = padH * 2 + dot + gap + textWidth
        val height = textSize * 1.25f + padV * 2
        val right = bitmap.width - margin
        val left = right - width
        val top = if (bottomRight) bitmap.height - margin - height else margin
        val rect = RectF(left, top, right, top + height)
        val radius = height / 2f
        paint.style = Paint.Style.FILL
        paint.color = 0x9E0C0E16.toInt()
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = if (live) 3.5f else 3f
        paint.color = 0xC7FFA868.toInt()
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.style = Paint.Style.FILL
        val centerY = top + height / 2f
        if (live) {
            paint.color = 0xFFFF7A3C.toInt()
            canvas.drawCircle(left + padH + dot / 2f, centerY, dot / 2f, paint)
        }
        paint.color = 0xFFFFD0A6.toInt()
        paint.textAlign = Paint.Align.LEFT
        val baseline = centerY - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(label, left + padH + dot + gap, baseline, paint)
    }
}

internal data class PanelSelection(
    val recommendations: List<ShortVideo>,
    val favorites: List<ShortVideo>,
    val recents: List<ShortVideo>,
)

/**
 * 九卡选片：
 * - 中列两张 = 推荐池前 2 条；
 * - 「我的收藏」「最近观看」各自保留本列顺序（调用方已按时间倒序）取最多 3 条，
 *   不足 3 条用推荐池补齐（跳过已被中列/其它列用掉的 id），整列为空则 3 条都用推荐。
 */
internal fun selectPanelVideos(
    recommendations: List<ShortVideo>,
    favorites: List<ShortVideo>,
    recents: List<ShortVideo>,
): PanelSelection {
    val pool = recommendations.asSequence().filter(::homePanelVideoUsable).distinctBy { it.id }.toList()
    val mids = pool.take(2)
    val used = HashSet<String>(mids.map { it.id })

    fun column(own: List<ShortVideo>): List<ShortVideo> {
        val out = own.asSequence().filter(::homePanelVideoUsable).distinctBy { it.id }.take(3).toMutableList()
        out.forEach { used.add(it.id) }
        for (video in pool) {
            if (out.size >= 3) break
            if (used.add(video.id)) out += video
        }
        return out
    }

    return PanelSelection(mids, column(favorites), column(recents))
}

private fun homePanelVideoUsable(video: ShortVideo): Boolean =
    video.id.isNotBlank() && video.id.length <= 70 && video.id.none(::isUnsupportedHomeCharacter) &&
        cardForVideo(video) != null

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
