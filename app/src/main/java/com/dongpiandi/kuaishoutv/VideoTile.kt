package com.dongpiandi.kuaishoutv

import android.content.Context
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

class VideoTile @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    private lateinit var durationView: TextView

    init {
        clipToOutline = true
    }

    override fun onViewAdded(child: View) {
        super.onViewAdded(child)
        if (child.id == R.id.duration) durationView = child as TextView
    }

    fun setDuration(durationMs: Long?) {
        setDurationText(durationMs?.takeIf { it > 0 }?.let(::formatVideoDuration))
    }

    internal fun setDurationText(value: String?) {
        val duration = value.orEmpty()
        if (!TextUtils.equals(durationView.text, duration)) durationView.text = duration
        val visibility = if (duration.isEmpty()) View.GONE else View.VISIBLE
        if (durationView.visibility != visibility) durationView.visibility = visibility
    }

    internal fun hideDuration() {
        durationView.visibility = View.GONE
    }
}
