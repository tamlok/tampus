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
    fun whenActivityStopsBeforeRestoreCompletesOnPreApi31_serviceConsumesRequestExactlyOnce() {
        AutoPlayOnStartController.setSdkIntProviderForTest { 30 }
        val browserPlayer = mockPlayer(mediaItemCount = 0, playbackState = Player.STATE_IDLE)
        val servicePlayer = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_BUFFERING, playWhenReady = false)
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()
        controller.onActivityStart()
        controller.onBrowserConnected(browserPlayer) { true }

        // Activity stops (e.g. screen locks) while service is still restoring queue asynchronously.
        controller.onActivityStop()

        // On pre-API 31, service finishes queue restoration and consumes the pending cold-start request.
        assertTrue(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        verify(servicePlayer, times(1)).play()

        // Reconnecting browser later or second service restore must NOT play again.
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        `when`(browserPlayer.mediaItemCount).thenReturn(3)
        controller.onActivityStart()
        controller.onBrowserConnected(browserPlayer) { true }
        verify(browserPlayer, never()).play()
    }

    @Test
    fun whenActivityStopsBeforeRestoreCompletesOnApi32_defersAndResumesOnDelayedForegroundReturn() {
        var now = 1_000L
        AutoPlayOnStartController.setClockForTest { now }
        AutoPlayOnStartController.setSdkIntProviderForTest { 32 }

        val browserPlayer = mockPlayer(mediaItemCount = 0, playbackState = Player.STATE_IDLE)
        val firstServicePlayer = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_BUFFERING, playWhenReady = false)
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()
        controller.onActivityStart()
        controller.onBrowserConnected(browserPlayer) { true }

        // Activity stops before restore completes (like BYD DiLink log at 15:32:52).
        controller.onActivityStop()

        // Service restore completes while backgrounded on API 32 -> must defer rather than start
        // unprotected playback that triggers ForegroundServiceStartNotAllowedException.
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(firstServicePlayer))
        verify(firstServicePlayer, never()).play()

        // Simulate > 136 seconds passing (far beyond 30s REQUEST_TTL_MS) and original service destroyed.
        now += 136_000L
        AutoPlayOnStartController.onServiceQueueRestoreTerminal("service destroyed", 0L)

        // User returns to the same MainActivity instance -> onStart() + new MediaService recreates & restores queue.
        controller.onActivityStart()
        val recreatedBrowser = mockPlayer(mediaItemCount = 0, playbackState = Player.STATE_IDLE)
        controller.onBrowserConnected(recreatedBrowser) { true }

        val recreatedServicePlayer = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_BUFFERING, playWhenReady = false)
        assertTrue(AutoPlayOnStartController.consumeOnServiceQueueRestored(recreatedServicePlayer))
        verify(recreatedServicePlayer, times(1)).play()

        // Subsequent reconnect must NOT replay again.
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(recreatedServicePlayer))
        `when`(recreatedBrowser.mediaItemCount).thenReturn(3)
        controller.onBrowserConnected(recreatedBrowser) { true }
        verify(recreatedBrowser, never()).play()
    }

    @Test
    fun whenForegroundServicePromotionRejectedAfterStartup_pausesWithoutSelfCancellingAndDefers() {
        var now = 5_000L
        AutoPlayOnStartController.setClockForTest { now }
        AutoPlayOnStartController.setSdkIntProviderForTest { 32 }

        val servicePlayer = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_BUFFERING, playWhenReady = false)
        // Simulate ExoPlayer's real behavior: player.pause() synchronously emits
        // onPlayWhenReadyChanged(false, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) -> onUserPauseRequested().
        org.mockito.Mockito.doAnswer {
            AutoPlayOnStartController.onUserPauseRequested("user_pause")
            null
        }.`when`(servicePlayer).pause()

        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { true })
        controller.arm()
        controller.onActivityStart()

        // Startup playback fires right before activity stops (lifecycle race).
        assertTrue(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        verify(servicePlayer, times(1)).play()
        `when`(servicePlayer.playWhenReady).thenReturn(true)
        controller.onActivityStop()

        // Media3 reports ForegroundServiceStartNotAllowedException 200ms later.
        // Recovery pause must NOT cancel the deferred request it just parked.
        now += 200L
        assertTrue(AutoPlayOnStartController.onForegroundServiceStartNotAllowed(servicePlayer))
        verify(servicePlayer, times(1)).pause()
        assertTrue(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // A second spurious FGS failure callback does not re-trigger.
        assertFalse(AutoPlayOnStartController.onForegroundServiceStartNotAllowed(servicePlayer))

        // Returning to foreground resumes via browser player, and if THAT browser-initiated
        // playback also hits FGS rejection on the distinct service player, recovery matches it too.
        now += 90_000L
        val resumedBrowser = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_READY, playWhenReady = false)
        controller.onActivityStart()
        controller.onBrowserConnected(resumedBrowser) { true }
        verify(resumedBrowser, times(1)).play()
        controller.onActivityStop()

        val distinctServicePlayer = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_BUFFERING, playWhenReady = true)
        now += 100L
        assertTrue(AutoPlayOnStartController.onForegroundServiceStartNotAllowed(distinctServicePlayer))
        verify(distinctServicePlayer, times(1)).pause()

        // Synchronous isPlaying=true inside the FGS window does NOT suppress a real delayed FGS rejection;
        // once past the 5s window, FGS rejection is ignored.
        controller.onActivityStart()
        val finalBrowser = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_READY, playWhenReady = false)
        controller.onBrowserConnected(finalBrowser) { true }
        verify(finalBrowser, times(1)).play()
        AutoPlayOnStartController.onPlaybackConfirmedPlaying()
        now += 6_000L
        AutoPlayOnStartController.onPlaybackConfirmedPlaying()
        assertFalse(AutoPlayOnStartController.onForegroundServiceStartNotAllowed(distinctServicePlayer))
    }

    @Test
    fun explicitPauseOrDisabledSettingOrEmptyQueueClearsDeferredRequest() {
        AutoPlayOnStartController.setSdkIntProviderForTest { 32 }
        val servicePlayer = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_READY, playWhenReady = false)
        var enabled = true
        AutoPlayOnStartController.setAutoPlayEnabledProviderForTest { enabled }
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { enabled })
        controller.arm()
        controller.onActivityStart()
        controller.onActivityStop()

        // Parks deferred request.
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        assertTrue(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // Explicit pause clears deferred request.
        AutoPlayOnStartController.onUserPauseRequested("user_pause")
        assertFalse(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // Re-park and verify disabled preference clears it on browser-first return.
        controller.arm()
        controller.onActivityStart()
        controller.onActivityStop()
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        enabled = false
        controller.onActivityStart()
        controller.onBrowserConnected(servicePlayer) { true }
        verify(servicePlayer, never()).play()
        assertFalse(AutoPlayOnStartController.hasPendingOrDeferredRequest())
        controller.onActivityStop()

        // Re-park and verify disabled preference also clears it on service-first return.
        enabled = true
        controller.arm()
        controller.onActivityStart()
        controller.onActivityStop()
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        enabled = false
        controller.onActivityStart()
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        verify(servicePlayer, never()).play()
        assertFalse(AutoPlayOnStartController.hasPendingOrDeferredRequest())
        controller.onActivityStop()

        // Re-park and verify empty saved queue for matching restore generation clears deferred request.
        enabled = true
        controller.arm()
        controller.onActivityStart()
        controller.onActivityStop()
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        val gen = AutoPlayOnStartController.onServiceQueueRestoreStarted()
        AutoPlayOnStartController.onServiceQueueRestoreTerminal("empty saved queue", 0L, gen)
        assertFalse(AutoPlayOnStartController.hasPendingOrDeferredRequest())
    }

    @Test
    fun mediaKeyPlayArmedDuringRestore_clearedOnEmptyTerminalAndSurvivesDisabledAutoPlayPref() {
        AutoPlayOnStartController.setSdkIntProviderForTest { 32 }
        AutoPlayOnStartController.setAutoPlayEnabledProviderForTest { false }

        // Restore starts with auto-play disabled (token = 0).
        val gen1 = AutoPlayOnStartController.onServiceQueueRestoreStarted()
        // User presses Play during restore -> arms explicit request bound to gen1.
        AutoPlayOnStartController.requestPlayAfterRestore()
        assertTrue(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // Restore finishes empty -> must clear the media-key request bound to gen1.
        AutoPlayOnStartController.onServiceQueueRestoreTerminal("empty saved queue", 0L, gen1)
        assertFalse(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // Second restore: user presses Play during restore, then backgrounds before restore finishes.
        val gen2 = AutoPlayOnStartController.onServiceQueueRestoreStarted()
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { false })
        controller.onActivityStart()
        AutoPlayOnStartController.requestPlayAfterRestore()
        controller.onActivityStop()
        val servicePlayer = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_READY, playWhenReady = false)
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(servicePlayer))
        assertTrue(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // Returning to foreground with auto-play STILL disabled must honor the explicit media-key Play!
        controller.onActivityStart()
        controller.onBrowserConnected(servicePlayer) { true }
        verify(servicePlayer, times(1)).play()
        assertTrue(gen2 > gen1)
    }

    @Test
    fun upgradedExplicitPlay_survivesDisabledPrefOnBrowserReconnect_andRefreshesExpiryAndGeneration() {
        var now = 1_000L
        AutoPlayOnStartController.setClockForTest { now }
        AutoPlayOnStartController.setSdkIntProviderForTest { 32 }

        var autoPlayEnabled = true
        AutoPlayOnStartController.setAutoPlayEnabledProviderForTest { autoPlayEnabled }
        val controller = AutoPlayOnStartController(isAutoPlayEnabled = { autoPlayEnabled })
        controller.arm()
        val originalToken = AutoPlayOnStartController.currentPendingToken()
        val gen1 = AutoPlayOnStartController.onServiceQueueRestoreStarted()

        // 29s into restore, user presses explicit Play on a new restore generation (gen2) sharing the token.
        now += AutoPlayOnStartController.REQUEST_TTL_MS - 1_000L
        val gen2 = AutoPlayOnStartController.onServiceQueueRestoreStarted()
        AutoPlayOnStartController.requestPlayAfterRestore()

        // Stale terminal callback from gen1 carrying originalToken must NOT clear gen2's upgraded request.
        AutoPlayOnStartController.onServiceQueueRestoreTerminal("empty saved queue", originalToken, gen1)
        assertTrue(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // Past the original 30s deadline (now + 5s), the refreshed explicit request is still alive.
        now += 5_000L
        assertTrue(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // Even if auto_play_on_start is disabled before browser reconnect, browser must NOT cancel
        // the explicit media-key Play request.
        autoPlayEnabled = false
        controller.onActivityStart()
        val browser = mockPlayer(mediaItemCount = 3, playbackState = Player.STATE_READY, playWhenReady = false)
        controller.onBrowserConnected(browser) { true }
        verify(browser, times(1)).play()
        assertTrue(gen2 > gen1)
    }

    @Test
    fun logicalRestoreRestart_transfersExplicitPlayGenerationSoEmptyTerminalClearsIt() {
        AutoPlayOnStartController.setSdkIntProviderForTest { 32 }
        AutoPlayOnStartController.setAutoPlayEnabledProviderForTest { false }

        // Restore gen 1 starts; user presses explicit Play.
        val gen1 = AutoPlayOnStartController.onServiceQueueRestoreStarted()
        AutoPlayOnStartController.requestPlayAfterRestore()
        assertTrue(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // Server address changes mid-mapping -> logical restart transfers ownership to gen 2.
        val gen2 = AutoPlayOnStartController.onServiceQueueRestoreStarted(previousGeneration = gen1)
        assertTrue(gen2 > gen1)

        // Gen 2 terminates empty -> must clear the transferred explicit Play request.
        AutoPlayOnStartController.onServiceQueueRestoreTerminal("empty saved queue", 0L, gen2)
        assertFalse(AutoPlayOnStartController.hasPendingOrDeferredRequest())

        // Subsequent unrelated successful restore must NOT auto-play.
        val laterPlayer = mockPlayer(mediaItemCount = 2, playbackState = Player.STATE_READY, playWhenReady = false)
        assertFalse(AutoPlayOnStartController.consumeOnServiceQueueRestored(laterPlayer))
        verify(laterPlayer, never()).play()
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
