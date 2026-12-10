package com.eddyizm.tempus.ui.player

import com.eddyizm.tempus.App

/**
 * Display modes for the player lyrics toggle button.
 * Persisted directly in SharedPreferences without exposing a Settings UI entry.
 */
enum class PlayerLyricsDisplayMode(val prefValue: Int) {
    ARTWORK(0),
    LYRICS(1),
    LYRICS_ABOVE_CONTROLS(2);

    companion object {
        private const val PREF_KEY = "player_lyrics_display_mode"

        /**
         * Minimum player height in dp required to show lyrics above the right-pane controls
         * in landscape without cramping the playback controls.
         */
        const val MIN_HEIGHT_DP_FOR_ABOVE_CONTROLS = 540

        @JvmStatic
        fun fromPrefValue(value: Int): PlayerLyricsDisplayMode =
            entries.firstOrNull { it.prefValue == value } ?: ARTWORK

        @JvmStatic
        fun supportsAboveControls(isLandscape: Boolean, availableHeightDp: Int): Boolean =
            isLandscape && availableHeightDp >= MIN_HEIGHT_DP_FOR_ABOVE_CONTROLS

        @JvmStatic
        fun effectiveMode(
            saved: PlayerLyricsDisplayMode,
            supportsAboveControls: Boolean,
        ): PlayerLyricsDisplayMode =
            if (saved == LYRICS_ABOVE_CONTROLS && !supportsAboveControls) ARTWORK else saved

        /**
         * Resolves whether a ViewPager2 page selection should persist a mode change.
         * Only an identified user drag originating from the full-screen lyrics page to page 0
         * may switch the persisted mode to [ARTWORK]; adapter-init, restoration, and
         * programmatic callbacks never overwrite the saved selection.
         */
        @JvmStatic
        fun resolveUserPagerSwipe(
            currentEffective: PlayerLyricsDisplayMode,
            selectedPosition: Int,
            sheetExpanded: Boolean,
            userDraggingFromLyrics: Boolean,
        ): PlayerLyricsDisplayMode? =
            if (sheetExpanded
                && userDraggingFromLyrics
                && currentEffective == LYRICS
                && selectedPosition == 0
            ) {
                ARTWORK
            } else {
                null
            }

        @JvmStatic
        fun nextMode(
            currentEffective: PlayerLyricsDisplayMode,
            supportsAboveControls: Boolean,
        ): PlayerLyricsDisplayMode = when (currentEffective) {
            ARTWORK -> LYRICS
            LYRICS -> if (supportsAboveControls) LYRICS_ABOVE_CONTROLS else ARTWORK
            LYRICS_ABOVE_CONTROLS -> ARTWORK
        }

        @JvmStatic
        fun loadSaved(): PlayerLyricsDisplayMode =
            fromPrefValue(App.getInstance().preferences.getInt(PREF_KEY, ARTWORK.prefValue))

        @JvmStatic
        fun save(mode: PlayerLyricsDisplayMode) {
            App.getInstance().preferences.edit().putInt(PREF_KEY, mode.prefValue).apply()
        }
    }
}
