package com.eddyizm.tempus.ui.fragment

import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.eddyizm.tempus.R
import com.eddyizm.tempus.databinding.PlayerBodyBottomSheetBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerTouchTest {
    @Test
    fun emptySpaceBlocksTouchesButPlayerControlsStillReceiveThem() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, R.style.AppTheme)
            val screen = FrameLayout(context)
            val home = View(context).apply { isClickable = true }
            screen.addView(home)
            val player = PlayerBodyBottomSheetBinding.inflate(LayoutInflater.from(context), screen, true)
            val control = View(context).apply { isClickable = true }
            player.playerControllerContainer.addView(control, 100, 100)
            val size = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            screen.measure(size, size)
            screen.layout(0, 0, 400, 400)

            fun tap(position: Float, expectedTarget: View) {
                val downTime = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, position, position, 0)
                try {
                    assertTrue(screen.dispatchTouchEvent(event))
                    assertTrue(expectedTarget.isPressed)
                    assertEquals(expectedTarget === home, home.isPressed)
                    event.action = MotionEvent.ACTION_UP
                    screen.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }

            tap(200f, player.root)
            tap(50f, control)
            assertFalse(player.root.isFocusable)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, player.root.importantForAccessibility)
            player.root.visibility = View.GONE
            tap(200f, home)
        }
    }
}
