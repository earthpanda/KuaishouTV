package com.dongpiandi.kuaishoutv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.app.AlertDialog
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
import android.widget.EditText
import android.widget.Toast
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
import com.dongpiandi.kuaishoutv.data.FavoriteEntry
import com.dongpiandi.kuaishoutv.data.FavoriteStore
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
import com.dongpiandi.kuaishoutv.model.LiveFailureKind
import com.dongpiandi.kuaishoutv.model.LivePlayback
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.LiveResolutionException
import com.dongpiandi.kuaishoutv.model.ShortComment
import com.dongpiandi.kuaishoutv.data.PlaybackPreferences
import com.dongpiandi.kuaishoutv.data.appendUniqueFeedItems

private const val LIVE_STALL_TIMEOUT_MS = 25_000L
private const val LIVE_BUFFER_NOTICE_MS = 2_000L

internal class TvPlayerActivity : TvMetricsActivity(), TextureView.SurfaceTextureListener {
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
    private val liveFailures = LivePlaybackFailures()
    private var lastLiveSwitchAtMs: Long? = null
    private var fillPicture = false
    private var initialLiveRoomId: String? = null
    private var liveWatchingCount: String? = null
    private var liveDanmakuJob: Job? = null
    private var liveDanmakuExhausted = false
    private var liveDanmakuBlockedWords = emptySet<String>()

    private fun controlActions(): List<View> = listOf(
        binding.actionFavorite, binding.actionNext, binding.actionComments, binding.actionAuthor,
        binding.actionFormat, binding.actionFollow,
    )
    private fun liveActions(): List<View> = listOf(
        binding.liveActionFollow, binding.liveActionPause, binding.actionLiveRefresh,
        binding.liveActionDanmaku, binding.liveActionDanmakuSettings, binding.actionLiveQuality,
        binding.liveActionAspect, binding.liveActionChannels,
    )
    private var lastFocusedAction: View? = null

    /** 本地收藏存储（点播专用，与"我的"页共用同一份数据）。 */
    private val favoriteStore by lazy { FavoriteStore(this) }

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
        initialLiveRoomId = savedInstanceState?.getString("initialLiveRoomId") ?: items.getOrNull(itemIndex)?.liveRoom?.id
        binding = ActivityTvPlayerBinding.inflate(layoutInflater)
        binding.video.surfaceTextureListener = this
        setContentView(binding.root)
        playbackPreferences = PlaybackPreferences(this)
        liveDanmakuBlockedWords = playbackPreferences.liveDanmakuBlockedWords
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
        (controlActions() + liveActions()).forEach { view ->
            view.setOnFocusChangeListener { _, focused ->
                if (focused) lastFocusedAction = view
            }
        }
        configurePlaybackTouch()
        binding.playIndicator.setOnClickListener { togglePlayback() }
        binding.actionNext.setOnClickListener { binding.root.requestFocus(); changeVideo(1) }
        binding.actionComments.setOnClickListener { activeItem?.let { handleAction(0, it) } }
        binding.actionAuthor.setOnClickListener { activeItem?.let { handleAction(1, it) } }
        binding.actionLiveRefresh.setOnClickListener { binding.root.requestFocus(); startItem(refreshLive = true) }
        binding.actionLiveQuality.setOnClickListener { openLiveQuality() }
        binding.liveActionPause.setOnClickListener { togglePlayback() }
        binding.liveActionDanmaku.setOnClickListener { activeItem?.let(::toggleDanmaku) }
        binding.liveActionDanmakuSettings.setOnClickListener { openLiveDanmakuSettings() }
        binding.liveActionAspect.setOnClickListener { openAspectChoices() }
        binding.liveActionChannels.setOnClickListener { openLiveChannels() }
        binding.liveActionFollow.setOnClickListener { toggleLiveFollow() }
        binding.actionFormat.setOnClickListener { openFormatActions() }
        binding.actionFollow.setOnClickListener {
            activeItem?.let { item ->
                playbackData.host?.toggleFollow?.invoke(item)
                bindFollowAction(item)
            }
        }
        binding.settingsHint.setOnClickListener { openMenu() }
        // 直播不显示底部控制条（只用右侧 menu）；点播保留原有底部按键，仅新增"收藏"。
        binding.liveActions.isVisible = false
        binding.actionFollow.isVisible = false
        binding.liveActionFollow.isVisible = false
        binding.actionFavorite.setOnClickListener { activeItem?.let(::toggleFavorite) }
        bindFavoriteAction()
        binding.playbackRetry.setOnClickListener { startItem(refreshLive = true) }
        binding.playbackReturnList.setOnClickListener { exitPlayback(focusCurrent = true) }
        binding.commentRetry.setOnClickListener { playbackData.loadComments() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { playbackData.comments.collect(::renderComments) }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    panel == "choices" -> openActions()
                    panel == "speed" || (panel == "aspect" && activeItem?.live == false) -> openFormatActions()
                    panel == "liveDanmakuValue" -> openLiveDanmakuSettings()
                    panel.isNotEmpty() -> closePanel()
                    remoteSeek != null -> cancelRemoteSeek()
                    binding.bottomControls.visibility == View.VISIBLE -> setControls(false)
                    else -> exitPlayback()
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("initialLiveRoomId", initialLiveRoomId)
    }

