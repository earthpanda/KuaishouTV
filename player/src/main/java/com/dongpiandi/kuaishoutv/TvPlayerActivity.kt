package com.dongpiandi.kuaishoutv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.SurfaceTexture
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.LayoutInflater
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.Gravity
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.ViewHolderTask
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackErrorCode
import com.ai.playback.PlaybackFailure
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.SeekMode
import com.dongpiandi.kuaishoutv.player.R
import com.dongpiandi.kuaishoutv.player.databinding.ActivityTvPlayerBinding
import com.dongpiandi.kuaishoutv.player.host.databinding.ItemPlayerRowBinding
import com.dongpiandi.kuaishoutv.player.databinding.ItemCommentBinding
import com.dongpiandi.kuaishoutv.player.api.REQUEST
import com.dongpiandi.kuaishoutv.player.api.toPlayRequest
import com.dongpiandi.kuaishoutv.player.host.PlaybackHost
import com.dongpiandi.kuaishoutv.player.host.PlaybackQueuePage
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.first
import com.dongpiandi.kuaishoutv.model.DanmakuMessage
import com.dongpiandi.kuaishoutv.model.LivePlayback
import com.dongpiandi.kuaishoutv.model.ShortComment
import com.dongpiandi.kuaishoutv.data.PlaybackPreferences
import com.dongpiandi.kuaishoutv.data.appendUniqueFeedItems

private const val LIVE_STALL_TIMEOUT_MS = 25_000L
private const val LIVE_BUFFER_NOTICE_MS = 2_000L

internal class TvPlayerActivity : DesignPointsActivity(), TextureView.SurfaceTextureListener {
    private lateinit var binding: ActivityTvPlayerBinding
    private var player: AndroidPlayer? = null
    private var proxy: MediaProxy? = null
    private var job: Job? = null
    private var surface: Surface? = null
    private var snapshot = PlaybackSnapshot()
    private var lastLiveFrameAtMs = 0L
    private var items = emptyList<CardItem>()
    private var itemIndex = 0
    private val playbackData by lazy {
        val request = intent.getBundleExtra(REQUEST)?.toPlayRequest()
        ViewModelProvider(this, viewModelFactory {
            initializer {
                PlaybackDataViewModel(
                    request,
                    request?.extras?.getBinder(PlaybackHost.EXTRA) as? PlaybackHost,
                )
            }
        })[PlaybackDataViewModel::class.java]
    }
    private val homeFeed get() = playbackData.homeFeed
    private var pendingAdvanceId: String? = null
    private var handledEnd = false
    private var activeItem: CardItem? = null
    private var danmakuEnabled = false
    private var danmakuMessages = emptyList<DanmakuMessage>()
    private var lastDanmakuPosition = -1L
    private var danmakuJob: Job? = null
    private var lastProgressSave = 0L
    private var restoreMs = 0L
    private var restored = false
    private var pendingSeekTarget: Long? = null
    private var pendingSeekStartedMs = 0L
    private data class RemoteSeek(val keyCode: Int, val startMs: Long, val originMs: Long, val durationMs: Long)
    private var remoteSeek: RemoteSeek? = null
    private var previewSeekTarget: Long? = null
    private var queuedSeekTarget: Long? = null
    private val handler = Handler(Looper.getMainLooper())
    private val holdDelayMs = ViewConfiguration.getLongPressTimeout().toLong()
    private val updateSeekPreview = object : Runnable {
        override fun run() {
            val gesture = remoteSeek ?: return
            val held = (SystemClock.uptimeMillis() - gesture.startMs - holdDelayMs).coerceAtLeast(0)
            previewSeekTarget = RemoteSeekMath.target(gesture.originMs, gesture.durationMs, gesture.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT, held)
            renderPosition()
            handler.postDelayed(this, 33)
        }
    }
    private val commitQueuedSeek = Runnable { submitQueuedSeek() }
    private var hideScheduled = false
    private val hideControls = Runnable {
        hideScheduled = false
        if (canAutoHideControls()) setControls(false)
    }
    private var panel = ""
    private var panelReturnFocus: View? = null
    private var settingsPosition = 0
    private val commentAdapter = CommentAdapter()
    private var playbackForeground = false
    private var warmupJob: Job? = null
    private var warmup: PlaybackWarmup? = null
    private val mediaRoutes = MediaRouteSelector()
    private var playbackGeneration = 0L
    private var warmupScheduled = false
    private var warmupDirection = 1
    // Keep dual-decoder warmup available for later; diagnose the single-player path first.
    private var standbyDecoderEnabled = false
    private var activeStandby = false
    private data class StopWait(val player: AndroidPlayer, val completion: Deferred<Boolean>)
    private var stopWait: StopWait? = null
    private lateinit var playbackPreferences: PlaybackPreferences
    private var speedApplied = false
    private var selectedLiveCandidate = 0
    private var livePlayback: LivePlayback? = null

    private fun controlActions(): List<View> = listOf(
        binding.actionNext, binding.actionComments, binding.actionAuthor, binding.actionDanmaku,
        binding.actionLiveRefresh, binding.actionLiveQuality,
    )
    private var lastFocusedAction: View? = null

