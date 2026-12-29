package com.eddyizm.tempus.service

import android.view.KeyEvent
import androidx.media3.common.Player
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class ForegroundMediaKeyHandlerTest {

    private fun mockEvent(
        keyCode: Int,
        action: Int = KeyEvent.ACTION_DOWN,
        repeatCount: Int = 0
    ): KeyEvent {
        val event = mock(KeyEvent::class.java)
        `when`(event.keyCode).thenReturn(keyCode)
        `when`(event.action).thenReturn(action)
        `when`(event.repeatCount).thenReturn(repeatCount)
        return event
    }

    private fun mockPlayer(
        mediaItemCount: Int = 2,
        playbackState: Int = Player.STATE_READY,
        isPlaying: Boolean = false,
        playWhenReady: Boolean = false
    ): Player {
        val player = mock(Player::class.java)
        `when`(player.mediaItemCount).thenReturn(mediaItemCount)
        `when`(player.playbackState).thenReturn(playbackState)
        `when`(player.isPlaying).thenReturn(isPlaying)
        `when`(player.playWhenReady).thenReturn(playWhenReady)
        return player
    }

    @Test
    fun unrelatedKey_isNotConsumed() {
        val player = mockPlayer()
        val consumed = ForegroundMediaKeyHandler.dispatch(
            mockEvent(KeyEvent.KEYCODE_VOLUME_UP),
            player
        )
        assertFalse(consumed)
        verify(player, never()).play()
        verify(player, never()).pause()
    }

    @Test
    fun emptyQueue_isNotConsumed() {
        val player = mockPlayer(mediaItemCount = 0)
        assertFalse(
            ForegroundMediaKeyHandler.dispatch(
                mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY),
                player
            )
        )
        verify(player, never()).play()
    }

    @Test
    fun disconnectedController_isNotConsumed() {
        val controller = mock(MediaController::class.java)
        `when`(controller.isConnected).thenReturn(false)
        `when`(controller.mediaItemCount).thenReturn(2)

        assertFalse(
            ForegroundMediaKeyHandler.dispatch(
                mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
                controller
            )
        )
        verify(controller, never()).play()
    }

    @Test
    fun pendingOrFailedFuture_isNotConsumed() {
        val pending = SettableFuture.create<MediaBrowser>()
        assertFalse(
            ForegroundMediaKeyHandler.dispatch(
                mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY),
                pending
            )
        )

        val failed = Futures.immediateFailedFuture<MediaBrowser>(RuntimeException("boom"))
        assertFalse(
            ForegroundMediaKeyHandler.dispatch(
                mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY),
                failed
            )
        )
    }

    @Test
    fun mediaPlay_whenReadyAndPaused_startsPlaybackAndConsumesUp() {
        val player = mockPlayer(playbackState = Player.STATE_READY, isPlaying = false, playWhenReady = false)

        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN), player))
        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_UP), player))

        verify(player, times(1)).play()
        verify(player, never()).pause()
    }

    @Test
    fun mediaPlayPause_whenPaused_startsPlayback() {
        val player = mockPlayer(playbackState = Player.STATE_READY, isPlaying = false, playWhenReady = false)

        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE), player))
        verify(player, times(1)).play()
        verify(player, never()).pause()
    }

    @Test
    fun mediaPlayPause_whenPlayingOrBuffering_pauses() {
        val playing = mockPlayer(playbackState = Player.STATE_READY, isPlaying = true, playWhenReady = true)
        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE), playing))
        verify(playing, times(1)).pause()
        verify(playing, never()).play()

        val buffering = mockPlayer(playbackState = Player.STATE_BUFFERING, isPlaying = false, playWhenReady = true)
        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE), buffering))
        verify(buffering, times(1)).pause()
        verify(buffering, never()).play()
    }

    @Test
    fun mediaPlayPause_whenEndedEvenWithPlayWhenReadyTrue_restartsFromDefaultPosition() {
        val ended = mockPlayer(playbackState = Player.STATE_ENDED, isPlaying = false, playWhenReady = true)

        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE), ended))

        val order = inOrder(ended)
        order.verify(ended, times(1)).seekToDefaultPosition()
        order.verify(ended, times(1)).play()
        verify(ended, never()).pause()
    }

    @Test
    fun mediaPlay_whenIdleWithItems_preparesThenPlays() {
        val idle = mockPlayer(playbackState = Player.STATE_IDLE, isPlaying = false, playWhenReady = false)

        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY), idle))

        val order = inOrder(idle)
        order.verify(idle, times(1)).prepare()
        order.verify(idle, times(1)).play()
    }

    @Test
    fun mediaPause_whenPlaying_pausesAndWhenPaused_consumesWithoutPlaying() {
        val playing = mockPlayer(playbackState = Player.STATE_READY, isPlaying = true, playWhenReady = true)
        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PAUSE), playing))
        verify(playing, times(1)).pause()

        val paused = mockPlayer(playbackState = Player.STATE_READY, isPlaying = false, playWhenReady = false)
        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PAUSE), paused))
        verify(paused, never()).pause()
        verify(paused, never()).play()
    }

    @Test
    fun repeatedActionDown_isConsumedWithoutRetriggering() {
        val player = mockPlayer(playbackState = Player.STATE_READY, isPlaying = false, playWhenReady = false)

        assertTrue(
            ForegroundMediaKeyHandler.dispatch(
                mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN, repeatCount = 1),
                player
            )
        )
        verify(player, never()).play()
        verify(player, never()).pause()
    }

    @Test
    fun mediaPlayDuringInFlightQueueRestore_consumesDownAndMatchingUpEvenIfRestoreEndsEmpty() {
        AutoPlayOnStartController.resetCoordinatorForTest()
        try {
            var restoring = true
            val emptyPlayer = mockPlayer(mediaItemCount = 0, playbackState = Player.STATE_IDLE)
            assertTrue(
                ForegroundMediaKeyHandler.dispatch(
                    mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN),
                    emptyPlayer,
                    isQueueRestoreInFlight = { restoring }
                )
            )
            assertTrue(AutoPlayOnStartController.hasPendingOrDeferredRequest())

            // Restore finishes empty before ACTION_UP arrives -> matching UP is still consumed
            // so Android does not route an orphaned UP to the default music player.
            restoring = false
            assertTrue(
                ForegroundMediaKeyHandler.dispatch(
                    mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP),
                    emptyPlayer,
                    isQueueRestoreInFlight = { restoring }
                )
            )

            // A subsequent fresh press on a genuinely empty queue falls through normally.
            assertFalse(
                ForegroundMediaKeyHandler.dispatch(
                    mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN),
                    emptyPlayer,
                    isQueueRestoreInFlight = { false }
                )
            )

            // Pause during in-flight restore cancels the armed request.
            assertTrue(
                ForegroundMediaKeyHandler.dispatch(
                    mockEvent(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_DOWN),
                    emptyPlayer,
                    isQueueRestoreInFlight = { true }
                )
            )
            assertFalse(AutoPlayOnStartController.hasPendingOrDeferredRequest())
            assertTrue(
                ForegroundMediaKeyHandler.dispatch(
                    mockEvent(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_UP),
                    emptyPlayer,
                    isQueueRestoreInFlight = { false }
                )
            )
        } finally {
            AutoPlayOnStartController.resetCoordinatorForTest()
        }
    }

    @Test
    fun mediaPlayDownDuringRestore_consumesUpEvenWhenBrowserDisconnectsOrFutureCancelled() {
        AutoPlayOnStartController.resetCoordinatorForTest()
        try {
            val emptyPlayer = mockPlayer(mediaItemCount = 0, playbackState = Player.STATE_IDLE)
            assertTrue(
                ForegroundMediaKeyHandler.dispatch(
                    mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN),
                    emptyPlayer,
                    isQueueRestoreInFlight = { true }
                )
            )

            // Disconnected controller still consumes matching UP.
            val disconnected = mock(MediaController::class.java)
            `when`(disconnected.isConnected).thenReturn(false)
            assertTrue(
                ForegroundMediaKeyHandler.dispatch(
                    mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP),
                    disconnected,
                    isQueueRestoreInFlight = { false }
                )
            )

            // Repeat test via cancelled MediaBrowser future.
            assertTrue(
                ForegroundMediaKeyHandler.dispatch(
                    mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN),
                    emptyPlayer,
                    isQueueRestoreInFlight = { true }
                )
            )
            val cancelledFuture = SettableFuture.create<MediaBrowser>()
            cancelledFuture.cancel(false)
            assertTrue(
                ForegroundMediaKeyHandler.dispatch(
                    mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_UP),
                    cancelledFuture,
                    isQueueRestoreInFlight = { false }
                )
            )
        } finally {
            AutoPlayOnStartController.resetCoordinatorForTest()
        }
    }

    @Test
    fun populatedPlayerDown_consumesMatchingUpEvenIfBrowserDisconnectsBeforeUp() {
        val populated = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_READY, isPlaying = false, playWhenReady = false)
        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN), populated))
        verify(populated, times(1)).play()

        val disconnected = mock(MediaController::class.java)
        `when`(disconnected.isConnected).thenReturn(false)
        assertTrue(ForegroundMediaKeyHandler.dispatch(mockEvent(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_UP), disconnected))
    }
}
