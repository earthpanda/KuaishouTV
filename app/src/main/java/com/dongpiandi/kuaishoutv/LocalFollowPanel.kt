package com.dongpiandi.kuaishoutv

import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.dongpiandi.kuaishoutv.data.LocalCreator
import com.dongpiandi.kuaishoutv.data.LocalFollowStore.Companion.creatorId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class LocalFollowPanel(
    private val activity: LanternActivity,
    private val tab: View,
    private val scroll: ScrollView,
    private val goToRecommendations: () -> Unit,
    private val beforePlayback: () -> Unit,
    restoredFocus: String?,
) {
    private val app get() = activity.application as KuaishouTvApplication
    private val follows get() = app.follows
    private val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(32.dp, 20.dp, 32.dp, 20.dp)
    }
    var focusKey: String? = restoredFocus
        private set
    private var rows = emptyList<LocalCreator>()
    private var opening: Job? = null
    private val controls = linkedMapOf<String, View>()

    init {
        scroll.addView(content, ViewGroup.LayoutParams(-1, -2))
    }

    fun focusList(): Boolean = (controls[focusKey] ?: controls.values.firstOrNull())?.requestFocus() == true

    fun leave() {
        opening?.cancel()
    }

    fun handleKey(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_INFO && scroll.hasFocus()) {
            val creator = rows.firstOrNull { it.id == focusKey } ?: return false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) openManage(creator)
            return true
        }
        return false
    }

    fun render(creators: List<LocalCreator>) {
        if (controls.isNotEmpty() && rows == creators) return
        val restoreFocus = scroll.hasFocus()
        val offset = scroll.scrollY
        val previousFocus = focusKey
        val previousIndex = rows.indexOfFirst { it.id == previousFocus }.coerceAtLeast(0)
        rows = creators
        content.removeAllViews()
        controls.clear()
        if (creators.isEmpty()) {
            label("还没有关注，去推荐页或直播间点关注", 20f)
            val button = TextView(activity).apply {
                text = "去推荐"
                textSize = 18f
                gravity = Gravity.CENTER
                setPadding(16.dp, 10.dp, 16.dp, 10.dp)
                setTextColor(activity.getColorStateList(R.color.lantern_home_tab_text))
            }
            bindControl(button, "recommend", goToRecommendations)
            content.addView(button, LinearLayout.LayoutParams(-2, -2))
            controls["recommend"] = button
        }
        for (creator in creators) {
            val row = creatorRow(creator)
            content.addView(row, LinearLayout.LayoutParams(-1, 64.dp).apply { bottomMargin = 8.dp })
            controls[creator.id] = row
        }
        val views = controls.values.toList()
        views.forEachIndexed { index, view ->
            view.nextFocusUpId = views.getOrNull(index - 1)?.id ?: tab.id
            view.nextFocusDownId = views.getOrNull(index + 1)?.id ?: view.id
            view.nextFocusLeftId = view.id
            view.nextFocusRightId = view.id
        }
        if (restoreFocus) {
            val target = controls[previousFocus] ?: views.getOrNull(previousIndex.coerceAtMost(views.lastIndex))
            if (scroll.isShown && (activity.currentFocus == null || scroll.hasFocus() || tab.hasFocus())) {
                target?.requestFocus()
            }
        } else if (offset > 0) {
            scroll.post { if (scroll.isShown && !scroll.hasFocus()) scroll.scrollTo(0, offset) }
        }
    }

    private fun creatorRow(creator: LocalCreator): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(14.dp, 0, 14.dp, 0)
        }
        bindControl(row, creator.id) { openCreator(creator) }
        row.setOnLongClickListener { openManage(creator); true }
        val avatar = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF3C4141.toInt())
            }
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(avatar, LinearLayout.LayoutParams(43.dp, 43.dp).apply { marginEnd = 12.dp })
        CardImageLoader.loadCover(avatar, creator.avatarUrl)
        val details = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        val timestamp = DateUtils.getRelativeTimeSpanString(
            creator.updatedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS,
        )
        val source = if (creator.source == "live") "直播" else "视频"
        details.addView(TextView(activity).apply {
            text = creator.name
            textSize = 19f
            setTextColor(0xFFFFFFFF.toInt())
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        details.addView(TextView(activity).apply {
            text = "$source · 更新于 $timestamp"
            textSize = 14f
            setTextColor(0xFFCCD2D0.toInt())
        })
        return row
    }

    private fun bindControl(view: View, key: String, click: () -> Unit) {
        view.id = View.generateViewId()
        view.setBackgroundResource(R.drawable.lantern_home_tab_background)
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.setOnClickListener { click() }
        view.setOnFocusChangeListener { _, focused -> if (focused) focusKey = key }
    }

    private fun openManage(creator: LocalCreator) {
        AlertDialog.Builder(activity).setTitle(creator.name)
            .setItems(arrayOf("取消关注")) { _, _ ->
                follows.remove(creator.id)
                Toast.makeText(activity, "已取消关注 ${creator.name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun openCreator(creator: LocalCreator) {
        if (opening?.isActive == true) return
        focusKey = creator.id
        opening = activity.lifecycleScope.launch {
            if (creator.source == "live") {
                val room = creator.room
                if (room != null) {
                    try {
                        val stream = app.content.resolveLive(room, forceRefresh = true, candidateIndex = 0)
                        beforePlayback()
                        activity.playKuaishou(listOf(CardItem(room.id, room.title, room.ownerName, room.coverUrl, stream.streamUrl, liveRoom = room, live = true)), 0)
                        return@launch
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        // The host room may have gone offline after it was saved.
                        android.util.Log.w("KuaishouLive", "followed room open failed type=${error.javaClass.simpleName}")
                    }
                }
                Toast.makeText(activity, "主播当前未开播或直播暂不可用", Toast.LENGTH_SHORT).show()
            } else {
                val cached = app.content.cachedRecommendations().filter { it.creatorId() == creator.id }
                val cards = (cached + creator.videos).distinctBy { it.id }.mapNotNull(::cardForVideo)
                if (cards.isEmpty()) Toast.makeText(activity, "暂无可播放的作品", Toast.LENGTH_SHORT).show()
                else {
                    beforePlayback()
                    activity.playKuaishou(cards, 0)
                }
            }
        }
    }

    private fun label(text: CharSequence, size: Float) {
        content.addView(TextView(activity).apply {
            this.text = text
            textSize = size
            setPadding(12.dp, 12.dp, 12.dp, 6.dp)
            setTextColor(0xFFE2E6E4.toInt())
        })
    }

    private val Int.dp get() = (this * activity.resources.displayMetrics.density + 0.5f).toInt()
}