    private fun exitPlayback(focusCurrent: Boolean = false) {
        val roomId = if (focusCurrent) activeItem?.liveRoom?.id else initialLiveRoomId
        roomId?.let { playbackData.host?.onLiveExit?.invoke(it) }
        finish()
    }

    private fun startItem(refreshLive: Boolean = false) {
        val item = items.getOrNull(itemIndex) ?: return
        pendingAdvanceId = null
        val generation = ++playbackGeneration
        val startedAt = SystemClock.elapsedRealtime()
        val nextCandidate = warmup?.takeIf { it.itemId == item.id }
        val wasWarmed = nextCandidate?.warmed == true
        saveProgress()
        if (activeItem?.live != item.live && panel.isNotEmpty()) closePanel()
        val roomChanged = activeItem?.id != item.id
        if (roomChanged) {
            if (panel == "liveQuality") closePanel()
            selectedLiveCandidate = 0
            livePlayback = null
            liveDanmakuExhausted = false
            liveWatchingCount = null
            binding.liveDanmaku.clear()
        }
        if (panel == "comments" && activeItem?.id != item.id) closePanel()
        activeItem = item
        bindFavoriteAction()
        binding.liveDanmaku.isVisible = item.liveRoom != null && playbackData.host != null && playbackPreferences.liveDanmakuEnabled
        if (roomChanged) observeLiveDanmaku(item.liveRoom)
        job?.cancel()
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
        android.util.Log.i("KuaishouPlayback", "switch handoff elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=${preparedPlayer != null}")
        proxy?.close(); proxy = null
        snapshot = PlaybackSnapshot()
        handledEnd = false
        lastProgressSave = 0; restoreMs = 0; restored = false
        cancelRemoteSeek()
        handler.removeCallbacks(commitQueuedSeek)
        queuedSeekTarget = null
        pendingSeekTarget = null
        if (binding.liveError.hasFocus()) binding.root.requestFocus()
        binding.liveError.isVisible = false
        binding.videoCover.visibility = View.VISIBLE
        lastLiveFrameAtMs = 0L
        showPlaybackNotice(if (item.live) R.string.player_loading else null)
        CardImageLoader.loadCover(binding.videoCoverImage, item.cover)
        binding.title.text = item.title.ifBlank { "视频" }
        binding.eyebrow.text = playbackData.directRequest?.subtitle ?: item.video?.let {
            "@${item.author}   赞 ${it.likeCount} · 评论 ${it.commentCount}   ${formatTime(it.durationMs)}"
        } ?: "直播 · ${item.author}"
        val liveRoom = item.liveRoom
        if (liveRoom != null) {
            binding.liveTitle.text = item.title.ifBlank { liveRoom.ownerName.ifBlank { "快手直播" } }
            binding.liveBadge.text = if (playbackData.directRequest == null) "直播中" else playbackData.directRequest?.badge
            binding.liveBadge.isVisible = !binding.liveBadge.text.isNullOrBlank()
            binding.liveAvatar.isVisible = playbackData.directRequest == null
            CardImageLoader.loadCover(binding.liveAvatar, liveRoom.ownerAvatarUrl)
        }
        binding.title.isVisible = true
        binding.eyebrow.isVisible = false
        binding.videoProgressControls.isVisible = true
        binding.videoActionControls.isVisible = true
        binding.liveActions.isVisible = false
        binding.liveActionPause.text = "暂停"
        binding.actionComments.visibility = View.GONE
        binding.actionAuthor.visibility = View.GONE
        binding.actionFormatLabel.text = "倍速/画面"
        bindFollowAction(item)
        renderLiveControls()
        binding.status.text = "正在加载"
        setControls(false)
        job = lifecycleScope.launch {
            var searchingForPicture = false
            try {
                if (previousStop != null && kotlinx.coroutines.withTimeoutOrNull(4_000) { previousStop.completion.await() } != true) {
                    binding.status.text = "播放器仍在释放，请稍后重试"
                    if (item.live) finishFailedLive(generation) else setControls(true)
                    return@launch
                }
                if (stopWait === previousStop) stopWait = null
                restoreMs = item.video?.let { video ->
                    playbackData.resumePosition(video)
                } ?: 0L
                android.util.Log.i("KuaishouPlayback", "switch prepared elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=${preparedPlayer != null} restore=${restoreMs > 1000}")
                val candidates = item.playbackUrls()
                val urls = if (item.live) candidates else nextCandidate?.urls ?: mediaRoutes.order(candidates)
                if (!item.live) android.util.Log.i("KuaishouPlayback", "source candidates=${urls.size}")
                var retries = 0
                val requestedLiveCandidate = selectedLiveCandidate
                var liveCandidate = requestedLiveCandidate
                var nextLiveFallback = 0
                var forceLiveRefresh = refreshLive
                var refreshedOnAuthorizationFailure = false
                var outputFallback = false
                var lastPosition = restoreMs
                while (true) {
                val mediaUrl = item.liveRoom?.let {
                    val resolution = playbackData.resolveLive(it, forceLiveRefresh, liveCandidate)
                    if (generation != playbackGeneration) return@launch
                    livePlayback = resolution
                    renderLiveControls()
                    val quality = resolution.qualities.getOrNull(resolution.qualityIndex)
                    android.util.Log.i("KuaishouPlayback", "live source quality=${quality?.name} bitrateKbps=${quality?.bitrateKbps} format=${quality?.format}")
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
                android.util.Log.i("KuaishouPlayback", "switch command elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=${created === preparedPlayer} accepted=${result !is CommandResult.Rejected}")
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
                        android.util.Log.i("KuaishouPlayback", "playing elapsedMs=${SystemClock.elapsedRealtime() - startedAt} warmed=$wasWarmed standby=${created === preparedPlayer}")
                    }
                    if (value.phase == PlaybackPhase.PLAYING && !warmupScheduled) {
                        warmupScheduled = true
                        scheduleNextWarmup(generation)
                    }
                    if (!speedApplied && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) {
                        if (!item.live) {
                            speedApplied = true
                            created.setSpeed(playbackPreferences.speed.toDouble())
                        } else if (value.speed != 1.0) {
                            speedApplied = true
                            created.setSpeed(1.0)
                        }
                    }
                    val playing = value.phase == PlaybackPhase.PLAYING
                    if (item.live) {
                        binding.liveActionPause.text = if (value.phase == PlaybackPhase.PAUSED) "继续" else "暂停"
                    }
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
                    }
                    if (value.phase == PlaybackPhase.FAILED) { pendingSeekTarget = null; queuedSeekTarget = null; cancelRemoteSeek(); handler.removeCallbacks(commitQueuedSeek) }
                    val target = pendingSeekTarget
                    if (target != null && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - pendingSeekStartedMs
                        if (kotlin.math.abs(value.positionMs - target) <= 2000 ||
                            (value.phase == PlaybackPhase.PLAYING && value.positionMs > target && value.positionMs - target <= elapsed + 2000)) {
                            android.util.Log.i("KuaishouPlayback", "seek completed positionMs=${value.positionMs} targetMs=$target")
                            pendingSeekTarget = null
                            if (queuedSeekTarget != null && remoteSeek == null) handler.post(commitQueuedSeek)
                        } else if (elapsed > 10_000) {
                            android.util.Log.w("KuaishouPlayback", "seek timed out positionMs=${value.positionMs} targetMs=$target")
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
                val liveAccessLimited = item.live && bridge.upstreamFailureCode in listOf(401, 403, 429)
                val liveFailureKind = if (liveAccessLimited || item.live && code == PlaybackErrorCode.SOURCE_IO) {
                    LiveFailureKind.NETWORK
                } else LiveFailureKind.PLAYBACK
                if (item.live && failure.phase == PlaybackPhase.ENDED && rejection == null) {
                    finishFailedLive(generation)
                    break
                }
                if (missingVideo) {
                    searchingForPicture = true
                    showPlaybackNotice(R.string.player_no_video_stream)
                    setControls(false)
                    created.pause()
                }
                if (!item.live && (code == PlaybackErrorCode.SOURCE_IO || missingVideo)) mediaRoutes.recordFailure(mediaUrl)
                android.util.Log.w("KuaishouPlayback", "playback failed code=$code missingVideo=$missingVideo positionMs=$lastPosition retry=$retries")
                if (!outputFallback && code == PlaybackErrorCode.OUTPUT_FAILED) {
                    // Reopen the same media after a renderer failure, not the next URL.
                    standbyDecoderEnabled = false
                    warmupJob?.cancel(); warmupJob = null
                    warmup?.close(); warmup = null
                    warmupScheduled = false
                    val release = retirePlayer(created)
                    if (kotlinx.coroutines.withTimeoutOrNull(4_000) { release.completion.await() } != true) {
                        binding.status.text = "播放器仍在释放，请稍后重试"
                        if (item.live) finishFailedLive(generation, liveFailureKind) else if (!searchingForPicture) setControls(true)
                        break
                    }
                    if (stopWait === release) stopWait = null
                    proxy?.close(); proxy = null
                    outputFallback = true
                    android.util.Log.i("KuaishouPlayback", "reopen source after output failure sourceAttempt=$retries")
                    speedApplied = false
                    restoreMs = lastPosition
                    restored = false
                    binding.videoCover.visibility = View.VISIBLE
                    binding.status.text = "正在重新加载"
                    setControls(false)
                    if (item.live) showPlaybackNotice(R.string.player_loading)
                    continue
                }
                if (!item.live && searchingForPicture && retries >= urls.lastIndex) {
                    snapshot = failure.copy(phase = PlaybackPhase.FAILED)
                    updateKeepScreenOn()
                    android.util.Log.i("KuaishouPlayback", "skip no video attempts=${retries + 1} candidates=${urls.size}")
                    changeVideo(1, showEndControls = false)
                    break
                }
                if (!searchingForPicture && ((!liveAccessLimited && code != PlaybackErrorCode.SOURCE_IO) || retries >= 2)) {
                    if (item.live) finishFailedLive(generation, liveFailureKind)
                    break
                }
                retries++
                if (item.liveRoom != null) {
                    forceLiveRefresh = liveAccessLimited && !refreshedOnAuthorizationFailure
                    if (forceLiveRefresh) {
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
                    if (item.live) finishFailedLive(generation, liveFailureKind) else if (!searchingForPicture) setControls(true)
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
                    val resolution = e as? LiveResolutionException
                    android.util.Log.w("KuaishouPlayback", "live load failed type=${e.javaClass.simpleName} reason=${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
                    val kind = resolution?.kind ?: LiveFailureKind.PLAYBACK
                    finishFailedLive(generation, kind, resolution?.roomRefreshFailed == true)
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

    private suspend fun finishFailedLive(
        generation: Long,
        kind: LiveFailureKind = LiveFailureKind.PLAYBACK,
        roomRefreshFailed: Boolean = false,
    ) {
        yield()
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
        if (generation != playbackGeneration || isFinishing) return
        snapshot = snapshot.copy(phase = PlaybackPhase.FAILED)
        updateKeepScreenOn()
        player?.let(::retirePlayer)
        proxy?.close()
        proxy = null
        val failure = liveFailures.record(kind, roomRefreshFailed)
        android.util.Log.w("KuaishouPlayback", "live playback exhausted index=$itemIndex kind=${failure.kind} consecutive=${failure.consecutive} breaker=${failure.categoryUnavailable}")
        if (panel.isNotEmpty()) closePanel()
        showLiveRetry(failure)
    }

    private fun showLiveRetry(failure: LivePlaybackFailures.State) {
        setControls(false)
        showPlaybackNotice(null)
        binding.liveErrorTitle.text = if (failure.categoryUnavailable) "该分类直播暂不可用" else "该直播暂时无法播放"
        binding.liveErrorDetail.text = when (failure.kind) {
            LiveFailureKind.NO_CANDIDATES -> "直播流解析失败（0 候选）"
            LiveFailureKind.OFFLINE -> "房间已下播"
            LiveFailureKind.NETWORK -> "当前网络无法获取直播流，请切换网络后重试"
            LiveFailureKind.PLAYBACK -> ""
        }
        binding.liveErrorDetail.isVisible = binding.liveErrorDetail.text.isNotEmpty()
        binding.liveError.isVisible = true
        binding.playbackRetry.requestFocus()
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
        if (event.action == KeyEvent.ACTION_DOWN && activeItem?.live == true) {
            android.util.Log.i(
                "KuaishouPlayback",
                "live key=${event.keyCode} panel=$panel controls=${binding.bottomControls.isVisible} " +
                    "focus=${currentFocus?.javaClass?.simpleName}"
            )
        }
        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
            scheduleControlsHide(restart = true)
        }
        if (binding.liveError.isVisible) return super.dispatchKeyEvent(event)
        if (panel.isNotEmpty()) {
            if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_SETTINGS) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) closePanel()
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN &&
                binding.panelList.hasFocus()) maybeLoadMoreComments(binding.panelList.selectedPosition)
            if (event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
                if (event.action == KeyEvent.ACTION_DOWN && panel != "comments") {
                    val count = binding.panelList.adapter?.itemCount ?: 0
                    if (count > 0) {
                        val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                        focusPanelRow((binding.panelList.selectedPosition + delta).coerceIn(0, count - 1))
                    }
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        val controlsVisible = binding.bottomControls.visibility == View.VISIBLE
        if (activeItem?.live == true) {
            if (dispatchLiveControls(event, controlsVisible)) return true
            if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS || event.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) return true
            if (controlsVisible && event.keyCode in setOf(
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                )
            ) {
                if ((liveActions() + controlActions()).any { it.hasFocus() }) return super.dispatchKeyEvent(event)
                // 直播页 OK 不再唤出底部交互界面；右侧 menu 只由 MENU 键打开。
                return true
            }
        }
        val actionsFocused = controlActions().any { it.hasFocus() }
        val playFocused = binding.playIndicator.hasFocus()
        if (controlsVisible && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && !playFocused) binding.playIndicator.requestFocus()
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !actionsFocused) {
                    (lastFocusedAction?.takeIf { it.visibility == View.VISIBLE }
                        ?: controlActions().firstOrNull { it.isShown })?.requestFocus()
                }
            }
            return true
        }
        if (actionsFocused && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val actions = controlActions().filter { it.isShown }
                val index = actions.indexOfFirst { it.hasFocus() }
                val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                actions.getOrNull((index + delta).coerceIn(0, actions.lastIndex))?.requestFocus()
            }
            return true
        }
        if (actionsFocused && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            return super.dispatchKeyEvent(event)
        }
        val supported = event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        if (!supported) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            // 控制条显示时，左右键在可见按钮之间移动光标；控制条隐藏时才做快进/快退。
            if (controlsVisible) {
                val actions = controlActions().filter { it.isShown }
                if (actions.isNotEmpty()) {
                    val focusedIndex = actions.indexOfFirst { it.hasFocus() }
                    val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                    val target = if (focusedIndex >= 0) {
                        actions[(focusedIndex + delta).coerceIn(0, actions.lastIndex)]
                    } else {
                        if (delta > 0) actions.first() else actions.last()
                    }
                    target.requestFocus()
                }
                return true
            }
            handleSeekKey(event)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> openMenu()
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> changeVideo(-1)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> changeVideo(1)
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                showPlaybackControls()
                togglePlayback()
            }
            else -> {
                // 点播：OK 维持原来的播放/暂停语义；菜单只由 MENU 键唤出。
                showPlaybackControls()
                if (controlsVisible) togglePlayback()
            }
        }
        return true
    }

