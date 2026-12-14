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

    @JvmStatic
    fun dispatch(
        event: KeyEvent?,
        browserFuture: ListenableFuture<MediaBrowser>?
    ): Boolean {
        if (event == null || !isHandledKeyCode(event.keyCode)) return false
        if (browserFuture == null || !browserFuture.isDone || browserFuture.isCancelled) return false
        val player = try {
            browserFuture.get()
        } catch (_: ExecutionException) {
            return false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return dispatch(event, player)
    }

    fun dispatch(event: KeyEvent?, player: Player?): Boolean {
        if (event == null || !isHandledKeyCode(event.keyCode)) return false
        if (player == null) return false
        if (player is MediaController && !player.isConnected) return false
        if (player.mediaItemCount == 0) return false

        // Consume both ACTION_DOWN (including repeats) and ACTION_UP so the system does not
        // fall back to launching the default music player on an unmatched half of the key event.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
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
}
