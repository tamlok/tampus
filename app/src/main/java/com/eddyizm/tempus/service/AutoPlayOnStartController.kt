package com.eddyizm.tempus.service

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import com.eddyizm.tempus.util.Preferences

/**
 * Coordinates one-shot auto-play of an existing queue on cold app start.
 *
 * Kept standalone from [com.eddyizm.tempus.ui.activity.MainActivity] and [BaseMediaService]
 * to minimize upstream merge surface.
 */
class AutoPlayOnStartController(
    private val isAutoPlayEnabled: () -> Boolean = { Preferences.isAutoPlayOnStartEnabled() }
) {
    fun interface SavedQueueChecker {
        fun hasSavedQueue(): Boolean
    }

    private var armed = false
    private var attachedPlayer: Player? = null
    private var pendingListener: Player.Listener? = null

    fun arm() {
        armed = true
    }

    fun cancel() {
        armed = false
        detachListener()
    }

    fun onBrowserConnected(player: Player, savedQueueChecker: SavedQueueChecker) {
        if (!armed) return

        if (!isAutoPlayEnabled()) {
            cancel()
            return
        }

        if (player.mediaItemCount > 0) {
            triggerPlayback(player)
            return
        }

        if (!savedQueueChecker.hasSavedQueue()) {
            cancel()
            return
        }

        detachListener()
        val listener = object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (armed && player.mediaItemCount > 0) {
                    triggerPlayback(player)
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (armed && player.mediaItemCount > 0) {
                    triggerPlayback(player)
                }
            }
        }
        attachedPlayer = player
        pendingListener = listener
        player.addListener(listener)
    }

    private fun triggerPlayback(player: Player) {
        cancel()
        when (player.playbackState) {
            Player.STATE_ENDED -> {
                player.seekToDefaultPosition()
                player.play()
            }
            Player.STATE_IDLE -> {
                player.prepare()
                player.play()
            }
            else -> {
                if (!player.isPlaying && !player.playWhenReady) {
                    player.play()
                }
            }
        }
    }

    private fun detachListener() {
        val listener = pendingListener
        val player = attachedPlayer
        pendingListener = null
        attachedPlayer = null
        if (listener != null && player != null) {
            player.removeListener(listener)
        }
    }
}
