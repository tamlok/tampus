package com.eddyizm.tempus.ui.fragment

import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.annotation.OptIn
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.eddyizm.tempus.R
import com.eddyizm.tempus.databinding.FragmentPlaylistPageBinding
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PlaylistLandscapeTest {
    @Test
    fun actionsStayAbovePlayerAsBottomInsetsChange() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val config = Configuration().apply {
                orientation = Configuration.ORIENTATION_LANDSCAPE
                fontScale = 1.3f
            }
            val context = ContextThemeWrapper(
                instrumentation.targetContext.createConfigurationContext(config), R.style.AppTheme
            )
            val page = FragmentPlaylistPageBinding.inflate(LayoutInflater.from(context))
            val root = page.root
            val pane = requireNotNull(page.playlistDetailsPane)
            page.playlistNameLabel.text = "Long playlist name\nsecond line"
            PlaylistPageFragment.applyLandscapePlayerInsets(pane)
            fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
            val height = dp(280)
            val peek = context.resources.getDimensionPixelSize(R.dimen.bottom_sheet_peek_height)

            fun layoutWithInset(type: Int, bottom: Int): Int {
                val insets = WindowInsetsCompat.Builder()
                    .setInsets(type, Insets.of(0, 0, 0, bottom)).build()
                ViewCompat.dispatchApplyWindowInsets(pane, insets)
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(dp(720), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                )
                root.layout(0, 0, root.measuredWidth, height)
                for (button in listOf(page.playlistPagePlayButton, page.playlistPageShuffleButton)) {
                    val bounds = Rect()
                    button.getDrawingRect(bounds)
                    root.offsetDescendantRectToMyCoords(button, bounds)
                    assertTrue("Action clipped: $bounds", bounds.height() > 0 &&
                        bounds.top >= page.animToolbar.bottom && bounds.bottom <= height - peek - bottom)
                }
                return page.playlistPageButtonLayout.bottom
            }

            val bars = WindowInsetsCompat.Type.navigationBars()
            val initial = layoutWithInset(bars, 0)
            val raised = layoutWithInset(bars, dp(48))
            assertEquals(raised, layoutWithInset(bars, dp(48)))
            if (Build.VERSION.SDK_INT >= 29) {
                assertEquals(raised, layoutWithInset(WindowInsetsCompat.Type.mandatorySystemGestures(), dp(48)))
            }
            assertEquals(initial, layoutWithInset(bars, 0))
        }
    }
}