    private fun retirePlayer(target: AndroidPlayer): StopWait {
        stopWait?.takeIf { it.player === target }?.let { return it }
        target.setSurface(null)
        target.close()
        return StopWait(target, lifecycleScope.async {
            target.awaitReleased()
            if (player === target) player = null
            true
        }).also { stopWait = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (playbackData.items.isEmpty()) { finish(); return }
        items = playbackData.items
        itemIndex = playbackData.index
        binding = ActivityTvPlayerBinding.inflate(layoutInflater)
        binding.video.surfaceTextureListener = this
        setContentView(binding.root)
        playbackPreferences = PlaybackPreferences(this)
        danmakuEnabled = playbackPreferences.danmakuEnabled
        applyDanmakuAppearance()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        binding.videoFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placePicture() }
        binding.panelList.setNumColumns(1)
        binding.panelList.addOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                if (child != null && parent.hasFocus()) maybeLoadMoreComments(position)
            }
        })
        binding.panelList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (panel != "comments" || dy <= 0) return
                val last = (0 until recyclerView.childCount).maxOfOrNull { index ->
                    recyclerView.getChildAdapterPosition(recyclerView.getChildAt(index))
                } ?: return
                maybeLoadMoreComments(last)
            }
        })
        binding.root.requestFocus()
        controlActions().forEach { view ->
            view.setOnFocusChangeListener { _, focused ->
                if (focused) lastFocusedAction = view
            }
        }
        configurePlaybackTouch()
        binding.playIndicator.setOnClickListener { togglePlayback() }
        binding.actionNext.setOnClickListener { binding.root.requestFocus(); changeVideo(1) }
        binding.actionComments.setOnClickListener { activeItem?.let { handleAction(0, it) } }
        binding.actionAuthor.setOnClickListener { activeItem?.let { handleAction(1, it) } }
        binding.actionDanmaku.setOnClickListener { activeItem?.let { handleAction(8, it) } }
        binding.actionLiveRefresh.setOnClickListener { binding.root.requestFocus(); startItem() }
        binding.actionLiveQuality.setOnClickListener { openLiveQuality() }
        binding.settingsHint.setOnClickListener { openActions() }
        binding.commentRetry.setOnClickListener { playbackData.loadComments() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { playbackData.comments.collect(::renderComments) }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    panel == "choices" -> openActions()
                    panel.isNotEmpty() -> closePanel()
                    remoteSeek != null -> cancelRemoteSeek()
                    binding.bottomControls.visibility == View.VISIBLE -> setControls(false)
                    else -> finish()
                }
            }
        })
        startItem()
        homeFeed?.let { feed ->
            lifecycleScope.launch {
                feed.pages.collect(::renderQueuePage)
            }
        }
    }

    private fun startItem() {
        val item = items.getOrNull(itemIndex) ?: return
        pendingAdvanceId = null
        val generation = ++playbackGeneration
        val startedAt = SystemClock.elapsedRealtime()
        val nextCandidate = warmup?.takeIf { it.itemId == item.id }
        val wasWarmed = nextCandidate?.warmed == true
        saveProgress()
        if (activeItem?.id != item.id) {
            if (panel == "liveQuality") closePanel()
            selectedLiveCandidate = 0
            livePlayback = null
        }
        if (panel == "comments" && activeItem?.id != item.id) closePanel()
        activeItem = item
        job?.cancel()
        danmakuJob?.cancel(); danmakuMessages = emptyList(); lastDanmakuPosition = -1
        binding.danmaku.animate().cancel(); binding.danmaku.visibility = View.GONE
        val previousPlayer = player
        if (activeStandby && previousPlayer?.state?.value?.failure?.code == PlaybackErrorCode.OUTPUT_FAILED) {
            standbyDecoderEnabled = false
        }
        // A Surface must not have two active producers. Detach the old player before
        // giving it to the prepared one; restore it if the handoff is rejected.
        val handoff = surface != null && nextCandidate?.hasPreparedPlayer == true
        if (handoff) {
            stopWait?.completion?.cancel(); stopWait = null
            previousPlayer?.stop()
            previousPlayer?.setSurface(null)
        } else if (previousPlayer?.state?.value?.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING)) {
            previousPlayer?.pause()
        }
        val preparedPlayer = nextCandidate?.takePreparedPlayer(surface)
        if (handoff && preparedPlayer == null) surface?.let { previousPlayer?.setSurface(it) }
        val promotePrefetch = nextCandidate != null && !standbyDecoderEnabled
        if (promotePrefetch) nextCandidate?.promoteRequest() else warmupJob?.cancel()
        warmupJob = null
        val preparedBridge = warmup?.let { candidate ->
            if (candidate.itemId == item.id) candidate.bridge else { candidate.close(); null }
        }
        warmup = null
        warmupScheduled = false
        speedApplied = false
        if (preparedPlayer != null) {
            previousPlayer?.close()
            player = preparedPlayer
        }
        activeStandby = preparedPlayer != null
        // loadNetwork replaces the old source on the same SDK session. Do not stop,
        // time out and create a second graphics context while teardown is still running.
        val previousStop = if (preparedPlayer == null && previousPlayer != null) stopWait?.takeIf { it.player === previousPlayer } else null
        android.util.Log.i("LanternPlayback", "switch handoff elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=${preparedPlayer != null}")
        proxy?.close(); proxy = null
        snapshot = PlaybackSnapshot()
        handledEnd = false
        lastProgressSave = 0; restoreMs = 0; restored = false
        cancelRemoteSeek()
        handler.removeCallbacks(commitQueuedSeek)
        queuedSeekTarget = null
        pendingSeekTarget = null
        binding.videoCover.visibility = View.VISIBLE
        lastLiveFrameAtMs = 0L
        showPlaybackNotice(if (item.live) R.string.player_loading else null)
        CardImageLoader.loadCover(binding.videoCoverImage, item.cover)
        binding.title.text = item.title.ifBlank { "视频" }
        binding.eyebrow.text = playbackData.directRequest?.subtitle ?: item.video?.let {
            "@${item.author}   赞 ${it.likeCount} · 评论 ${it.commentCount}   ${formatTime(it.durationMs)}"
        } ?: "直播 · ${item.author}"
        // 直播：仿 PureLive 的顶部信息胶囊（头像 + 标题 + 直播中 + 主播·人气），底部只留操作条
        val liveRoom = item.liveRoom
        binding.liveInfo.isVisible = liveRoom != null
        if (liveRoom != null) {
            binding.liveTitle.text = item.title.ifBlank { liveRoom.ownerName.ifBlank { "快手直播" } }
            binding.liveSubtitle.text = listOfNotNull(
                liveRoom.ownerName.trim().takeIf { it.isNotEmpty() },
                liveRoom.viewerText.trim().takeIf { it.isNotEmpty() }?.let { "🔥 $it" },
            ).joinToString("   ")
            playbackData.directRequest?.let { binding.liveSubtitle.text = it.subtitle }
            binding.liveBadge.text = if (playbackData.directRequest == null) "直播中" else playbackData.directRequest?.badge
            binding.liveBadge.isVisible = !binding.liveBadge.text.isNullOrBlank()
            binding.liveAvatar.isVisible = playbackData.directRequest == null
            CardImageLoader.loadCover(binding.liveAvatar, liveRoom.ownerAvatarUrl)
            binding.title.visibility = View.GONE
            binding.eyebrow.visibility = View.GONE
            binding.progress.visibility = View.GONE
            binding.time.visibility = View.GONE
            binding.settingsHint.visibility = View.GONE
            binding.actionLiveRefresh.visibility = View.VISIBLE
            (binding.actionNext.getChildAt(1) as? android.widget.TextView)?.text = "换台"
        } else {
            binding.title.visibility = View.VISIBLE
            binding.eyebrow.visibility = View.VISIBLE
            binding.progress.visibility = View.VISIBLE
            binding.time.visibility = View.VISIBLE
            binding.settingsHint.visibility = View.VISIBLE
            binding.actionLiveRefresh.visibility = View.GONE
            (binding.actionNext.getChildAt(1) as? android.widget.TextView)?.text = "下一条"
        }
        binding.actionComments.visibility = View.GONE
        binding.actionLiveQuality.isVisible = livePlayback?.qualities?.distinct()?.size?.let { it > 1 } == true
        binding.actionDanmaku.visibility = View.GONE
        binding.actionAuthor.visibility = View.GONE
        binding.actionDanmakuLabel.text = if (danmakuEnabled) "弹幕：开" else "弹幕：关"
        if (danmakuEnabled && item.video != null) loadDanmaku(item)
        binding.status.text = "正在加载"
        setControls(false)
        job = lifecycleScope.launch {
            var searchingForPicture = false
            try {
                if (previousStop != null && kotlinx.coroutines.withTimeoutOrNull(4_000) { previousStop.completion.await() } != true) {
                    binding.status.text = "播放器仍在释放，请稍后重试"
                    if (item.live) showPlaybackNotice(R.string.player_live_unavailable) else setControls(true)
                    return@launch
                }
                if (stopWait === previousStop) stopWait = null
                restoreMs = item.video?.let { video ->
                    playbackData.resumePosition(video)
                } ?: 0L
                android.util.Log.i("LanternPlayback", "switch prepared elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=${preparedPlayer != null} restore=${restoreMs > 1000}")
                val candidates = item.playbackUrls()
                val urls = if (item.live) candidates else nextCandidate?.urls ?: mediaRoutes.order(candidates)
                android.util.Log.i("LanternPlayback", "source candidates=${urls.size}")
                var retries = 0
                val requestedLiveCandidate = selectedLiveCandidate
                var liveCandidate = requestedLiveCandidate
                var nextLiveFallback = 0
                var forceLiveRefresh = false
                var refreshedOnAuthorizationFailure = false
                var outputFallback = false
                var lastPosition = restoreMs
                while (true) {
                val mediaUrl = item.liveRoom?.let {
                    val resolution = playbackData.resolveLive(it, forceLiveRefresh, liveCandidate)
                    if (generation != playbackGeneration) return@launch
                    livePlayback = resolution
                    binding.actionLiveQuality.isVisible = resolution.qualities.distinct().size > 1
                    val quality = resolution.qualities.getOrNull(resolution.qualityIndex)
                    android.util.Log.i("LanternPlayback", "live source quality=${quality?.name} bitrateKbps=${quality?.bitrateKbps} format=${quality?.format}")
                    resolution.streamUrl
                } ?: urls.takeIf { it.isNotEmpty() }?.let { it[retries % it.size] } ?: item.url
                forceLiveRefresh = false
                val bridge = if (retries == 0 && !outputFallback && item.liveRoom == null && preparedBridge != null) preparedBridge else MediaProxy(mediaUrl)
                proxy = bridge
                var created = player ?: AndroidPlayer.create(applicationContext).also {
                    player = it
                    surface?.let(it::setSurface)
                }
                var result = if (retries == 0 && created === preparedPlayer) created.play() else loadSource(created, bridge, item.live)
                android.util.Log.i("LanternPlayback", "switch command elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=${created === preparedPlayer} accepted=${result !is CommandResult.Rejected}")
                if (result is CommandResult.Rejected && created === preparedPlayer) {
                    standbyDecoderEnabled = false
                    val release = retirePlayer(created)
                    if (kotlinx.coroutines.withTimeoutOrNull(4_000) { release.completion.await() } != true) {
                        binding.status.text = "播放器仍在释放，请稍后重试"; setControls(true); return@launch
                    }
                    if (stopWait === release) stopWait = null
                    created = AndroidPlayer.create(applicationContext).also { player = it; surface?.let(it::setSurface) }
                    result = loadSource(created, bridge, item.live)
                }
                val rejection = (result as? CommandResult.Rejected)?.failure
                if (rejection != null && !searchingForPicture) {
                    binding.status.text = "无法打开视频：${rejection.code}"
                    if (item.live) finishFailedLive(generation) else setControls(true)
                    return@launch
                }
                if (!item.live && !warmupScheduled) {
                    warmupScheduled = true
                    scheduleNextWarmup(generation)
                }
                val attemptStartedAt = SystemClock.elapsedRealtime()
                var attemptPlayed = false
                var audioStartedAt: Long? = null
                var missingVideo = false
                if (item.live) {
                    lastLiveFrameAtMs = 0L
                    snapshot = created.state.value
                }
                fun showState(value: PlaybackSnapshot): Boolean {
                    snapshot = value
                    val media = value.mediaInfo
                    val hasPicture = item.video == null || (media?.videoStreamCount ?: 0) > 0
                    val audioOnly = !hasPicture && (media?.audioStreamCount ?: 0) > 0
                    if (audioOnly && value.phase == PlaybackPhase.ENDED) {
                        missingVideo = true
                        return true
                    }
                    if (audioOnly && value.phase == PlaybackPhase.PLAYING) {
                        val now = SystemClock.elapsedRealtime()
                        val started = audioStartedAt ?: now.also { audioStartedAt = it }
                        if (now - started >= 750L) {
                            missingVideo = true
                            return true
                        }
                    }
                    if (hasPicture && value.phase == PlaybackPhase.PLAYING && (restored || restoreMs <= 1000)) {
                        if (restoreMs <= 1000 || value.positionMs >= restoreMs - 2000) {
                            lastPosition = value.positionMs
                            restoreMs = 0
                        }
                    }
                    if (hasPicture && value.phase == PlaybackPhase.PLAYING && !attemptPlayed) {
                        attemptPlayed = true
                        searchingForPicture = false
                        if (!item.live) showPlaybackNotice(null)
                        if (!item.live) mediaRoutes.recordStart(mediaUrl, SystemClock.elapsedRealtime() - attemptStartedAt)
                    }
                    if (!item.live && hasPicture && value.phase == PlaybackPhase.PLAYING && binding.videoCover.visibility == View.VISIBLE) {
                        binding.videoCover.visibility = View.GONE
                        android.util.Log.i("LanternPlayback", "playing elapsedMs=${SystemClock.elapsedRealtime() - startedAt} warmed=$wasWarmed standby=${created === preparedPlayer}")
                    }
                    if (value.phase == PlaybackPhase.PLAYING && !warmupScheduled) {
                        warmupScheduled = true
                        scheduleNextWarmup(generation)
                    }
                    if (!item.live && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED) && !speedApplied) {
                        speedApplied = true
                        created.setSpeed(playbackPreferences.speed.toDouble())
                    }
                    val playing = value.phase == PlaybackPhase.PLAYING
                    binding.playIndicator.setImageResource(if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play)
                    binding.playIndicator.contentDescription = getString(if (playing) R.string.player_pause else R.string.player_play)
                    if (value.phase == PlaybackPhase.ENDED && !handledEnd && !item.live) {
                        handledEnd = true
                        if (playbackPreferences.autoNext) { changeVideo(1); return false }
                        setControls(true)
                    }
                    updateKeepScreenOn()
                    if (hasPicture && !restored && value.seekable && value.durationMs != null && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) {
                        restored = true
                        if (restoreMs > 1000 && restoreMs < value.durationMs!! - 3000) created.seekTo(restoreMs, SeekMode.ACCURATE)
                        else restoreMs = 0
                    }
                    if (value.phase == PlaybackPhase.PLAYING) {
                        if (restoreMs <= 1000 && SystemClock.elapsedRealtime() - lastProgressSave >= 5_000) { lastProgressSave = SystemClock.elapsedRealtime(); saveProgress() }
                        updateDanmaku(value.positionMs)
                    }
                    if (value.phase == PlaybackPhase.FAILED) { pendingSeekTarget = null; queuedSeekTarget = null; cancelRemoteSeek(); handler.removeCallbacks(commitQueuedSeek) }
                    val target = pendingSeekTarget
                    if (target != null && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - pendingSeekStartedMs
                        if (kotlin.math.abs(value.positionMs - target) <= 2000 ||
                            (value.phase == PlaybackPhase.PLAYING && value.positionMs > target && value.positionMs - target <= elapsed + 2000)) {
                            android.util.Log.i("LanternPlayback", "seek completed positionMs=${value.positionMs} targetMs=$target")
                            pendingSeekTarget = null
                            if (queuedSeekTarget != null && remoteSeek == null) handler.post(commitQueuedSeek)
                        } else if (elapsed > 10_000) {
                            android.util.Log.w("LanternPlayback", "seek timed out positionMs=${value.positionMs} targetMs=$target")
                            pendingSeekTarget = null
                            queuedSeekTarget = null
                        }
                    }
                    binding.status.text = when (value.phase) {
                        PlaybackPhase.PLAYING -> if (!hasPicture) "正在加载画面" else if (remoteSeek != null) "松开确认跳转" else if (pendingSeekTarget != null || queuedSeekTarget != null) "正在跳转" else "正在播放"
                        PlaybackPhase.PAUSED -> if (remoteSeek != null) "松开确认跳转" else if (pendingSeekTarget != null || queuedSeekTarget != null) "正在跳转" else "已暂停"
                        PlaybackPhase.FAILED -> "播放失败：${value.failure?.code ?: "未知错误"}，按确认重试"
                        PlaybackPhase.ENDED -> "播放结束"
                        else -> "正在加载"
                    }
                    renderPosition()
                    if (item.live && value.phase == PlaybackPhase.PAUSED) showPlaybackNotice(null)
                    if (value.phase == PlaybackPhase.FAILED && !item.live && !searchingForPicture) setControls(true)
                    else scheduleControlsHide()
                    placePicture()
                    return value.phase == PlaybackPhase.FAILED || (item.live && value.phase == PlaybackPhase.ENDED)
                }
                val failure = when {
                    rejection != null -> created.state.value
                    item.live -> awaitLiveFailure(created, ::showState)
                    else -> created.state.first(::showState)
                }
                val code = rejection?.code ?: failure.failure?.code
                val liveAuthorizationFailed = item.liveRoom != null && bridge.upstreamAuthorizationFailed
                if (missingVideo) {
                    searchingForPicture = true
                    showPlaybackNotice(R.string.player_no_video_stream)
                    setControls(false)
                    created.pause()
                }
                if (!item.live && (code == PlaybackErrorCode.SOURCE_IO || missingVideo)) mediaRoutes.recordFailure(mediaUrl)
                android.util.Log.w("LanternPlayback", "playback failed code=$code missingVideo=$missingVideo positionMs=$lastPosition retry=$retries")
                if (!outputFallback && code == PlaybackErrorCode.OUTPUT_FAILED) {
                    // Reopen the same media after a renderer failure, not the next URL.
                    standbyDecoderEnabled = false
                    warmupJob?.cancel(); warmupJob = null
                    warmup?.close(); warmup = null
                    warmupScheduled = false
                    val release = retirePlayer(created)
                    if (kotlinx.coroutines.withTimeoutOrNull(4_000) { release.completion.await() } != true) {
                        binding.status.text = "播放器仍在释放，请稍后重试"
                        if (item.live) finishFailedLive(generation) else if (!searchingForPicture) setControls(true)
                        break
                    }
                    if (stopWait === release) stopWait = null
                    proxy?.close(); proxy = null
                    outputFallback = true
                    android.util.Log.i("LanternPlayback", "reopen source after output failure sourceAttempt=$retries")
                    speedApplied = false
                    restoreMs = lastPosition
                    restored = false
                    binding.videoCover.visibility = View.VISIBLE
                    binding.status.text = "正在重新加载"
                    setControls(false)
                    if (item.live) showPlaybackNotice(R.string.player_loading)
                    continue
                }
                if (searchingForPicture && retries >= urls.lastIndex) {
                    snapshot = failure.copy(phase = PlaybackPhase.FAILED)
                    updateKeepScreenOn()
                    android.util.Log.i("LanternPlayback", "skip no video attempts=${retries + 1} candidates=${urls.size}")
                    changeVideo(1, showEndControls = false)
                    break
                }
                if (!searchingForPicture && ((!liveAuthorizationFailed && code != PlaybackErrorCode.SOURCE_IO) || retries >= 2)) {
                    if (item.live) finishFailedLive(generation)
                    break
                }
                retries++
                if (item.liveRoom != null) {
                    forceLiveRefresh = liveAuthorizationFailed
                    if (liveAuthorizationFailed && !refreshedOnAuthorizationFailure) {
                        refreshedOnAuthorizationFailure = true
                    } else {
                        if (nextLiveFallback == requestedLiveCandidate) nextLiveFallback++
                        liveCandidate = nextLiveFallback++
                    }
                }
                speedApplied = false
                if (item.live) {
                    setControls(false)
                    showPlaybackNotice(R.string.player_loading)
                }
                proxy?.close(); proxy = null
                val release = retirePlayer(created)
                if (kotlinx.coroutines.withTimeoutOrNull(4_000) { release.completion.await() } != true) {
                    binding.status.text = "播放器仍在释放，请稍后重试"
                    if (item.live) finishFailedLive(generation) else if (!searchingForPicture) setControls(true)
                    break
                }
                if (stopWait === release) stopWait = null
                restoreMs = lastPosition
                restored = false
                if (searchingForPicture) {
                    binding.status.text = "正在切换播放地址"
                } else {
                    binding.status.text = "连接中断，正在重试（$retries/2）"
                    if (!item.live) setControls(true)
                    if (item.live || attemptPlayed || retries >= urls.size) delay(retries * 1000L)
                }
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                binding.status.text = e.message ?: "播放失败"
                if (item.live) {
                    android.util.Log.w("LanternPlayback", "live load failed type=${e.javaClass.simpleName}")
                    finishFailedLive(generation)
                } else if (!searchingForPicture) setControls(true)
            }
            finally { if (proxy !== preparedBridge) preparedBridge?.close() }
        }
        if (items.size - itemIndex <= 10) homeFeed?.requestMore?.invoke(itemIndex)
    }

    private fun showPlaybackNotice(@StringRes message: Int?) {
        val notice = binding.playbackNotice
        if (message != null) notice.setText(message)
        notice.isVisible = message != null
    }

    private suspend fun awaitLiveFailure(target: AndroidPlayer, showState: (PlaybackSnapshot) -> Boolean): PlaybackSnapshot =
        coroutineScope {
            val terminal = async { target.state.first(showState) }
            var lastProgress = SystemClock.elapsedRealtime()
            try {
                var failure: PlaybackSnapshot? = null
                while (failure == null) {
                    withTimeoutOrNull(1_000L) { terminal.await() }?.let { return@coroutineScope it }
                    val now = SystemClock.elapsedRealtime()
                    if (!playbackForeground || surface == null || snapshot.phase == PlaybackPhase.PAUSED) {
                        lastProgress = now
                        continue
                    }
                    lastProgress = maxOf(lastProgress, lastLiveFrameAtMs)
                    if (now - lastProgress >= LIVE_BUFFER_NOTICE_MS && !binding.playbackNotice.isVisible) {
                        showPlaybackNotice(R.string.player_loading)
                    }
                    if (now - lastProgress >= LIVE_STALL_TIMEOUT_MS) {
                        failure = snapshot.copy(phase = PlaybackPhase.FAILED, failure = PlaybackFailure(
                            PlaybackErrorCode.SOURCE_IO, "Live video stopped delivering frames",
                        ))
                        snapshot = failure
                    }
                }
                failure
            } finally {
                terminal.cancel()
            }
        }

    private suspend fun finishFailedLive(generation: Long) {
        yield()
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
        if (generation != playbackGeneration || isFinishing) return
        snapshot = snapshot.copy(phase = PlaybackPhase.FAILED)
        updateKeepScreenOn()
        player?.let(::retirePlayer)
        proxy?.close()
        proxy = null
        setControls(false)
        showPlaybackNotice(R.string.player_loading)
        android.util.Log.w("LanternPlayback", "live playback exhausted; advancing from index=$itemIndex")
        changeVideo(1, showEndControls = false)
        if (generation == playbackGeneration && pendingAdvanceId == null) showPlaybackNotice(R.string.player_live_unavailable)
    }

    private fun scheduleNextWarmup(generation: Long) {
        warmupJob?.cancel()
        warmupJob = lifecycleScope.launch {
            // Prepare the next prefix in parallel with the current video's startup.
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
            if (generation != playbackGeneration || !playbackForeground) return@launch
            val next = items.getOrNull(itemIndex + warmupDirection) ?: return@launch
            if (next.live || next.url.isBlank()) return@launch
            val urls = mediaRoutes.order(next.playbackUrls())
            val mediaUrl = urls.firstOrNull() ?: return@launch
            val candidate = PlaybackWarmup(next.id, urls, MediaProxy(mediaUrl))
            warmup?.close()
            warmup = candidate
            try {
                // A prepared decoder fetches its own media; otherwise prefetch the prefix.
                val prepared = standbyDecoderEnabled && candidate.prepareDecoder(applicationContext)
                if (!prepared && generation == playbackGeneration && playbackForeground) candidate.warm()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) {
                if (warmup === candidate) { warmup = null; candidate.close() }
            }
        }
    }

    private fun CardItem.playbackUrls() = (listOf(url) + video?.playUrls.orEmpty()).filter { it.isNotBlank() }.distinct()

    private fun loadSource(player: AndroidPlayer, bridge: MediaProxy, live: Boolean): CommandResult =
        if (live) player.loadNetwork(bridge.url)
        else player.loadNetwork(bridge.url, PlaybackOptions(), SHORT_VIDEO_BUFFER_TARGET_MS)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
            scheduleControlsHide(restart = true)
        }
        if (panel.isNotEmpty()) {
            if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_SETTINGS) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) closePanel()
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN &&
                binding.panelList.hasFocus()) maybeLoadMoreComments(binding.panelList.selectedPosition)
            return super.dispatchKeyEvent(event)
        }
        val controlsVisible = binding.bottomControls.visibility == View.VISIBLE
        val actionsFocused = controlActions().any { it.hasFocus() }
        val playFocused = binding.playIndicator.hasFocus()
        if (controlsVisible && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && !playFocused) binding.playIndicator.requestFocus()
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !actionsFocused) {
                    (lastFocusedAction?.takeIf { it.visibility == View.VISIBLE } ?: binding.actionNext).requestFocus()
                }
            }
            return true
        }
        if (actionsFocused && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            return super.dispatchKeyEvent(event)
        }
        val supported = event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        if (!supported) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            handleSeekKey(event)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> openActions()
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> changeVideo(-1)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> changeVideo(1)
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                showPlaybackControls()
                togglePlayback()
            }
            else -> {
                showPlaybackControls()
                if (controlsVisible) togglePlayback()
            }
        }
        return true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (::binding.isInitialized && binding.bottomControls.isVisible) scheduleControlsHide(restart = true)
        return super.dispatchTouchEvent(event)
    }

    private fun handleSeekKey(event: KeyEvent) {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (remoteSeek != null || event.repeatCount != 0) return
                showPlaybackControls()
                val duration = snapshot.durationMs?.takeIf { it > 0 }
                if (!snapshot.seekable || duration == null || snapshot.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) {
                    binding.status.text = "当前视频暂不支持快进或快退"
                    return
                }
                cancelControlsHide()
                handler.removeCallbacks(commitQueuedSeek)
                val origin = queuedSeekTarget ?: pendingSeekTarget ?: snapshot.positionMs
                remoteSeek = RemoteSeek(event.keyCode, SystemClock.uptimeMillis(), origin, duration)
                previewSeekTarget = RemoteSeekMath.target(origin, duration, event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT, 0)
                binding.status.text = "松开确认跳转"
                renderPosition()
                handler.postDelayed(updateSeekPreview, holdDelayMs)
            }
            KeyEvent.ACTION_UP -> {
                val gesture = remoteSeek ?: return
                if (gesture.keyCode != event.keyCode) return
                handler.removeCallbacks(updateSeekPreview)
                remoteSeek = null
                if (!event.isCanceled) queuedSeekTarget = previewSeekTarget
                previewSeekTarget = null
                renderPosition()
                if (queuedSeekTarget != null) { binding.status.text = "正在跳转"; handler.postDelayed(commitQueuedSeek, 200) }
                else setControls(true)
            }
        }
    }
    private fun submitQueuedSeek() {
        if (pendingSeekTarget != null || remoteSeek != null) return
        val target = queuedSeekTarget ?: return
        queuedSeekTarget = null
        val result = player?.seekTo(target, SeekMode.ACCURATE)
        android.util.Log.i("LanternPlayback", "seek submitted: positionMs=${snapshot.positionMs} targetMs=$target accepted=${result is CommandResult.Accepted}")
        if (result is CommandResult.Accepted) {
            pendingSeekTarget = target
            pendingSeekStartedMs = SystemClock.elapsedRealtime()
            binding.status.text = "正在跳转"
        } else binding.status.text = "当前视频暂不支持快进或快退"
        renderPosition()
    }
    private fun cancelRemoteSeek() {
        handler.removeCallbacks(updateSeekPreview)
        remoteSeek = null
        previewSeekTarget = null
    }
    private fun renderPosition() {
        val duration = snapshot.durationMs
        val displayed = previewSeekTarget ?: queuedSeekTarget ?: pendingSeekTarget ?: snapshot.positionMs
        binding.progress.progress = duration?.takeIf { it > 0 }?.let { ((displayed.toDouble() / it) * 1000).toInt().coerceIn(0, 1000) } ?: 0
        binding.time.text = "${formatTime(displayed)} / ${duration?.let(::formatTime) ?: "--:--"}"
    }
    private fun changeVideo(delta: Int, showEndControls: Boolean = true) {
        val target = itemIndex + delta
        if (target !in items.indices) {
            setControls(showEndControls)
            if (delta > 0 && homeFeed?.current?.invoke()?.hasMore == true) {
                pendingAdvanceId = items.getOrNull(itemIndex)?.id
                binding.status.text = "正在加载更多内容…"
                homeFeed?.requestMore?.invoke(itemIndex)
            }
            else binding.status.text = if (delta < 0) "已经是第一个视频" else "已经是最后一个视频"
            return
        }
        pendingAdvanceId = null
        warmupDirection = if (delta < 0) -1 else 1
        itemIndex = target
        playbackData.index = itemIndex
        startItem()
    }
    private fun renderQueuePage(page: PlaybackQueuePage) {
        if (page.cards === items) return finishPendingAdvance(page)
        val currentId = items.getOrNull(itemIndex)?.id ?: return
        items = if (homeFeed?.keepsOrderOnPrepend == true) {
            if (page.cards.none { it.id == currentId }) return finishPendingAdvance(page)
            appendUniqueFeedItems(items, page.cards) { it.id }
        } else {
            if (page.cards.getOrNull(itemIndex)?.id != currentId) return
            page.cards
        }
        playbackData.items = items
        if (warmup == null && itemIndex + 1 < items.size && snapshot.phase == PlaybackPhase.PLAYING) {
            scheduleNextWarmup(playbackGeneration)
        }
        finishPendingAdvance(page)
    }

    private fun finishPendingAdvance(page: PlaybackQueuePage) {
        if (pendingAdvanceId == null) return
        val failedLive = activeItem?.live == true && snapshot.phase == PlaybackPhase.FAILED
        if (failedLive && !playbackForeground) return
        if (items.getOrNull(itemIndex)?.id == pendingAdvanceId && itemIndex + 1 < items.size) {
            changeVideo(1, showEndControls = !failedLive)
        } else if (!page.loading) {
            pendingAdvanceId = null
            if (failedLive) showPlaybackNotice(R.string.player_live_unavailable)
            binding.status.text = when {
                page.error != null -> "内容加载失败，请重试"
                !page.hasMore -> "已经是最后一个视频"
                else -> "暂时没有新内容，请重试"
            }
        }
    }
    private fun setControls(visible: Boolean) {
        if (!visible && binding.bottomControls.hasFocus()) binding.root.requestFocus()
        binding.bottomControls.isVisible = visible
        // 直播信息胶囊跟随控制层（PureLive 的行为：无控制层时画面纯净）
        binding.liveInfo.isVisible = visible && activeItem?.liveRoom != null
        scheduleControlsHide(restart = true)
    }

    private fun canAutoHideControls(): Boolean =
        ::binding.isInitialized && playbackForeground && binding.bottomControls.isVisible && panel.isEmpty() &&
            (snapshot.phase == PlaybackPhase.PLAYING || snapshot.phase == PlaybackPhase.PAUSED) &&
            remoteSeek == null && queuedSeekTarget == null && pendingSeekTarget == null

    private fun scheduleControlsHide(restart: Boolean = false) {
        if (restart) cancelControlsHide()
        if (hideScheduled || !canAutoHideControls()) return
        hideScheduled = true
        handler.postDelayed(hideControls, 5_000L)
    }

    private fun cancelControlsHide() {
        handler.removeCallbacks(hideControls)
        hideScheduled = false
    }
    private fun configurePlaybackTouch() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val swipeDistance = maxOf(touchSlop * 3f, resources.designPoints(48f).toFloat())
        var downX = 0f
        var downY = 0f
        var tracking = false
        var canSwipe = false
        var moved = false
        binding.root.setOnClickListener {
            if (panel.isEmpty()) {
                if (binding.bottomControls.visibility == View.VISIBLE) setControls(false)
                else showPlaybackControls()
            }
        }
        binding.root.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    tracking = panel.isEmpty()
                    canSwipe = binding.bottomControls.visibility != View.VISIBLE
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    moved = moved || kotlin.math.abs(event.x - downX) > touchSlop ||
                        kotlin.math.abs(event.y - downY) > touchSlop
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tracking = false
                MotionEvent.ACTION_UP -> {
                    if (tracking && panel.isEmpty()) {
                        val dx = kotlin.math.abs(event.x - downX)
                        val dy = event.y - downY
                        if (canSwipe && binding.bottomControls.visibility != View.VISIBLE &&
                            kotlin.math.abs(dy) >= swipeDistance && kotlin.math.abs(dy) > dx
                        ) {
                            changeVideo(if (dy < 0) 1 else -1)
                        } else if (!moved && dx <= touchSlop && kotlin.math.abs(dy) <= touchSlop) {
                            view.performClick()
                        }
                    }
                    tracking = false
                }
            }
            true
        }
    }
    private fun showPlaybackControls() {
        setControls(true)
        binding.playIndicator.requestFocus()
    }
    private fun togglePlayback() {
        when (snapshot.phase) {
            PlaybackPhase.FAILED, PlaybackPhase.ENDED -> startItem()
            PlaybackPhase.PLAYING -> player?.pause()
            else -> player?.play()
        }
    }
    private fun openActions() {
        cancelRemoteSeek()
        if (panel.isEmpty()) settingsPosition = 0
        showPanel("actions")
        binding.panelTitle.setText(R.string.player_settings)
        val item = items[itemIndex]
        val actions: List<Pair<String, () -> Unit>> = if (item.video == null) emptyList() else buildList {
            add("自动连播：${if (playbackPreferences.autoNext) "开" else "关"}" to {
                playbackPreferences.autoNext = !playbackPreferences.autoNext; openActions()
            })
            add("播放倍速：${formatSpeed(playbackPreferences.speed)}" to { openSpeedChoices() })
        }
        val rows = actions.map { it.first }.ifEmpty { listOf("当前直播暂无可用操作") }
        val select: (Int) -> Unit = { index ->
            settingsPosition = index
            actions.getOrNull(index)?.second?.invoke()
        }
        val current = binding.panelList.adapter as? RowAdapter
        if (current?.isSettings == true) current.updateSettings(rows, select)
        else binding.panelList.adapter = RowAdapter(rows, select, isSettings = true)
        focusPanelRow(settingsPosition.coerceIn(rows.indices))
    }

    private fun openLiveQuality() {
        val playback = livePlayback?.takeIf { it.roomId == activeItem?.liveRoom?.id } ?: return
        val choices = playback.qualities.withIndex().distinctBy { it.value }
        if (choices.size < 2) return
        val current = playback.qualities.getOrNull(playback.qualityIndex)
        val selected = choices.indexOfFirst { it.value == current }
        val labels = choices.map { (_, quality) ->
            listOfNotNull(
                quality.name,
                quality.bitrateKbps?.let { "$it kbps" },
                quality.format,
            ).joinToString(" · ")
        }
        showPanel("liveQuality")
        openChoices("直播清晰度", labels, selected, panelName = "liveQuality") { index ->
            val choice = choices[index]
            closePanel()
            selectedLiveCandidate = choice.index
            if (choice.value != current) {
                android.util.Log.i("LanternPlayback", "live quality selected index=${choice.index}")
                startItem()
            }
        }
    }

    private fun openChoices(
        title: String,
        options: List<String>,
        current: Int,
        panelName: String = "choices",
        onSelect: (Int) -> Unit,
    ) {
        panel = panelName
        binding.panelTitle.text = title
        binding.panelList.adapter = RowAdapter(options.mapIndexed { index, label -> if (index == current) "$label  ✓" else label }, onSelect)
        val selected = current.coerceIn(0, options.lastIndex)
        focusPanelRow(selected)
    }
    private fun openSpeedChoices() {
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val selected = speeds.indexOf(playbackPreferences.speed).coerceAtLeast(0)
        openChoices("播放倍速", speeds.map(::formatSpeed), selected) { index ->
            val target = speeds[index]
            val currentPlayer = player
            if (currentPlayer == null || currentPlayer.setSpeed(target.toDouble()) is CommandResult.Rejected) {
                android.widget.Toast.makeText(this, "当前视频暂不支持切换倍速", android.widget.Toast.LENGTH_SHORT).show()
                return@openChoices
            }
            lifecycleScope.launch {
                val generation = currentPlayer.state.value.generation
                val confirmed = kotlinx.coroutines.withTimeoutOrNull(4_000) {
                    currentPlayer.state.first { it.generation == generation && kotlin.math.abs(it.speed - target) < 0.01 }
                }
                if (player !== currentPlayer || currentPlayer.state.value.generation != generation) return@launch
                if (confirmed != null) playbackPreferences.speed = target
                else android.widget.Toast.makeText(this@TvPlayerActivity, "倍速切换未确认", android.widget.Toast.LENGTH_SHORT).show()
                if (panel == "choices") openActions()
            }
        }
    }
    private fun formatSpeed(value: Float): String = if (value == 1f) "1.0x" else "${value}x"
    private fun applyDanmakuAppearance() {
        binding.danmaku.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PT, listOf(26f, 32f, 40f)[playbackPreferences.danmakuSize])
        binding.danmaku.alpha = listOf(0.4f, 0.7f, 1f)[playbackPreferences.danmakuOpacity]
    }
    private fun showPanel(name: String) {
        if (panel.isEmpty()) panelReturnFocus = currentFocus
        if (panel == "comments" && name != panel) clearCommentsPanel()
        panel = name
        cancelControlsHide()
        binding.panel.isVisible = true
        binding.panelList.isVisible = true
    }

    private fun focusPanelRow(position: Int) {
        val adapter = binding.panelList.adapter
        binding.panelList.setSelectedPosition(position, ViewHolderTask { holder ->
            if (panel.isNotEmpty() && binding.panelList.adapter === adapter) holder.itemView.requestFocus()
        })
    }

    private fun closePanel() {
        val wasComments = panel == "comments"
        panel = ""
        if (wasComments) clearCommentsPanel()
        binding.panel.isVisible = false
        setControls(true)
        if (panelReturnFocus?.takeIf { it.isShown }?.requestFocus() != true) binding.root.requestFocus()
        panelReturnFocus = null
    }

    private fun clearCommentsPanel() {
        playbackData.closeComments()
        commentAdapter.submitList(null)
        binding.commentLoading.isVisible = false
        binding.commentEmpty.isVisible = false
        binding.commentRetry.isVisible = false
    }

    private fun maybeLoadMoreComments(position: Int) {
        if (panel != "comments" || position < 0) return
        val state = playbackData.comments.value
        if (!state.failed && state.items.isNotEmpty() && position >= state.items.lastIndex - 3) {
            playbackData.loadComments()
        }
    }

    private fun renderComments(state: PlaybackCommentsState) {
        if (panel != "comments" || state.videoId != activeItem?.video?.id) return
        val hasItems = state.items.isNotEmpty()
        val total = state.total.takeIf { it > 0 } ?: activeItem?.video?.commentCount ?: 0L
        binding.panelTitle.text = if (total > 0) getString(R.string.player_comments_count, total) else getString(R.string.player_comments)
        val focusFirst = hasItems && (commentAdapter.currentList.isEmpty() || binding.commentRetry.hasFocus())
        if (!state.failed && binding.commentRetry.hasFocus()) binding.panel.requestFocus()
        binding.panelList.isVisible = hasItems
        binding.commentLoading.updateLayoutParams<FrameLayout.LayoutParams> {
            gravity = if (hasItems) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
        }
        binding.commentLoading.isVisible = state.loading
        binding.commentEmpty.isVisible = !hasItems && !state.loading && !state.failed
        binding.commentRetry.isVisible = state.failed
        if (state.failed && !hasItems) binding.commentRetry.requestFocus()
        commentAdapter.submitList(state.items) {
            if (panel == "comments" && focusFirst && binding.panelList.adapter === commentAdapter) focusPanelRow(0)
        }
    }
    private fun handleAction(index: Int, item: CardItem) {
        val video = item.video ?: return
        when (index) {
            0 -> {
                showPanel("comments")
                binding.panelList.adapter = commentAdapter
                binding.panel.requestFocus()
                playbackData.openComments(video.id)
                renderComments(playbackData.comments.value)
            }
            1 -> {
                if (video.authorSecUid.isBlank()) { android.widget.Toast.makeText(this, "作者信息不可用", android.widget.Toast.LENGTH_SHORT).show(); return }
                closePanel()
                playbackData.openAuthor(this, video.authorSecUid)
            }
            8 -> {
                danmakuEnabled = !danmakuEnabled
                playbackPreferences.danmakuEnabled = danmakuEnabled
                binding.actionDanmakuLabel.text = if (danmakuEnabled) "弹幕：开" else "弹幕：关"
                if (danmakuEnabled) {
                    loadDanmaku(item)
                } else { danmakuJob?.cancel(); binding.danmaku.animate().cancel(); binding.danmaku.visibility = View.GONE }
            }
        }
    }
    private fun loadDanmaku(item: CardItem) {
        val video = item.video ?: return
        danmakuJob?.cancel()
        danmakuJob = lifecycleScope.launch {
            try {
                val messages = playbackData.danmaku(video.id, video.durationMs)
                if (activeItem?.id == item.id && danmakuEnabled) {
                    danmakuMessages = messages; lastDanmakuPosition = snapshot.positionMs - 1
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (activeItem?.id == item.id) {
                    danmakuEnabled = false; binding.actionDanmakuLabel.text = "弹幕：关"
                    android.widget.Toast.makeText(this@TvPlayerActivity, "弹幕加载失败", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    private fun updateDanmaku(position: Long) {
        if (!danmakuEnabled || danmakuMessages.isEmpty()) return
        val previous = lastDanmakuPosition
        lastDanmakuPosition = position
        if (previous < 0 || position < previous || position - previous > 3000 || binding.danmaku.visibility == View.VISIBLE) return
        val next = danmakuMessages.firstOrNull { it.offsetMs in (previous + 1)..position } ?: return
        binding.danmaku.text = next.text
        binding.danmaku.visibility = View.VISIBLE
        binding.danmaku.post {
            binding.danmaku.translationX = binding.danmaku.width.toFloat()
            val duration = listOf(13_000L, 9_000L, 6_000L)[playbackPreferences.danmakuSpeed]
            binding.danmaku.animate().translationX(-binding.root.width.toFloat()).setDuration(duration).withEndAction { binding.danmaku.visibility = View.GONE }.start()
        }
    }
    private fun saveProgress() {
        val video = activeItem?.video ?: return
        if ((snapshot.mediaInfo?.videoStreamCount ?: 0) == 0) return
        val position = snapshot.positionMs
        val duration = snapshot.durationMs ?: video.durationMs
        if (duration <= 0 || position <= 0) return
        lifecycleScope.launch { playbackData.saveProgress(video, position, duration) }
    }
    private fun placePicture() {
        val ratio = snapshot.mediaInfo?.displayAspectRatio?.toFloat()?.takeIf { it.isFinite() && it > 0 } ?: return
        val w = binding.videoFrame.width; val h = binding.videoFrame.height
        if (w <= 0 || h <= 0) return
        val width: Int; val height: Int
        if (w.toFloat() / h > ratio) { height = h; width = (h * ratio).toInt() } else { width = w; height = (w / ratio).toInt() }
        val old = binding.video.layoutParams as FrameLayout.LayoutParams
        if (old.width != width || old.height != height) { old.width = width; old.height = height; binding.video.layoutParams = old }
    }
    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        val output = Surface(texture)
        surface = output
        player?.setSurface(output)
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        if (activeItem?.live != true || snapshot.phase != PlaybackPhase.PLAYING) return
        lastLiveFrameAtMs = SystemClock.elapsedRealtime()
        if (binding.playbackNotice.isVisible) showPlaybackNotice(null)
        if (binding.videoCover.isVisible) binding.videoCover.isVisible = false
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        releaseVideoSurface()
        return true
    }

    private fun releaseVideoSurface() {
        val output = surface ?: return
        surface = null
        player?.setSurface(null)
        output.release()
    }

    private fun updateKeepScreenOn() {
        val keep = playbackForeground && snapshot.phase in setOf(PlaybackPhase.PREPARING, PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING)
        if (keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    override fun onPause() {
        super.onPause()
    }
    override fun onStart() {
        super.onStart()
        playbackForeground = true
        updateKeepScreenOn()
        scheduleControlsHide()
        homeFeed?.current?.invoke()?.let(::finishPendingAdvance)
    }
    override fun onStop() { playbackForeground = false; warmupJob?.cancel(); warmupJob = null; warmup?.close(); warmup = null; updateKeepScreenOn(); saveProgress(); cancelControlsHide(); handler.removeCallbacks(commitQueuedSeek); cancelRemoteSeek(); queuedSeekTarget = null; player?.pause(); super.onStop() }
    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        warmupJob?.cancel()
        warmup?.close()
        warmup = null
        job?.cancel()
        if (::binding.isInitialized) binding.video.surfaceTextureListener = null
        releaseVideoSurface()
        player?.close()
        player = null
        proxy?.close()
        proxy = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}

private class CommentAdapter : ListAdapter<ShortComment, CommentAdapter.Holder>(object : DiffUtil.ItemCallback<ShortComment>() {
    override fun areItemsTheSame(oldItem: ShortComment, newItem: ShortComment) = oldItem.id == newItem.id
    override fun areContentsTheSame(oldItem: ShortComment, newItem: ShortComment) = oldItem == newItem
}) {
    class Holder(val binding: ItemCommentBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ItemCommentBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val comment = getItem(position)
        with(holder.binding) {
            author.text = comment.nickname
            content.text = comment.text
            likes.text = root.context.getString(R.string.player_comment_likes, comment.likeCount)
            avatarInitial.text = comment.nickname.take(1)
            CardImageLoader.loadAvatar(avatar, comment.avatarUrl)
        }
    }

    override fun onViewRecycled(holder: Holder) {
        CardImageLoader.clear(holder.binding.avatar)
        super.onViewRecycled(holder)
    }
}

private class RowAdapter(
    private var data: List<String>,
    private var onClick: (Int) -> Unit,
    val isSettings: Boolean = false,
) : RecyclerView.Adapter<RowAdapter.Holder>() {
    class Holder(val binding: ItemPlayerRowBinding) : RecyclerView.ViewHolder(binding.root)
    fun updateSettings(rows: List<String>, onSelect: (Int) -> Unit) {
        val previous = data
        data = rows
        onClick = onSelect
        if (previous.size != rows.size) notifyDataSetChanged()
        else rows.indices.filter { previous[it] != rows[it] }.forEach(::notifyItemChanged)
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ItemPlayerRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun getItemCount() = data.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.binding.root.text = data[position]
        holder.binding.root.setOnClickListener { holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let(onClick) }
    }
}

private fun formatTime(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}
