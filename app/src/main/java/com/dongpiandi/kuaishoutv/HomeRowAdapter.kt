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
) : RecyclerView.Adapter<HomeRowAdapter.Holder>() {
    private companion object {
        val titleTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val focusedState = intArrayOf(android.R.attr.state_focused)
    }
    private data class Row(val index: Int, val cards: List<CardItem>)

    private val differ = AsyncListDiffer(this, object : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(oldItem: Row, newItem: Row) = oldItem.index == newItem.index
        override fun areContentsTheSame(oldItem: Row, newItem: Row) = oldItem == newItem
    })
    private var latest = emptyList<CardItem>()
    private val precreatedCards = ArrayDeque<Card>()

    fun submit(items: List<CardItem>) {
        if (latest == items) return
        latest = items.toList()
        differ.submitList(latest.chunked(VIDEO_GRID_COLUMNS).mapIndexed { index, cards -> Row(index, cards) })
    }

    internal class Card(
        val root: View,
        val tile: VideoTile,
        private val title: TextView,
        private val cover: CardCoverState,
        private val focusRing: Drawable?,
        private val normalTitleColor: Int,
        private val focusedTitleColor: Int,
    ) {
        private var boundItem: CardItem? = null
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
            if (item != null) {
                val nextTitle = item.title.ifBlank { "视频" }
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
            root.contentDescription = null
            setFocusVisual(focused = false, animate = false)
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

        val titleColors = context.getColorStateList(R.color.lantern_card_title)
        val title = TextView(context).apply {
            id = R.id.title
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            typeface = titleTypeface
            setTextColor(titleColors.defaultColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PT, 21f)
        }
        root.addView(title, FrameLayout.LayoutParams(match, resources.designPoints(28f)).apply {
            topMargin = resources.designPoints(200.1f)
        })
        return Card(
            root, tile, title, CardCoverState(cover),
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
        }
        scheduleAttachedCover(holder)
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
