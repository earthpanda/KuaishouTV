package com.dongpiandi.kuaishoutv

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged

/** Page loading indicator with a status-label fallback for existing callers. */
internal class PageLoadingIndicator(
    private val activity: Activity,
    status: TextView,
    followStatusLoading: Boolean = true,
) {
    private val host = activity.findViewById<FrameLayout>(android.R.id.content)
    private val icon = ImageView(activity).apply {
        setImageResource(R.drawable.lantern_loading_indicator)
        imageTintList = ColorStateList.valueOf(Color.rgb(50, 131, 245))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val card = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val inset = resources.designPoints(24f)
        setPadding(inset, inset, inset, inset)
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#CC20232B"))
            cornerRadius = resources.designPoints(16f).toFloat()
        }
        elevation = resources.designPoints(16f).toFloat()
        addView(icon, LinearLayout.LayoutParams(resources.designPoints(32f), resources.designPoints(32f)))
        contentDescription = "加载中"
        visibility = View.GONE
    }
    private val spinner = ObjectAnimator.ofFloat(icon, View.ROTATION, 0f, 360f).apply {
        duration = 800
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
    }

    init {
        host.addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        status.doAfterTextChanged { text ->
            val message = text?.toString().orEmpty()
            if (message.startsWith("加载失败") || message.startsWith("账号资料加载失败")) {
                android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_LONG).show()
            }
            if (followStatusLoading) {
                setLoading(message.startsWith("正在加载") || message.startsWith("正在读取账号资料"))
            }
        }
        (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.addObserver(
            object : androidx.lifecycle.DefaultLifecycleObserver {
                override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                    if (card.visibility == View.VISIBLE && !spinner.isStarted) spinner.start()
                }
                override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
                    spinner.cancel()
                    icon.rotation = 0f
                }
                override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                    spinner.cancel()
                }
            }
        )
    }

    fun setLoading(loading: Boolean) {
        card.visibility = if (loading) View.VISIBLE else View.GONE
        if (loading) {
            val started = (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState
                ?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) ?: true
            if (started && !spinner.isStarted) spinner.start()
        } else if (spinner.isStarted) {
            spinner.cancel()
            icon.rotation = 0f
        }
    }
}
