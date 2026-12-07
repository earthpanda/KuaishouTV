package com.dongpiandi.kuaishoutv

import android.app.Activity
import android.view.KeyEvent
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager

/** Pause this activity's in-flight image requests during a held D-pad movement. */
internal class NavigationImagePause(private val activity: Activity) {
    private var heldKey = KeyEvent.KEYCODE_UNKNOWN
    private var pausedManager: RequestManager? = null

    fun onKeyEvent(event: KeyEvent, grid: RecyclerView) {
        if (!isContentDirection(event.keyCode)) return
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
            heldKey = event.keyCode
            if (pausedManager == null) {
                val manager = Glide.with(activity)
                if (!manager.isPaused) {
                    manager.pauseRequests()
                    pausedManager = manager
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP && event.keyCode == heldKey) {
            heldKey = KeyEvent.KEYCODE_UNKNOWN
            resumeWhenIdle(grid)
        }
    }

    fun resumeWhenIdle(grid: RecyclerView) {
        if (heldKey == KeyEvent.KEYCODE_UNKNOWN && grid.scrollState == RecyclerView.SCROLL_STATE_IDLE) release()
    }

    fun release() {
        heldKey = KeyEvent.KEYCODE_UNKNOWN
        pausedManager?.resumeRequests()
        pausedManager = null
    }
}
