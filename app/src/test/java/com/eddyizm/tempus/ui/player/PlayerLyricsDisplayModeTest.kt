package com.eddyizm.tempus.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerLyricsDisplayModeTest {

    @Test
    fun nextModeCyclesThroughThreeStatesWhenAboveControlsSupported() {
        assertEquals(
            PlayerLyricsDisplayMode.LYRICS,
            PlayerLyricsDisplayMode.nextMode(PlayerLyricsDisplayMode.ARTWORK, supportsAboveControls = true),
        )
        assertEquals(
            PlayerLyricsDisplayMode.LYRICS_ABOVE_CONTROLS,
            PlayerLyricsDisplayMode.nextMode(PlayerLyricsDisplayMode.LYRICS, supportsAboveControls = true),
        )
        assertEquals(
            PlayerLyricsDisplayMode.ARTWORK,
            PlayerLyricsDisplayMode.nextMode(PlayerLyricsDisplayMode.LYRICS_ABOVE_CONTROLS, supportsAboveControls = true),
        )
    }

    @Test
    fun nextModeCyclesThroughTwoStatesWhenAboveControlsUnsupported() {
        assertEquals(
            PlayerLyricsDisplayMode.LYRICS,
            PlayerLyricsDisplayMode.nextMode(PlayerLyricsDisplayMode.ARTWORK, supportsAboveControls = false),
        )
        assertEquals(
            PlayerLyricsDisplayMode.ARTWORK,
            PlayerLyricsDisplayMode.nextMode(PlayerLyricsDisplayMode.LYRICS, supportsAboveControls = false),
        )
        assertEquals(
            PlayerLyricsDisplayMode.ARTWORK,
            PlayerLyricsDisplayMode.nextMode(PlayerLyricsDisplayMode.LYRICS_ABOVE_CONTROLS, supportsAboveControls = false),
        )
    }

    @Test
    fun effectiveModeFallsBackToArtworkWhenAboveControlsUnsupported() {
        assertEquals(
            PlayerLyricsDisplayMode.ARTWORK,
            PlayerLyricsDisplayMode.effectiveMode(
                PlayerLyricsDisplayMode.LYRICS_ABOVE_CONTROLS,
                supportsAboveControls = false,
            ),
        )
        assertEquals(
            PlayerLyricsDisplayMode.LYRICS_ABOVE_CONTROLS,
            PlayerLyricsDisplayMode.effectiveMode(
                PlayerLyricsDisplayMode.LYRICS_ABOVE_CONTROLS,
                supportsAboveControls = true,
            ),
        )
        assertEquals(
            PlayerLyricsDisplayMode.LYRICS,
            PlayerLyricsDisplayMode.effectiveMode(
                PlayerLyricsDisplayMode.LYRICS,
                supportsAboveControls = false,
            ),
        )
    }

    @Test
    fun supportsAboveControlsRequiresLandscapeAndSufficientHeight() {
        val threshold = PlayerLyricsDisplayMode.MIN_HEIGHT_DP_FOR_ABOVE_CONTROLS
        assertFalse(PlayerLyricsDisplayMode.supportsAboveControls(isLandscape = false, availableHeightDp = threshold + 200))
        assertFalse(PlayerLyricsDisplayMode.supportsAboveControls(isLandscape = true, availableHeightDp = threshold - 1))
        assertTrue(PlayerLyricsDisplayMode.supportsAboveControls(isLandscape = true, availableHeightDp = threshold))
        assertTrue(PlayerLyricsDisplayMode.supportsAboveControls(isLandscape = true, availableHeightDp = threshold + 180))
    }

    @Test
    fun fromPrefValueRoundTripsAndDefaultsToArtwork() {
        for (mode in PlayerLyricsDisplayMode.entries) {
            assertEquals(mode, PlayerLyricsDisplayMode.fromPrefValue(mode.prefValue))
        }
        assertEquals(PlayerLyricsDisplayMode.ARTWORK, PlayerLyricsDisplayMode.fromPrefValue(-1))
        assertEquals(PlayerLyricsDisplayMode.ARTWORK, PlayerLyricsDisplayMode.fromPrefValue(99))
    }

    @Test
    fun nonUserPagerSelectionNeverOverwritesInlineMode() {
        assertNull(
            PlayerLyricsDisplayMode.resolveUserPagerSwipe(
                currentEffective = PlayerLyricsDisplayMode.LYRICS_ABOVE_CONTROLS,
                selectedPosition = 0,
                sheetExpanded = true,
                userDraggingFromLyrics = false,
            ),
        )
        assertNull(
            PlayerLyricsDisplayMode.resolveUserPagerSwipe(
                currentEffective = PlayerLyricsDisplayMode.LYRICS,
                selectedPosition = 0,
                sheetExpanded = true,
                userDraggingFromLyrics = false,
            ),
        )
        assertNull(
            PlayerLyricsDisplayMode.resolveUserPagerSwipe(
                currentEffective = PlayerLyricsDisplayMode.LYRICS,
                selectedPosition = 0,
                sheetExpanded = false,
                userDraggingFromLyrics = true,
            ),
        )
        assertEquals(
            PlayerLyricsDisplayMode.ARTWORK,
            PlayerLyricsDisplayMode.resolveUserPagerSwipe(
                currentEffective = PlayerLyricsDisplayMode.LYRICS,
                selectedPosition = 0,
                sheetExpanded = true,
                userDraggingFromLyrics = true,
            ),
        )
    }
}
