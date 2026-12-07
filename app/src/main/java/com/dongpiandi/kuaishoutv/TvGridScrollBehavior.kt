package com.dongpiandi.kuaishoutv

import android.os.SystemClock
import android.view.KeyEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import androidx.leanback.widget.BaseGridView
import kotlin.math.abs
import kotlin.math.max

/** PlayTV's D-pad scrolling timings for single, rapid, and held navigation. */
internal class TvGridScrollBehavior(private val density: Float) : BaseGridView.SmoothScrollByBehavior {
    private enum class Input { SINGLE, RAPID, HELD }
    private val single = PathInterpolator(0.3f, 0.35f, 0.15f, 0.89f)
    private val rapid = DecelerateInterpolator(1.5f)
    private val held = PathInterpolator(0f, 0.3f, 0.2f, 0.95f)
    private var input = Input.SINGLE
    private var lastKey = 0
    private var lastDown = 0L
    private var heldKey = KeyEvent.KEYCODE_UNKNOWN
    val isHeld: Boolean get() = heldKey != KeyEvent.KEYCODE_UNKNOWN
    var suppressFocusVisuals = false
    var startColumn: Int? = null
    var focusRestoreAttempts = 0
    var focusRestoreVersion = 0
    val isSinglePress: Boolean get() = input == Input.SINGLE
    val isRecentlyNavigated: Boolean get() = SystemClock.uptimeMillis() - lastDown < 300L

    fun onKeyDown(event: KeyEvent) {
        if (event.repeatCount > 0) heldKey = event.keyCode
        val now = SystemClock.uptimeMillis()
        input = when {
            event.repeatCount > 0 -> Input.HELD
            lastKey != 0 && isHorizontal(lastKey) == isHorizontal(event.keyCode) && now - lastDown < 400L -> Input.RAPID
            else -> Input.SINGLE
        }
        lastKey = event.keyCode
        lastDown = now
    }

    fun onKeyUp(keyCode: Int): Boolean {
        if (keyCode != heldKey) return false
        clearHeldKey()
        return true
    }

    fun clearHeldKey() {
        heldKey = KeyEvent.KEYCODE_UNKNOWN
    }

    private fun isHorizontal(key: Int) = key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT

    override fun configSmoothScrollByInterpolator(dx: Int, dy: Int): Interpolator = when (input) {
        Input.SINGLE -> single
        Input.RAPID -> rapid
        Input.HELD -> held
    }

    override fun configSmoothScrollByDuration(dx: Int, dy: Int): Int {
        val distanceDp = max(abs(dx), abs(dy)) / density.coerceAtLeast(0.1f)
        return when (input) {
            Input.SINGLE -> (110 + distanceDp * 0.55f).toInt().coerceIn(160, 300)
            Input.RAPID -> (90 + distanceDp * 0.40f).toInt().coerceIn(130, 230)
            Input.HELD -> (70 + distanceDp * 0.30f).toInt().coerceIn(100, 180)
        }
    }
}
