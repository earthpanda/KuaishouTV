package com.dongpiandi.kuaishoutv

import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.AsyncListDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView

/** A RecyclerView item is a row; its five cards remain independently focusable. */
internal class HomeRowAdapter(
    private val onClick: (Int) -> Unit,
    private val onFollow: ((CardItem) -> Unit)? = null,
    private val isFollowing: ((CardItem) -> Boolean)? = null,
) : RecyclerView.Adapter<HomeRowAdapter.Holder>() {
    private companion object {
        val titleTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val focusedState = intArrayOf(android.R.attr.state_focused)
    }
    private data class Row(val cards: List<CardItem>)

    private val differ = AsyncListDiffer(this, object : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(oldItem: Row, newItem: Row) = oldItem.cards.first().id == newItem.cards.first().id
        override fun areContentsTheSame(oldItem: Row, newItem: Row) = oldItem == newItem
    })
    private var latest = emptyList<CardItem>()
    private var listCommitted = true
    private var afterCommit: (() -> Unit)? = null
    private val precreatedCards = ArrayDeque<Card>()

    fun submit(items: List<CardItem>, onCommitted: (() -> Unit)? = null) {
        if (onCommitted != null) afterCommit = onCommitted
        if (latest == items) {
            if (listCommitted) finishCommit()
            return
        }
        latest = items.toList()
        listCommitted = false
        differ.submitList(latest.chunked(VIDEO_GRID_COLUMNS).map(::Row), ::finishCommit)
    }

    private fun finishCommit() {
        listCommitted = true
        val action = afterCommit
        afterCommit = null
        action?.invoke()
    }

    fun focusedCardId(grid: RecyclerView): String? {
        val focus = grid.findFocus() ?: return null
        val holder = grid.findContainingViewHolder(focus) as? Holder ?: return null
        return holder.cards.firstOrNull { it.root.hasFocus() }?.itemId
    }

    internal class Card(
        val root: View,
        val tile: VideoTile,
        private val title: TextView,
        private val subtitle: TextView,
        private val liveBadge: TextView,
        private val followBadge: TextView?,
        private val cover: CardCoverState,
        private val focusRing: Drawable?,
        private val normalTitleColor: Int,
        private val focusedTitleColor: Int,
    ) {
        private var boundItem: CardItem? = null
        val itemId get() = boundItem?.id
        private var detailsPending = false
        private var showsFocus = false

        fun setFocusVisual(focused: Boolean, animate: Boolean) {
            if (showsFocus != focused) {
                showsFocus = focused
                tile.foreground = if (focused) focusRing else null
                title.setTextColor(if (focused) focusedTitleColor else normalTitleColor)
            }
            applyCardFocus(tile, focused, animate)
        }

        fun bind(item: CardItem?) {
            root.visibility = if (item == null) View.GONE else View.VISIBLE
            if (boundItem == item) return

            boundItem = item
            detailsPending = item != null
            tile.hideDuration()
            root.contentDescription = null
            cover.prepare(item?.cover)
            val room = item?.liveRoom
            liveBadge.visibility = if (room != null) View.VISIBLE else View.GONE
            subtitle.visibility = if (room != null) View.VISIBLE else View.GONE
            if (room != null) {
                // 参照快手TV原版直播卡片：主播名 · N人在线
                val viewers = room.viewerText.trim()
                subtitle.text = listOfNotNull(
                    room.ownerName.trim().takeIf { it.isNotEmpty() },
                    viewers.takeIf { it.isNotEmpty() }?.let { "$it 人在线" },
                ).joinToString(" · ")
            }
            if (item != null) {
                val nextTitle = item.title.ifBlank { if (room != null) "直播" else "视频" }
                if (!TextUtils.equals(title.text, nextTitle)) title.text = nextTitle
            }
        }

        fun loadPendingContent(): Boolean {
            val item = boundItem ?: return false
            if (!detailsPending) return false
            detailsPending = false
            val duration = item.video?.durationMs?.takeIf { it > 0 }?.let(::formatVideoDuration)
            tile.setDurationText(duration)
            root.contentDescription = listOfNotNull(
                item.title.takeIf { it.isNotBlank() },
                item.author.takeIf { it.isNotBlank() },
                duration,
            ).joinToString("，")
            cover.load()
            return true
        }

        fun recycle() {
            cover.clear()
            boundItem = null
            detailsPending = false
            tile.hideDuration()
            liveBadge.visibility = View.GONE
            followBadge?.visibility = View.GONE
            subtitle.visibility = View.GONE
            root.contentDescription = null
            setFocusVisual(focused = false, animate = false)
        }

        fun updateFollowBadge(isFollowing: (CardItem) -> Boolean) {
            val visible = boundItem?.let(isFollowing) == true
            followBadge?.visibility = if (visible) View.VISIBLE else View.GONE
        }
    }

    internal class Holder(row: FrameLayout, val cards: List<Card>) : RecyclerView.ViewHolder(row), CardCoverHolder {
        override fun loadPendingCover(): Boolean {
            for (card in cards) {
                if (card.root.hasFocus() && card.loadPendingContent()) return true
            }
            for (card in cards) {
                if (!card.root.hasFocus() && card.loadPendingContent()) return true
            }
            return false
        }
    }

    // Create one card per idle step so that preparing a row fits between frames.
    fun prewarmStep(parent: RecyclerView) {
        if (parent.adapter !== this) return
        precreatedCards.addLast(createCard(parent))
        if (precreatedCards.size == VIDEO_GRID_COLUMNS) {
            parent.recycledViewPool.putRecycledView(createViewHolder(parent, 0))
        }
    }

    private fun createCard(parent: ViewGroup): Card {
        val context = parent.context
        val resources = parent.resources
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val root = FrameLayout(context).apply {
            isFocusable = true
            isClickable = true
            defaultFocusHighlightEnabled = false
            clipChildren = false
            clipToPadding = false
        }
        val tile = VideoTile(context).apply {
            id = R.id.tile
            setBackgroundResource(R.drawable.lantern_video_card_placeholder)
            isDuplicateParentStateEnabled = true
        }
        val cover = ImageView(context).apply {
            id = R.id.cover
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        tile.addView(cover, FrameLayout.LayoutParams(match, match))
        val duration = TextView(context, null, 0, R.style.LanternCardDuration).apply {
            id = R.id.duration
            visibility = View.GONE
        }
        tile.addView(duration, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            resources.designPoints(26f),
            Gravity.BOTTOM or Gravity.END,
        ).apply {
            marginEnd = resources.designPoints(8f)
            bottomMargin = marginEnd
        })
        root.addView(tile, FrameLayout.LayoutParams(match, resources.designPoints(188.1f)))

        // 直播中角标（参照快手TV直播卡片右上角红标）
        val liveBadge = TextView(context).apply {
            id = R.id.live_badge
            text = "直播中"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_PT, 16f)
            setBackgroundResource(R.drawable.lantern_live_badge)
            setPadding(
                resources.designPoints(8f), resources.designPoints(3f),
                resources.designPoints(8f), resources.designPoints(4f),
            )
            visibility = View.GONE
            isDuplicateParentStateEnabled = true
        }
        tile.addView(liveBadge, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply {
            topMargin = resources.designPoints(8f)
            marginEnd = resources.designPoints(8f)
        })
        val followBadge = if (isFollowing != null) TextView(context).apply {
            text = "已关注"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_PT, 16f)
            setBackgroundResource(R.drawable.lantern_home_tab_background)
            val padding = resources.designPoints(6f)
            setPadding(padding, padding, padding, padding)
            visibility = View.GONE
            tile.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                topMargin = padding
                marginStart = padding
            })
        } else null

        val titleColors = context.getColorStateList(R.color.lantern_card_title)
        val title = TextView(context).apply {
            id = R.id.title
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            typeface = titleTypeface
            setTextColor(titleColors.defaultColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PT, 20f)
        }
        root.addView(title, FrameLayout.LayoutParams(match, resources.designPoints(26f)).apply {
            topMargin = resources.designPoints(194f)
        })

        // 副行：主播名 · N人在线（仅直播卡片显示）
        val subtitle = TextView(context).apply {
            id = R.id.subtitle
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(context.getColor(R.color.lantern_home_foreground_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_PT, 15f)
            visibility = View.GONE
        }
        root.addView(subtitle, FrameLayout.LayoutParams(match, resources.designPoints(18f)).apply {
            topMargin = resources.designPoints(219f)
        })

        return Card(
            root, tile, title, subtitle, liveBadge, followBadge, CardCoverState(cover),
            context.getDrawable(R.drawable.lantern_video_card_border),
            titleColors.defaultColor, titleColors.getColorForState(focusedState, titleColors.defaultColor),
        ).also { configureCardFocus(root, tile, it::setFocusVisual) }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val resources = parent.resources
        val width = resources.designPoints(334.4f)
        val gap = resources.designPoints(28f)
        val row = FrameLayout(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(width * VIDEO_GRID_COLUMNS + gap * (VIDEO_GRID_COLUMNS - 1), resources.designPoints(236f))
            clipChildren = false
            clipToPadding = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val cards = (0 until VIDEO_GRID_COLUMNS).map { column ->
            val card = if (precreatedCards.isEmpty()) createCard(parent) else precreatedCards.removeFirst()
            val params = FrameLayout.LayoutParams(width, resources.designPoints(236f)).apply {
                marginStart = column * (width + gap)
            }
            row.addView(card.root, params)
            card
        }
        val holder = Holder(row, cards)
        cards.forEachIndexed { column, card ->
            if (onFollow != null) card.root.setOnLongClickListener {
                val item = differ.currentList.getOrNull(holder.bindingAdapterPosition)?.cards?.getOrNull(column)
                    ?: return@setOnLongClickListener false
                onFollow.invoke(item)
                true
            }
            card.root.setOnClickListener {
                val rowIndex = holder.bindingAdapterPosition
                if (rowIndex == RecyclerView.NO_POSITION) return@setOnClickListener
                val index = rowIndex * VIDEO_GRID_COLUMNS + column
                val shown = differ.currentList.getOrNull(rowIndex)?.cards?.getOrNull(column)
                val current = latest.getOrNull(index)
                if (shown != null && current != null && shown.id == current.id &&
                    (shown.liveRoom != null) == (current.liveRoom != null)) onClick(index)
            }
        }
        return holder
    }

    override fun getItemCount() = differ.currentList.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val items = differ.currentList[position].cards
        holder.cards.forEachIndexed { index, card ->
            card.bind(items.getOrNull(index))
            isFollowing?.let(card::updateFollowBadge)
        }
        scheduleAttachedCover(holder)
    }

    override fun onViewAttachedToWindow(holder: Holder) {
        super.onViewAttachedToWindow(holder)
        isFollowing?.let { matches -> holder.cards.forEach { it.updateFollowBadge(matches) } }
    }

    fun refreshFollowBadges(grid: RecyclerView) {
        val matches = isFollowing ?: return
        for (index in 0 until grid.childCount) {
            val holder = grid.getChildViewHolder(grid.getChildAt(index)) as? Holder ?: continue
            holder.cards.forEach { it.updateFollowBadge(matches) }
        }
    }

    override fun onViewRecycled(holder: Holder) {
        holder.cards.forEach { it.recycle() }
        super.onViewRecycled(holder)
    }

    override fun onFailedToRecycleView(holder: Holder): Boolean {
        holder.cards.forEach { it.tile.animate().cancel() }
        return !holder.itemView.hasTransientState()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        precreatedCards.clear()
        super.onDetachedFromRecyclerView(recyclerView)
    }
}
