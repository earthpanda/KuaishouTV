package com.dongpiandi.kuaishoutv

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.activity.addCallback
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dongpiandi.kuaishoutv.databinding.ActivityAuthorBinding
import com.dongpiandi.kuaishoutv.databinding.ItemPlayerRowBinding
import com.dongpiandi.kuaishoutv.model.UserProfile
import com.dongpiandi.kuaishoutv.model.VideoCollection
import kotlinx.coroutines.launch

class AuthorActivity : DesignPointsActivity() {
    private lateinit var binding: ActivityAuthorBinding
    private lateinit var viewModel: AuthorViewModel
    private lateinit var loadingIndicator: PageLoadingIndicator
    private var renderedSection: AuthorSection? = null
    private var avatarUrl: String? = null
    private val collectionAdapter = CollectionAdapter { selected ->
        if (viewModel.state.value.section == AuthorSection.COLLECTIONS) {
            viewModel.show(AuthorSection.COLLECTION, selected.id)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::binding.isInitialized) {
            val grid = binding.list
            if (grid.hasFocus() || event.action == KeyEvent.ACTION_UP) grid.onContentGridKey(event)
            if (event.action == KeyEvent.ACTION_DOWN && grid.hasFocus()) {
                val position = grid.findFocus()?.let { grid.findContainingViewHolder(it)?.bindingAdapterPosition }
                if (position != null && position >= 0) {
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && position < VIDEO_GRID_COLUMNS) {
                        if (event.repeatCount == 0) {
                            focusSelectedTab()
                            grid.cancelContentGridKey()
                        }
                        return true
                    }
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.repeatCount == 0) requestMore(position)
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private val videoAdapter = VideoAdapter { index ->
        val page = viewModel.state.value
        if (page.section != renderedSection) return@VideoAdapter
        val videos = page.videos
        if (videos.getOrNull(index) == null) return@VideoAdapter
        PlaybackQueue.items = videos
        PlaybackQueue.index = index
        PlaybackQueue.homeFeed = null
        startActivity(Intent(this, TvPlayerActivity::class.java))
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val authorId = intent.getStringExtra("author_sec_uid").orEmpty()
        if (authorId.isBlank()) { finish(); return }
        viewModel = ViewModelProvider(this, viewModelFactory {
            initializer { AuthorViewModel((application as KuaishouTvApplication).content, authorId) }
        })[AuthorViewModel::class.java]
        binding = ActivityAuthorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        loadingIndicator = PageLoadingIndicator(this, binding.status, followStatusLoading = false)
        binding.avatarInitial.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(198, 237, 146))
        }
        binding.list.configureContentGrid()
        binding.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                var lastVisible = RecyclerView.NO_POSITION
                for (index in 0 until recyclerView.childCount) {
                    val child = recyclerView.getChildAt(index)
                    if (child.bottom > 0 && child.top < recyclerView.height) {
                        lastVisible = maxOf(lastVisible, recyclerView.getChildAdapterPosition(child))
                    }
                }
                requestMore(lastVisible)
            }
        })
        onBackPressedDispatcher.addCallback(this) { navigateBack() }
        binding.works.setOnClickListener { viewModel.show(AuthorSection.WORKS) }
        binding.collections.setOnClickListener { viewModel.show(AuthorSection.COLLECTIONS) }
        binding.works.setOnFocusChangeListener { _, focused ->
            if (focused && viewModel.state.value.section != AuthorSection.WORKS) {
                viewModel.show(AuthorSection.WORKS)
            }
        }
        binding.collections.setOnFocusChangeListener { _, focused ->
            if (focused && viewModel.state.value.section == AuthorSection.WORKS) {
                viewModel.show(AuthorSection.COLLECTIONS)
            }
        }
        binding.status.setOnClickListener { viewModel.retry() }
        render(viewModel.state.value)
        focusSelectedTab()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.profile.collect(::renderProfile) }
            }
        }
    }

    override fun onPause() {
        if (::binding.isInitialized) binding.list.cancelContentGridKey()
        super.onPause()
    }

    private fun navigateBack() {
        if (viewModel.state.value.section == AuthorSection.COLLECTION) {
            binding.collections.requestFocus()
            viewModel.show(AuthorSection.COLLECTIONS)
        } else {
            finish()
        }
    }

    private fun focusSelectedTab() {
        val tab = if (binding.works.isSelected) binding.works else binding.collections
        tab.requestFocus()
    }

    private fun requestMore(position: Int) {
        if (renderedSection == viewModel.state.value.section) viewModel.requestMore(position)
    }

    private fun renderProfile(profile: UserProfile?) {
        val works = viewModel.worksState
        val fallback = works.videos.firstOrNull()?.video
        val name = profile?.nickname?.takeIf { it.isNotBlank() }
            ?: fallback?.authorName?.takeIf { it.isNotBlank() }
            ?: "快手作者"
        binding.authorName.text = name
        binding.avatarInitial.text = name.substring(0, name.offsetByCodePoints(0, 1))
        binding.signature.text = profile?.signature?.takeIf { it.isNotBlank() } ?: "这个人很神秘，什么都没有留下"
        val nextAvatar = profile?.avatarUrl?.takeIf { it.isNotBlank() } ?: fallback?.authorAvatarUrl
        if (avatarUrl != nextAvatar) {
            avatarUrl = nextAvatar
            CardImageLoader.loadAvatar(binding.avatar, nextAvatar)
        }
        binding.followersCount.text = profile?.followerCount?.let(::formatCount) ?: "—"
        binding.likesCount.text = profile?.totalFavorited?.let(::formatCount) ?: "—"
        val total = profile?.awemeCount
        val count = formatCount(works.videos.size.toLong())
        binding.worksCount.text = when {
            total != null && total > 0 -> formatCount(total)
            !works.hasMore -> count
            works.videos.isNotEmpty() -> "$count+"
            else -> "—"
        }
    }

    private fun render(state: AuthorState) {
        val collections = state.section == AuthorSection.COLLECTIONS
        val adapter = if (collections) collectionAdapter else videoAdapter
        val sectionChanged = renderedSection != state.section
        renderedSection = state.section
        binding.works.isSelected = state.section == AuthorSection.WORKS
        binding.collections.isSelected = !binding.works.isSelected
        if (binding.list.adapter !== adapter) binding.list.adapter = adapter
        if (collections) collectionAdapter.submitList(state.collections) else videoAdapter.submit(state.videos)
        if (sectionChanged) {
            binding.list.stopScroll()
            binding.list.setSelectedPosition(0)
        }
        if (state.section == AuthorSection.WORKS) renderProfile(viewModel.profile.value)

        val empty = state.itemCount == 0
        val error = state.error
        loadingIndicator.setLoading(empty && state.loading)
        if (binding.status.hasFocus() && error == null) focusSelectedTab()
        binding.status.isFocusable = error != null
        binding.status.isClickable = error != null
        val status = when {
            error != null -> "$error · 按确定重试"
            empty && !state.loading -> if (collections) "暂无公开合集" else "暂无视频"
            else -> null
        }
        binding.status.text = status
        binding.status.isVisible = status != null
    }

    private fun formatCount(value: Long): String {
        val (divisor, unit) = when {
            value >= 100_000_000 -> 100_000_000L to "亿"
            value >= 10_000 -> 10_000L to "万"
            else -> return value.toString()
        }
        val tenths = value / (divisor / 10)
        val fraction = tenths % 10
        return if (fraction == 0L) "${tenths / 10}$unit" else "${tenths / 10}.$fraction$unit"
    }
}

private class CollectionAdapter(private val click: (VideoCollection) -> Unit) :
    ListAdapter<VideoCollection, CollectionAdapter.Holder>(object : DiffUtil.ItemCallback<VideoCollection>() {
        override fun areItemsTheSame(old: VideoCollection, new: VideoCollection) = old.id == new.id
        override fun areContentsTheSame(old: VideoCollection, new: VideoCollection) = old == new
    }) {
    class Holder(val binding: ItemPlayerRowBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ItemPlayerRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        holder.binding.root.text = "${item.name} · ${item.videoCount}条"
        holder.binding.root.setOnClickListener {
            val currentPosition = holder.bindingAdapterPosition
            if (currentPosition != RecyclerView.NO_POSITION) click(getItem(currentPosition))
        }
    }
}