    private fun dispatchLiveControls(event: KeyEvent, controlsVisible: Boolean): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (!controlsVisible) {
                        setControls(true)
                    } else if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        // 控制条已显示：↓ 把焦点送进动作行（收藏/下一个）
                        (controlActions().firstOrNull { it.isShown })?.requestFocus()
                    } else {
                        binding.playIndicator.requestFocus()
                    }
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && controlsVisible) {
                    val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                    // 只要焦点在任意可见按钮上，左右键就只移动光标，不换台。
                    val actions = (controlActions() + liveActions()).filter { it.isShown }.distinct()
                    val index = actions.indexOfFirst { it.hasFocus() }
                    if (index < 0) switchLiveChannel(delta)
                    else {
                        val next = (index + delta).coerceIn(0, actions.lastIndex)
                        if (next != index) actions[next].requestFocus()
                    }
                }
            }
            else -> return false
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
        android.util.Log.i("KuaishouPlayback", "seek submitted: positionMs=${snapshot.positionMs} targetMs=$target accepted=${result is CommandResult.Accepted}")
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
        binding.progress.progress = if (activeItem?.live == true) binding.progress.max
            else duration?.takeIf { it > 0 }?.let { ((displayed.toDouble() / it) * 1000).toInt().coerceIn(0, 1000) } ?: 0
        binding.time.text = if (activeItem?.live == true) "直播中"
            else "${formatTime(displayed)} / ${duration?.let(::formatTime) ?: "--:--"}"
    }
    private fun changeVideo(delta: Int, showEndControls: Boolean = true) {
        // 直播：「下一条」就是切到下一个直播间。
        if (activeItem?.live == true) {
            switchLiveChannel(delta)
            return
        }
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

    private fun openLiveChannels() {
        val actions = buildList<Pair<String, () -> Unit>> {
            items.getOrNull(itemIndex - 1)?.let { previous ->
                add("上一个：${previous.author.ifBlank { previous.title }}" to { switchLiveChannel(-1) })
            }
            items.getOrNull(itemIndex + 1)?.let { next ->
                add("下一个：${next.author.ifBlank { next.title }}" to { switchLiveChannel(1) })
            }
            add("返回列表" to { exitPlayback(focusCurrent = true) })
        }
        showPanel("liveChannels")
        openChoices("换台", actions.map { it.first }, -1, "liveChannels") { actions[it].second() }
    }

    private fun switchLiveChannel(delta: Int) {
        val targetIndex = itemIndex + delta
        val target = items.getOrNull(targetIndex)?.takeIf { it.live } ?: return
        val now = SystemClock.elapsedRealtime()
        if (lastLiveSwitchAtMs?.let { now - it < 1_500L } == true) return
        lastLiveSwitchAtMs = now
        val previous = itemIndex
        if (panel.isNotEmpty()) closePanel()
        itemIndex = targetIndex
        playbackData.index = targetIndex
        android.util.Log.i("KuaishouPlayback", "live switch from=$previous to=$targetIndex source=user")
        val direction = if (delta < 0) "上一个" else "下一个"
        android.widget.Toast.makeText(this, "$direction：${target.author.ifBlank { target.title }}", android.widget.Toast.LENGTH_SHORT).show()
        startItem()
    }

    private fun renderQueuePage(page: PlaybackQueuePage) {
        if (activeItem?.live == true && (binding.liveError.isVisible || page.error != null)) return
        if (page.cards === items) return finishPendingAdvance(page)
        val currentId = items.getOrNull(itemIndex)?.id ?: return
        items = if (activeItem?.live == true || homeFeed?.keepsOrderOnPrepend == true) {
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
        if (pendingAdvanceId == null || activeItem?.live == true) return
        if (items.getOrNull(itemIndex)?.id == pendingAdvanceId && itemIndex + 1 < items.size) {
            changeVideo(1)
        } else if (!page.loading) {
            pendingAdvanceId = null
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
        val swipeDistance = maxOf(touchSlop * 3f, resources.tvScale(48f).toFloat())
        var downX = 0f
        var downY = 0f
        var tracking = false
        var canSwipe = false
        var moved = false
        binding.playbackTouchTarget.setOnClickListener {
            if (panel.isEmpty()) {
                val show = !binding.bottomControls.isVisible
                if (show) showPlaybackControls() else setControls(false)
                android.util.Log.i("KuaishouPlayback", "touch controlsVisible=$show")
            }
        }
        binding.playbackTouchTarget.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    tracking = panel.isEmpty()
                    canSwipe = activeItem?.live != true && binding.bottomControls.visibility != View.VISIBLE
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
                            if (!binding.liveError.isVisible) view.performClick()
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
        if (activeItem?.live == true) focusLiveControls() else binding.playIndicator.requestFocus()
    }
    private fun togglePlayback() {
        when (snapshot.phase) {
            PlaybackPhase.FAILED, PlaybackPhase.ENDED -> startItem()
            PlaybackPhase.PLAYING -> player?.pause()
            else -> player?.play()
        }
    }
    private fun openMenu() = openSceneMenu()

    /**
     * 统一右侧浮层菜单：直播与点播共用同一个面板，只按场景组装不同选项。
     * 收起（返回/左键）后焦点回到画面，不丢失。
     */
    private fun openSceneMenu() {
        val item = activeItem ?: return
        cancelRemoteSeek()
        showPanel("sceneMenu")
        binding.panelTitle.text = if (item.live) "直播设置" else "播放设置"
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        if (item.live) {
            entries += "暂停 / 继续" to { closePanel(); togglePlayback() }
            entries += (if (playbackPreferences.liveDanmakuEnabled) "弹幕：开" else "弹幕：关") to {
                toggleDanmaku(item)
                openSceneMenu()
            }
            entries += "弹幕设置" to { openLiveDanmakuSettings() }
            entries += "清晰度" to { openLiveQuality() }
            entries += (if (fillPicture) "画面比例：填满" else "画面比例：原比例") to { openAspectChoices() }
            entries += "刷新" to { closePanel(); startItem(refreshLive = true) }
            entries += "换台（返回列表）" to { closePanel(); exitPlayback(focusCurrent = true) }
        } else {
            // 点播：底部按键已齐全，右侧 menu 只补底部没有的两项。
            entries += "播放倍速：${formatSpeed(playbackPreferences.speed)}" to { openSpeedChoices() }
            entries += (if (fillPicture) "画面比例：填满" else "画面比例：原比例") to { openAspectChoices() }
        }
        val rows = entries.map { it.first }
        binding.panelList.adapter = RowAdapter(rows, { index -> entries.getOrNull(index)?.second?.invoke() }, isSettings = true)
        focusPanelRow(0)
        android.util.Log.i("KuaishouPlayback", "player menu open live=${item.live} items=${rows.size}")
    }

    /** 收藏 / 取消收藏当前点播视频（本地存储，不依赖登录）。 */
    private fun toggleFavorite(item: CardItem) {
        val room = item.liveRoom
        if (item.live && room != null) {
            val entry = FavoriteEntry(
                id = "live:${room.id}",
                title = room.title.ifBlank { room.ownerName },
                author = room.ownerName,
                cover = room.coverUrl ?: room.ownerAvatarUrl,
                durationText = "直播",
                durationMs = 0L,
                urls = emptyList(),
                savedAt = 0L,
                kind = "live",
                roomId = room.id,
                category = playbackData.host?.liveCategoryName,
            )
            val added = favoriteStore.toggle(entry)
            Toast.makeText(this, if (added) "已收藏直播" else "已取消收藏", Toast.LENGTH_SHORT).show()
            android.util.Log.i(
                "KuaishouFavorite",
                "favorite ${if (added) "add" else "remove"} live=${room.id} total=${favoriteStore.size()}"
            )
            bindFavoriteAction()
            return
        }
        val video = item.video ?: return
        val entry = FavoriteEntry(
            id = video.id,
            title = video.description,
            author = video.authorName,
            cover = video.coverUrl,
            durationText = formatTime(video.durationMs),
            durationMs = video.durationMs,
            urls = video.playUrls,
            savedAt = 0L,
        )
        val added = favoriteStore.toggle(entry)
        Toast.makeText(this, if (added) "已收藏" else "已取消收藏", Toast.LENGTH_SHORT).show()
        android.util.Log.i(
            "KuaishouFavorite",
            "favorite ${if (added) "add" else "remove"} id=${video.id} total=${favoriteStore.size()}"
        )
        bindFavoriteAction()
    }

    private fun bindFavoriteAction() {
        if (!::binding.isInitialized) return
        val item = activeItem ?: items.getOrNull(itemIndex)
        val live = item?.live == true
        binding.actionFavorite.isVisible = true
        val favoriteId = if (live) item?.liveRoom?.id?.let { "live:$it" } else item?.id
        val favorite = favoriteId?.let { favoriteStore.contains(it) } == true
        binding.actionFavoriteLabel.text = if (favorite) "已收藏" else "收藏"
        binding.actionFavoriteLabel.alpha = if (favorite) 1f else 0.9f
    }

    private fun focusLiveControls() {
        (lastFocusedAction?.takeIf { it in liveActions() } ?: binding.liveActionPause).requestFocus()
    }

    private fun renderLiveControls() {
        val item = activeItem?.takeIf { it.live } ?: return
        // 直播：与点播一致的控制条形态，进度条固定满格并标注"直播中"，不可拖动。
        binding.videoProgressControls.isVisible = true
        binding.progress.progress = binding.progress.max
        binding.time.text = "直播中"
        // 直播底部只保留"收藏"和"下一个"，其余按钮隐藏。
        binding.actionComments.isVisible = false
        binding.actionAuthor.isVisible = false
        binding.actionFormat.isVisible = false
        binding.actionFollow.isVisible = false
        binding.actionFavorite.isVisible = true
        binding.actionNext.isVisible = true
        val quality = livePlayback?.let { it.qualities.getOrNull(it.qualityIndex) }?.let {
            listOfNotNull(it.name.takeIf(String::isNotBlank), it.bitrateKbps?.toString()).joinToString(" ")
        }?.takeIf(String::isNotBlank)
        binding.actionLiveQuality.text = "清晰度：${quality ?: "自动"}"
        binding.liveActionAspect.text = if (fillPicture) "比例：填充" else "比例：原比例"
        binding.liveActionDanmaku.text = if (playbackPreferences.liveDanmakuEnabled) "弹幕：开" else "弹幕：关"
        binding.liveSubtitle.text = listOfNotNull(
            (playbackData.directRequest?.subtitle ?: item.author).takeIf(String::isNotBlank),
            liveWatchingCount?.let { "🔥 $it 人在线" },
            playbackData.host?.liveCategoryName,
            quality,
        ).joinToString(" · ")
    }

    private fun observeLiveDanmaku(room: LiveRoom?) {
        liveDanmakuJob?.cancel()
        if (room == null) return
        val host = playbackData.host ?: return
        liveDanmakuJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (liveDanmakuExhausted) return@repeatOnLifecycle
                try {
                    host.liveDanmaku(room).collect { event ->
                        liveWatchingCount = event.watchingCount
                        renderLiveControls()
                        if (event.errorMessage != null) {
                            liveDanmakuExhausted = true
                            Toast.makeText(this@TvPlayerActivity, event.errorMessage, Toast.LENGTH_SHORT).show()
                        } else {
                            val report: (Int) -> Unit = { shown ->
                                android.util.Log.i("KuaishouLive", "danmaku poll room=${event.roomId} feeds=${event.feedCount} " +
                                    "comments=${event.commentCount} shown=$shown cursor=${event.cursor.orEmpty()} " +
                                    "watch=${event.watchingCount.orEmpty()} unique=${event.messages.size}")
                            }
                            if (playbackPreferences.liveDanmakuEnabled) {
                                binding.liveDanmaku.submit(event.messages.map { it.text }, report)
                                if (event.emptyStreak == 5) {
                                    Toast.makeText(this@TvPlayerActivity, "暂无弹幕", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                report(0)
                            }
                        }
                    }
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (error: Exception) {
                    liveDanmakuExhausted = true
                    android.util.Log.w("KuaishouPlayback", "live danmaku failed type=${error.javaClass.simpleName}")
                    Toast.makeText(this@TvPlayerActivity, "弹幕连接失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun toggleLiveFollow() {
        val item = activeItem ?: return
        val following = playbackData.host?.toggleFollow?.invoke(item)
        val message = when (following) {
            true -> "已关注 ${item.author}"
            false -> "已取消关注 ${item.author}"
            null -> "关注功能开发中"
        }
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
        renderLiveControls()
    }

    private fun showLiveFollowMenu() {
        val item = activeItem?.takeIf { it.live } ?: return
        showPlaybackControls()
        val following = playbackData.host?.followState?.invoke(item)
        val label = when (following) {
            true -> "取消关注"
            false -> "关注该作者"
            null -> "关注功能开发中"
        }
        showPanel("liveFollow")
        openChoices(item.author.ifBlank { "主播" }, listOf(label), 0, "liveFollow") {
            closePanel()
            toggleLiveFollow()
        }
    }

    private fun bindFollowAction(item: CardItem) {
        // B 步：关注功能下线，播放页不再显示任何关注按钮。
        binding.actionFollow.isVisible = false
    }

    private fun openFormatActions() {
        if (activeItem?.live == true) {
            openAspectChoices()
            return
        }
        showPanel("format")
        openChoices("播放设置", listOf("播放倍速", "画面比例"), 0, panelName = "format") { index ->
            if (index == 0) openSpeedChoices(fromFormat = true) else openAspectChoices()
        }
    }

    private fun openAspectChoices() {
        showPanel("aspect")
        openChoices("画面比例", listOf("保持原比例", "裁切铺满"), if (fillPicture) 1 else 0, panelName = "aspect") { index ->
            fillPicture = index == 1
            placePicture()
            closePanel()
            renderLiveControls()
        }
    }

    private fun openActions() {
        if (activeItem?.live == true) return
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
        if (choices.isEmpty()) return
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
                android.util.Log.i("KuaishouPlayback", "live quality selected index=${choice.index}")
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
    private fun openSpeedChoices(fromFormat: Boolean = false) {
        if (activeItem?.live == true) return
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val selected = speeds.indexOf(playbackPreferences.speed).coerceAtLeast(0)
        openChoices("播放倍速", speeds.map(::formatSpeed), selected, panelName = if (fromFormat) "speed" else "choices") { index ->
            if (activeItem?.live == true) return@openChoices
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
                if (panel == "speed") closePanel()
            }
        }
    }

    private fun openLiveDanmakuSettings(selected: Int = 0) {
        val region = listOf("上半屏", "全屏", "下半屏")
        val size = listOf("小", "中", "大")
        val opacity = listOf("40%", "70%", "100%")
        val labels = listOf("显示区域", "透明度", "字号")
        val choices = listOf(region, opacity, size)
        val current = listOf(playbackPreferences.liveDanmakuRegion, playbackPreferences.danmakuOpacity, playbackPreferences.danmakuSize)
        val options = labels.indices.map { "${labels[it]}：${choices[it][current[it]]}" } +
            "屏蔽词：${liveDanmakuBlockedWords.size} 个"
        showPanel("liveDanmaku")
        openChoices("直播弹幕设置", options, selected, "liveDanmaku") { setting ->
            if (setting == labels.size) {
                editLiveDanmakuBlockedWords(setting)
                return@openChoices
            }
            openChoices(labels[setting], choices[setting], current[setting], "liveDanmakuValue") { value ->
                when (setting) {
                    0 -> playbackPreferences.liveDanmakuRegion = value
                    1 -> playbackPreferences.danmakuOpacity = value
                    2 -> playbackPreferences.danmakuSize = value
                }
                applyDanmakuAppearance()
                openLiveDanmakuSettings(setting)
            }
        }
    }

    private fun editLiveDanmakuBlockedWords(selected: Int) {
        val input = EditText(this).apply {
            hint = "用逗号或换行分隔"
            setText(liveDanmakuBlockedWords.joinToString("，"))
            setSelection(length())
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("弹幕屏蔽词")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                liveDanmakuBlockedWords = input.text.toString().split(',', '，', '\n')
                    .map(String::trim).filter(String::isNotEmpty).toSet()
                playbackPreferences.liveDanmakuBlockedWords = liveDanmakuBlockedWords
                applyDanmakuAppearance()
            }
            .create()
        dialog.setOnDismissListener { openLiveDanmakuSettings(selected) }
        dialog.setOnShowListener {
            input.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
        dialog.show()
    }

    private fun formatSpeed(value: Float): String = if (value == 1f) "1.0x" else "${value}x"
    private fun applyDanmakuAppearance() {
        val size = listOf(26f, 32f, 40f)[playbackPreferences.danmakuSize]
        val opacity = listOf(0.4f, 0.7f, 1f)[playbackPreferences.danmakuOpacity]
        binding.liveDanmaku.configure(playbackPreferences.liveDanmakuRegion, size, opacity, liveDanmakuBlockedWords)
    }
    private fun showPanel(name: String) {
        if (panel.isEmpty()) panelReturnFocus = currentFocus
        if (panel == "comments" && name != panel) clearCommentsPanel()
        panel = name
        binding.panelKeyHint.text = if (name == "comments")
            "↑↓ 选择 · OK 确认 · 返回关闭"
        else "↑↓ 选择 · ←→ 调整 · OK 确认 · 返回关闭"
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
        }
    }
    private fun toggleDanmaku(item: CardItem) {
        if (item.live) {
            val room = item.liveRoom
            if (room == null || playbackData.host == null) {
                Toast.makeText(this, "当前直播暂无弹幕来源", Toast.LENGTH_SHORT).show()
                return
            }
            val enabled = !playbackPreferences.liveDanmakuEnabled
            playbackPreferences.liveDanmakuEnabled = enabled
            binding.liveDanmaku.isVisible = enabled
            if (!enabled) binding.liveDanmaku.clear()
            if (enabled && liveDanmakuExhausted) {
                liveDanmakuExhausted = false
                observeLiveDanmaku(room)
            }
            renderLiveControls()
            return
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
        if ((w.toFloat() / h > ratio) != fillPicture) {
            height = h
            width = (h * ratio).toInt()
        } else {
            width = w
            height = (w / ratio).toInt()
        }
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
        if (lastLiveFrameAtMs == 0L) liveFailures.onFrame()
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
    override fun onStop() { playbackForeground = false; warmupJob?.cancel(); warmupJob = null; warmup?.close(); warmup = null; updateKeepScreenOn(); saveProgress(); cancelControlsHide(); handler.removeCallbacks(commitQueuedSeek); cancelRemoteSeek(); queuedSeekTarget = null; binding.liveDanmaku.clear(); player?.pause(); super.onStop() }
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
