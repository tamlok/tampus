package com.eddyizm.tempus.ui.player

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.widget.ImageViewCompat
import androidx.fragment.app.Fragment
import androidx.media3.common.util.UnstableApi
import androidx.viewpager2.widget.ViewPager2
import com.eddyizm.tempus.R
import com.eddyizm.tempus.ui.activity.MainActivity
import com.eddyizm.tempus.ui.fragment.PlayerBottomSheetFragment
import com.eddyizm.tempus.ui.fragment.PlayerLyricsFragment
import com.google.android.material.color.MaterialColors

/**
 * Coordinates the 3-state player lyrics display mode (Artwork, Lyrics, Lyrics above controls)
 * and keeps persistence, layout constraints, inline lyrics fragment lifecycle, and bottom-sheet
 * drag state in sync while keeping fork changes isolated from PlayerControllerFragment.
 */
@UnstableApi
class PlayerLyricsModeController(
    private val host: Fragment,
    private val rootLayout: ConstraintLayout,
    private val coverViewPager: ViewPager2,
    private val lyricsButton: ImageButton,
    private val inlineLyricsContainer: FrameLayout?,
    private val ratingContainer: View?,
) {
    private var savedMode: PlayerLyricsDisplayMode = PlayerLyricsDisplayMode.loadSaved()
    private var effectiveMode: PlayerLyricsDisplayMode = PlayerLyricsDisplayMode.ARTWORK
    private var sheetExpanded: Boolean = true
    private var userDraggingFromLyrics: Boolean = false
    private var pendingReconcile: Boolean = false
    private var inlineConstraintsApplied: Boolean = false
    private val layoutChangeListener = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
        if (bottom - top != oldBottom - oldTop) {
            reconcile(smooth = false)
        }
    }

    private val pageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageScrollStateChanged(state: Int) {
            super.onPageScrollStateChanged(state)
            if (state == ViewPager2.SCROLL_STATE_DRAGGING) {
                userDraggingFromLyrics = sheetExpanded && effectiveMode == PlayerLyricsDisplayMode.LYRICS
            } else if (state == ViewPager2.SCROLL_STATE_IDLE) {
                userDraggingFromLyrics = false
            }
        }

        override fun onPageSelected(position: Int) {
            super.onPageSelected(position)
            val swipedMode = PlayerLyricsDisplayMode.resolveUserPagerSwipe(
                currentEffective = effectiveMode,
                selectedPosition = position,
                sheetExpanded = sheetExpanded,
                userDraggingFromLyrics = userDraggingFromLyrics,
            )
            userDraggingFromLyrics = false
            if (swipedMode != null) {
                savedMode = swipedMode
                PlayerLyricsDisplayMode.save(swipedMode)
                effectiveMode = swipedMode
                applyPresentation(smooth = false, updatePager = false)
            }
        }
    }

    fun attach(initialExpanded: Boolean) {
        sheetExpanded = initialExpanded
        rootLayout.addOnLayoutChangeListener(layoutChangeListener)
        coverViewPager.registerOnPageChangeCallback(pageChangeCallback)
        lyricsButton.setOnClickListener { cycleMode() }
        // Reconcile immediately and again after ViewPager2 view-state restoration completes.
        reconcile(smooth = false)
        coverViewPager.post {
            if (host.isAdded && host.view != null) {
                reconcile(smooth = false)
            }
        }
    }

    fun detach() {
        rootLayout.removeOnLayoutChangeListener(layoutChangeListener)
        coverViewPager.unregisterOnPageChangeCallback(pageChangeCallback)
        lyricsButton.setOnClickListener(null)
    }

    fun onResume() {
        if (pendingReconcile) {
            pendingReconcile = false
            reconcile(smooth = false)
        }
    }

    fun onBottomSheetExpandedChanged(expanded: Boolean) {
        if (sheetExpanded == expanded) {
            return
        }
        sheetExpanded = expanded
        reconcile(smooth = false)
    }

    fun cycleMode() {
        val next = PlayerLyricsDisplayMode.nextMode(effectiveMode, supportsAboveControls())
        savedMode = next
        PlayerLyricsDisplayMode.save(next)
        reconcile(smooth = true)
    }

    fun selectExplicitMode(mode: PlayerLyricsDisplayMode, smooth: Boolean) {
        savedMode = mode
        PlayerLyricsDisplayMode.save(mode)
        reconcile(smooth = smooth)
    }

    fun isLyricsVisible(): Boolean =
        sheetExpanded && (effectiveMode == PlayerLyricsDisplayMode.LYRICS
            || effectiveMode == PlayerLyricsDisplayMode.LYRICS_ABOVE_CONTROLS)

    private fun supportsAboveControls(): Boolean {
        if (inlineLyricsContainer == null) {
            return false
        }
        val config = host.resources.configuration
        val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        val density = host.resources.displayMetrics.density
        val heightDp = if (rootLayout.height > 0 && density > 0f) {
            (rootLayout.height / density).toInt()
        } else {
            config.screenHeightDp
        }
        return PlayerLyricsDisplayMode.supportsAboveControls(isLandscape, heightDp)
    }

    private fun reconcile(smooth: Boolean) {
        effectiveMode = PlayerLyricsDisplayMode.effectiveMode(savedMode, supportsAboveControls())
        applyPresentation(smooth = smooth, updatePager = true)
    }

    private fun applyPresentation(smooth: Boolean, updatePager: Boolean) {
        val activeMode = if (sheetExpanded) effectiveMode else PlayerLyricsDisplayMode.ARTWORK
        val targetPage = if (activeMode == PlayerLyricsDisplayMode.LYRICS) 1 else 0
        val showInline = activeMode == PlayerLyricsDisplayMode.LYRICS_ABOVE_CONTROLS

        if (updatePager && coverViewPager.currentItem != targetPage) {
            coverViewPager.setCurrentItem(targetPage, smooth)
        }

        // Allow swiping back from full-screen lyrics to artwork, but keep cover swipe disabled in other modes.
        coverViewPager.isUserInputEnabled = activeMode == PlayerLyricsDisplayMode.LYRICS

        syncInlineLyricsFragment(showInline)
        applyRightPaneConstraints(showInline)
        updateLyricsButtonAppearance(effectiveMode != PlayerLyricsDisplayMode.ARTWORK)
        notifyBottomSheetDraggableState()
    }

    private fun syncInlineLyricsFragment(showInline: Boolean) {
        val fm = host.childFragmentManager
        val existing = fm.findFragmentByTag(INLINE_LYRICS_TAG)

        if (fm.isStateSaved) {
            pendingReconcile = true
            return
        }

        if (showInline && inlineLyricsContainer != null) {
            inlineLyricsContainer.visibility = View.VISIBLE
            if (existing == null) {
                fm.beginTransaction()
                    .replace(
                        inlineLyricsContainer.id,
                        PlayerLyricsFragment.newInlineInstance(),
                        INLINE_LYRICS_TAG
                    )
                    .commit()
            }
        } else {
            inlineLyricsContainer?.visibility = View.GONE
            if (existing != null) {
                fm.beginTransaction()
                    .remove(existing)
                    .commit()
            }
        }
    }

    private fun applyRightPaneConstraints(showInline: Boolean) {
        val container = inlineLyricsContainer ?: return

        if (!showInline) {
            if (inlineConstraintsApplied) {
                val restored = ConstraintSet().apply { clone(rootLayout) }
                restored.setVisibility(container.id, View.GONE)
                restored.connect(
                    R.id.player_media_title_label,
                    ConstraintSet.TOP,
                    R.id.player_media_quality_sector,
                    ConstraintSet.BOTTOM
                )
                restored.connect(
                    R.id.player_media_title_label,
                    ConstraintSet.BOTTOM,
                    R.id.player_artist_name_label,
                    ConstraintSet.TOP
                )
                restored.setVerticalChainStyle(R.id.player_media_title_label, ConstraintSet.CHAIN_PACKED)
                restored.setVerticalBias(R.id.player_media_title_label, 0.5f)
                restored.applyTo(rootLayout)
                inlineConstraintsApplied = false
            }
            return
        }

        val updated = ConstraintSet().apply { clone(rootLayout) }
        val topAnchorId = if (ratingContainer != null && ratingContainer.visibility == View.VISIBLE) {
            R.id.rating_container
        } else {
            R.id.player_media_quality_sector
        }

        updated.setVisibility(container.id, View.VISIBLE)
        updated.connect(container.id, ConstraintSet.TOP, topAnchorId, ConstraintSet.BOTTOM)
        updated.connect(container.id, ConstraintSet.BOTTOM, R.id.player_media_title_label, ConstraintSet.TOP)
        updated.connect(container.id, ConstraintSet.START, R.id.vertical_guideline, ConstraintSet.END)
        updated.connect(container.id, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)

        // Anchor the controls stack neatly below the inline lyrics pane without altering unrelated view visibilities.
        updated.connect(R.id.player_media_title_label, ConstraintSet.TOP, container.id, ConstraintSet.BOTTOM)
        updated.connect(R.id.player_media_title_label, ConstraintSet.BOTTOM, R.id.player_artist_name_label, ConstraintSet.TOP)
        updated.setVerticalChainStyle(R.id.player_media_title_label, ConstraintSet.CHAIN_PACKED)
        updated.setVerticalBias(R.id.player_media_title_label, 1.0f)

        updated.applyTo(rootLayout)
        inlineConstraintsApplied = true
    }

    private fun updateLyricsButtonAppearance(isLyricsActive: Boolean) {
        val colorAttr = if (isLyricsActive) {
            com.google.android.material.R.attr.colorPrimary
        } else {
            com.google.android.material.R.attr.colorOnSurface
        }
        val color = MaterialColors.getColor(lyricsButton, colorAttr)
        ImageViewCompat.setImageTintList(lyricsButton, ColorStateList.valueOf(color))
    }

    private fun notifyBottomSheetDraggableState() {
        val parent = host.parentFragment
        if (parent is PlayerBottomSheetFragment) {
            parent.updateBottomSheetDraggableState()
        } else {
            val activity = host.activity
            if (activity is MainActivity) {
                activity.setBottomSheetDraggableState(!isLyricsVisible())
            }
        }
    }

    companion object {
        private const val INLINE_LYRICS_TAG = "PlayerInlineLyricsFragment"
    }
}
