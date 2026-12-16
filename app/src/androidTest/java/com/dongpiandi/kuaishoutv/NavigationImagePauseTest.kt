package com.dongpiandi.kuaishoutv

import android.view.KeyEvent
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bumptech.glide.Glide
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NavigationImagePauseTest {
    @Test
    fun heldNavigationPausesAndRestoresOnlyItsOwnRequests() {
        ActivityScenario.launch(KuaishouActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val manager = Glide.with(activity)
                val grid = RecyclerView(activity)
                val pause = NavigationImagePause(activity)
                val down = KeyEvent.KEYCODE_DPAD_DOWN
                fun event(action: Int, code: Int, repeat: Int = 0) = KeyEvent(0, 0, action, code, repeat)

                manager.resumeRequests()
                pause.onKeyEvent(event(KeyEvent.ACTION_DOWN, down), grid)
                assertFalse(manager.isPaused)
                pause.onKeyEvent(event(KeyEvent.ACTION_DOWN, down, 1), grid)
                assertTrue(manager.isPaused)
                pause.onKeyEvent(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT), grid)
                assertTrue(manager.isPaused)
                pause.onKeyEvent(event(KeyEvent.ACTION_UP, down), grid)
                assertFalse(manager.isPaused)

                manager.pauseRequests()
                pause.onKeyEvent(event(KeyEvent.ACTION_DOWN, down, 1), grid)
                pause.onKeyEvent(event(KeyEvent.ACTION_UP, down), grid)
                assertTrue(manager.isPaused)
                manager.resumeRequests()
            }
        }
    }
}
