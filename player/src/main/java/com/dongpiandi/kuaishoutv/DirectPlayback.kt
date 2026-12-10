package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.model.LivePlayback
import com.dongpiandi.kuaishoutv.model.LiveQuality
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.ShortVideo
import com.dongpiandi.kuaishoutv.player.api.PlayRequest
import com.dongpiandi.kuaishoutv.player.api.QualityOption
import java.io.IOException
import java.util.Locale

internal class DirectPlayback(request: PlayRequest) {
    private val urls = request.urls.filter(String::isNotBlank).distinct()
    private val liveSources = if (request.isLive) buildLiveSources(request.qualityOptions) else emptyList()

    val card: CardItem = CardItem(
        id = "direct",
        title = request.title,
        author = request.subtitle,
        cover = null,
        url = urls.firstOrNull().orEmpty(),
        live = request.isLive,
        liveRoom = if (request.isLive) LiveRoom("direct", "", request.title, request.subtitle, null, null, "") else null,
        video = if (request.isLive) null else ShortVideo(
            id = "direct", description = request.title, authorName = request.subtitle, authorSecUid = "",
            authorAvatarUrl = null, playUrls = urls, coverUrl = null, durationMs = 0,
            likeCount = 0, commentCount = 0,
        ),
    )

    fun resolveLive(candidateIndex: Int): LivePlayback {
        val source = liveSources.getOrNull(candidateIndex) ?: throw IOException("暂无可播放的直播")
        return LivePlayback(card.id, source.url, card.title, card.author, liveSources.map(Source::quality), candidateIndex)
    }

    private fun buildLiveSources(options: List<QualityOption>): List<Source> {
        val optionsByUrl = buildMap {
            options.forEach { option -> option.urls.forEach { url -> putIfAbsent(url, option) } }
        }
        return (urls + optionsByUrl.keys).filter(String::isNotBlank).distinct().map { url ->
            val option = optionsByUrl[url]
            val format = detectFormat(url, option)
            Source(url, LiveQuality(option?.label ?: format, null, format))
        }.sortedBy { source ->
            when (source.quality.format) {
                "HLS" -> 0
                "FLV" -> 1
                "HEVC" -> 2
                else -> 3
            }
        }
    }

    private fun detectFormat(url: String, option: QualityOption?): String {
        val hints = "$url ${option?.id.orEmpty()} ${option?.label.orEmpty()}".lowercase(Locale.ROOT)
        return when {
            "hevc" in hints || "h265" in hints || "h.265" in hints -> "HEVC"
            ".m3u8" in hints || "hls" in hints -> "HLS"
            ".flv" in hints || "flv" in hints -> "FLV"
            else -> "直播"
        }
    }

    private data class Source(val url: String, val quality: LiveQuality)
}
