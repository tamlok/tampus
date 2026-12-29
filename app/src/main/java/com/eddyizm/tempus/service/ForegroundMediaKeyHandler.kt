package com.eddyizm.tempus.service

import android.view.KeyEvent
import androidx.media3.common.Player
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutionException

/**
 * Handles foreground media Play/Pause key events in [com.eddyizm.tempus.ui.activity.MainActivity]
 * so steering-wheel and hardware media buttons control Tempus even before playback has started
 * (when Android's system media-button router has not yet promoted Tempus to the active session).
 *
 * Kept standalone from MainActivity to minimize upstream merge surface.
 */
object ForegroundMediaKeyHandler {
    private val consumedDownKeyCodes = HashSet<Int>()

    @JvmStatic
    fun dispatch(
        event: KeyEvent?,
        browserFuture: ListenableFuture<MediaBrowser>?,
        isQueueRestoreInFlight: () -> Boolean = { false }
    ): Boolean {
        if (event == null || !isHandledKeyCode(event.keyCode)) return false
        if (consumeMatchedSequenceContinuation(event)) return true
        if (browserFuture == null || !browserFuture.isDone || browserFuture.isCancelled) return false
        val player = try {
            browserFuture.get()
        } catch (_: ExecutionException) {
            return false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return dispatch(event, player, isQueueRestoreInFlight)
    }

    fun dispatch(
        event: KeyEvent?,
        player: Player?,
        isQueueRestoreInFlight: () -> Boolean = { false }
    ): Boolean {
        if (event == null || !isHandledKeyCode(event.keyCode)) return false
        if (consumeMatchedSequenceContinuation(event)) return true
        if (player == null) return false
        if (player is MediaController && !player.isConnected) return false
        if (player.mediaItemCount == 0) {
            if (!isQueueRestoreInFlight()) return false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                consumedDownKeyCodes.add(event.keyCode)
                when (event.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> AutoPlayOnStartController.requestPlayAfterRestore()
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> AutoPlayOnStartController.cancelPendingOrDeferred("foreground_media_pause_during_restore")
                }
            }
            return true
        }
        // Consume both ACTION_DOWN (including repeats) and ACTION_UP so the system does not
        // fall back to launching the default music player on an unmatched half of the key event.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            consumedDownKeyCodes.add(event.keyCode)
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY -> startPlayback(player)
                KeyEvent.KEYCODE_MEDIA_PAUSE -> pauseIfActive(player)
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (isActivelyPlayingOrBuffering(player)) {
                        player.pause()
                    } else {
                        startPlayback(player)
                    }
                }
            }
        }
        return true
    }

    private fun isHandledKeyCode(keyCode: Int): Boolean {
        return keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
    }

    private fun isActivelyPlayingOrBuffering(player: Player): Boolean {
        return player.playbackState != Player.STATE_ENDED &&
            (player.isPlaying || player.playWhenReady)
    }

    private fun pauseIfActive(player: Player) {
        if (isActivelyPlayingOrBuffering(player)) {
            player.pause()
        }
    }

    private fun startPlayback(player: Player) {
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

    private fun consumeMatchedSequenceContinuation(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            return consumedDownKeyCodes.remove(event.keyCode)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
            return consumedDownKeyCodes.contains(event.keyCode)
        }
        return false
    }
}
