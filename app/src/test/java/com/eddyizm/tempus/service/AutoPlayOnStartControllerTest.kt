package com.eddyizm.tempus.service

import androidx.media3.common.Player
import androidx.media3.common.Timeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
class AutoPlayOnStartControllerTest {

    @Before
    fun setUp() {
        AutoPlayOnStartController.resetCoordinatorForTest()
    }

    @After
    fun tearDown() {
        AutoPlayOnStartController.resetCoordinatorForTest()
    }

    private fun mockPlayer(
        mediaItemCount: Int = 0,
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
    fun whenNotArmed_doesNothingAndDoesNotCheckSavedQueue() {
        var queueChecked = false
        val player = mockPlayer(mediaItemCount = 3)
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })

        controller.onBrowserConnected(player) {
            queueChecked = true
            true
        }

        verify(player, never()).play()
        verify(player, never()).prepare()
        assertFalse(queueChecked)
    }

    @Test
    fun whenDisabled_doesNothingAndDoesNotCheckSavedQueue() {
        var queueChecked = false
        val player = mockPlayer(mediaItemCount = 0)
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { false })
        controller.arm()

        controller.onBrowserConnected(player) {
            queueChecked = true
            true
        }

        verify(player, never()).play()
        verify(player, never()).addListener(org.mockito.ArgumentMatchers.any())
        assertFalse(queueChecked)
    }

    @Test
    fun whenEnabledAndQueueAlreadyLoadedPaused_resumesOnce() {
        val player = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_READY, isPlaying = false, playWhenReady = false)
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()

        controller.onBrowserConnected(player) { false }
        // Second connection (e.g. returning from background) must not play again.
        controller.onBrowserConnected(player) { true }

        verify(player, times(1)).play()
        verify(player, never()).prepare()
    }

    @Test
    fun whenEnabledAndPlayerIdleWithItems_preparesThenPlaysRegardlessOfPlayWhenReady() {
        for (playWhenReady in listOf(false, true)) {
            val player = mockPlayer(
                mediaItemCount = 1,
                playbackState = Player.STATE_IDLE,
                isPlaying = false,
                playWhenReady = playWhenReady
            )
            val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
            controller.arm()

            controller.onBrowserConnected(player) { false }
            controller.onBrowserConnected(player) { true }

            val inOrder = org.mockito.Mockito.inOrder(player)
            inOrder.verify(player, times(1)).prepare()
            inOrder.verify(player, times(1)).play()
            verify(player, times(1)).prepare()
            verify(player, times(1)).play()
        }
    }
    @Test
    fun whenAlreadyPlayingOrBufferingWithPlayWhenReady_doesNotCallPlayAgain() {
        val playingPlayer = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_READY, isPlaying = true, playWhenReady = true)
        val controller1 = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller1.arm()
        controller1.onBrowserConnected(playingPlayer) { true }
        verify(playingPlayer, never()).play()

        val bufferingPlayer = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_BUFFERING, isPlaying = false, playWhenReady = true)
        val controller2 = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller2.arm()
        controller2.onBrowserConnected(bufferingPlayer) { true }
        verify(bufferingPlayer, never()).play()
    }

    @Test
    fun whenEnded_seeksToDefaultPositionAndPlaysRegardlessOfPlayWhenReady() {
        val endedPaused = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_ENDED, isPlaying = false, playWhenReady = false)
        val controller1 = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller1.arm()
        controller1.onBrowserConnected(endedPaused) { false }
        verify(endedPaused, times(1)).seekToDefaultPosition()
        verify(endedPaused, times(1)).play()

        val endedPlayWhenReady = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_ENDED, isPlaying = false, playWhenReady = true)
        val controller2 = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller2.arm()
        controller2.onBrowserConnected(endedPlayWhenReady) { false }
        verify(endedPlayWhenReady, times(1)).seekToDefaultPosition()
        verify(endedPlayWhenReady, times(1)).play()
    }

    @Test
    fun whenPlayerEmptyAndSavedQueueExists_waitsForRestoreThenPlaysOnceAndRemovesListener() {
        val listeners = mutableListOf<Player.Listener>()
        val player = mockPlayer(mediaItemCount = 0, playbackState = Player.STATE_IDLE, isPlaying = false, playWhenReady = false)
        `when`(player.addListener(org.mockito.ArgumentMatchers.any())).thenAnswer { invocation ->
            listeners.add(invocation.getArgument(0))
            Unit
        }
        `when`(player.removeListener(org.mockito.ArgumentMatchers.any())).thenAnswer { invocation ->
            listeners.remove(invocation.getArgument<Player.Listener>(0))
            Unit
        }

        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()

        controller.onBrowserConnected(player) { true }
        assertEquals(1, listeners.size)
        verify(player, never()).play()

        // Simulate BaseMediaService.restorePlayerFromQueue populating the player and calling prepare().
        `when`(player.mediaItemCount).thenReturn(4)
        `when`(player.playbackState).thenReturn(Player.STATE_BUFFERING)
        val captured = listeners.first()
        captured.onTimelineChanged(Timeline.EMPTY, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)

        verify(player, times(1)).play()
        assertEquals(0, listeners.size)

        // Subsequent events must not trigger play again.
        captured.onTimelineChanged(Timeline.EMPTY, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)
        verify(player, times(1)).play()
    }

    @Test
    fun whenPlayerEmptyAndNoSavedQueue_doesNotAttachListenerAndTerminates() {
        val player = mockPlayer(mediaItemCount = 0)
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()

        controller.onBrowserConnected(player) { false }
        verify(player, never()).addListener(org.mockito.ArgumentMatchers.any())
        verify(player, never()).play()

        // Later reconnect with items must not auto-play because startup attempt terminated.
        `when`(player.mediaItemCount).thenReturn(2)
        controller.onBrowserConnected(player) { true }
        verify(player, never()).play()
    }

    @Test
    fun whenCancelledBeforeConnection_neverPlays() {
        val player = mockPlayer(mediaItemCount = 3)
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()
        controller.cancel()

        controller.onBrowserConnected(player) { true }

        verify(player, never()).play()
    }

    @Test
    fun whenCancelledWhileAwaitingRestore_removesListenerAndDoesNotPlayOnReconnect() {
        val listeners = mutableListOf<Player.Listener>()
        val player = mockPlayer(mediaItemCount = 0)
        `when`(player.addListener(org.mockito.ArgumentMatchers.any())).thenAnswer { invocation ->
            listeners.add(invocation.getArgument(0))
            Unit
        }
        `when`(player.removeListener(org.mockito.ArgumentMatchers.any())).thenAnswer { invocation ->
            listeners.remove(invocation.getArgument<Player.Listener>(0))
            Unit
        }

        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()
        controller.onBrowserConnected(player) { true }
        assertEquals(1, listeners.size)

        val captured = listeners.first()
        controller.cancel()
        assertEquals(0, listeners.size)

        // Late callback after cancel does nothing.
        `when`(player.mediaItemCount).thenReturn(5)
        captured.onTimelineChanged(Timeline.EMPTY, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)
        verify(player, never()).play()

        // Reconnect on returning from background does not auto-play.
        controller.onBrowserConnected(player) { true }
        verify(player, never()).play()
    }

    @Test
    fun whenActivityStopsBeforeRestoreCompletes_serviceConsumesRequestExactlyOnce() {
        val browserPlayer = mockPlayer(mediaItemCount = 0, playbackState = Player.STATE_IDLE)
        val servicePlayer = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_BUFFERING, playWhenReady = false)
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()
        controller.onBrowserConnected(browserPlayer) { true }

        // Activity stops (e.g. screen locks) while service is still restoring queue asynchronously.
        controller.onActivityStop()

        // Service finishes queue restoration and consumes the pending cold-start request.
        assertTrue(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        verify(servicePlayer, times(1)).play()

        // Reconnecting browser later or second service restore must NOT play again.
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        `when`(browserPlayer.mediaItemCount).thenReturn(3)
        controller.onBrowserConnected(browserPlayer) { true }
        verify(browserPlayer, never()).play()
    }

    @Test
    fun whenServiceQueueRestoreEndsEmpty_terminalClearPreventsLaterUnrelatedAutoPlay() {
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()
        val token = AutoPlayOnStartController.currentPendingToken()

        // Service finds no saved queue -> clears pending request terminally.
        AutoPlayOnStartController.onServiceQueueRestoreTerminal("empty saved queue", token)

        // Later unrelated service/browser connection with items must not auto-play.
        val laterPlayer = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_READY)
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(laterPlayer))
        verify(laterPlayer, never()).play()
    }

    @Test
    fun whenRequestExpiresBeforeRestore_serviceDoesNotAutoPlay() {
        var now = 1_000L
        AutoPlayOnStartController.setClockForTest { now }
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()

        now += AutoPlayOnStartController.REQUEST_TTL_MS + 1L

        val servicePlayer = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_READY)
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        verify(servicePlayer, never()).play()
    }

    @Test
    fun staleServiceRestoreTerminalCallbackDoesNotCancelNewerRequest() {
        val controllerA = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controllerA.arm()
        val tokenA = AutoPlayOnStartController.currentPendingToken()

        // A newer launch arms request B before request A's delayed terminal callback fires.
        val controllerB = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controllerB.arm()

        AutoPlayOnStartController.onServiceQueueRestoreTerminal("old service destroyed", tokenA)

        // Request B must still be consumable.
        val servicePlayer = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_READY)
        assertTrue(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        verify(servicePlayer, times(1)).play()
    }

    @Test
    fun unarmedRestoreTerminalZeroTokenDoesNotCancelSubsequentlyArmedRequest() {
        // Restore started before any startup request was armed -> captured token 0.
        val unarmedToken = AutoPlayOnStartController.currentPendingToken()
        assertEquals(0L, unarmedToken)

        // New launch arms a startup request before the old restore posts its terminal callback.
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()

        AutoPlayOnStartController.onServiceQueueRestoreTerminal("old unarmed restore empty", unarmedToken)

        val servicePlayer = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_READY)
        assertTrue(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        verify(servicePlayer, times(1)).play()
    }

    @Test
    fun explicitPlaybackIntentOnRecreatedActivityCancelsPreviousActivityPendingRequest() {
        val controllerA = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controllerA.arm()
        controllerA.onActivityStop()

        // Activity recreated with a fresh unarmed controller receiving an explicit download playback intent.
        val controllerB = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controllerB.cancelForExplicitPlayback()

        val servicePlayer = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_READY)
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        verify(servicePlayer, never()).play()
    }
}
