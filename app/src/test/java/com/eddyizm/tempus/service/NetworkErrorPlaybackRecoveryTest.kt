package com.eddyizm.tempus.service

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.eddyizm.tempus.util.CachedVariantSelector
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.FileNotFoundException
import java.net.SocketTimeoutException
import java.util.concurrent.Executor

@UnstableApi
class NetworkErrorPlaybackRecoveryTest {

    private class FakeScheduler {
        var nowMs: Long = 10_000L
        val posted = ArrayDeque<Runnable>()
        val delayed = mutableListOf<Pair<Long, Runnable>>()

        fun post(r: Runnable) {
            posted.addLast(r)
        }

        fun postDelayed(r: Runnable, delayMs: Long) {
            delayed.add((nowMs + delayMs) to r)
        }

        fun remove(r: Runnable) {
            delayed.removeAll { it.second === r }
            posted.removeAll { it === r }
        }

        fun drainPosted() {
            while (posted.isNotEmpty()) {
                posted.removeFirst().run()
            }
        }

        fun advanceBy(ms: Long) {
            nowMs += ms
            while (true) {
                val due = delayed.filter { it.first <= nowMs }.minByOrNull { it.first } ?: break
                delayed.remove(due)
                due.second.run()
                drainPosted()
            }
        }
    }

    private fun mockUri(scheme: String, id: String? = null): Uri {
        val uri = mock<Uri>()
        whenever(uri.scheme).thenReturn(scheme)
        whenever(uri.getQueryParameter("id")).thenReturn(id)
        whenever(uri.getQueryParameter("timeOffset")).thenReturn(null)
        return uri
    }

    private fun mockMediaItem(
        id: String,
        uri: Uri,
    ): MediaItem {
        return MediaItem.Builder()
            .setMediaId(id)
            .setUri(uri)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
            .build()
    }

    private fun mockTimeline(windowCount: Int, nextOrder: Map<Int, Int>): Timeline {
        val timeline = mock<Timeline>()
        whenever(timeline.isEmpty).thenReturn(windowCount == 0)
        whenever(timeline.windowCount).thenReturn(windowCount)
        whenever(timeline.getNextWindowIndex(any(), any(), any())).thenAnswer { inv ->
            val current = inv.getArgument<Int>(0)
            nextOrder[current] ?: C.INDEX_UNSET
        }
        return timeline
    }

    private fun mockPlayer(
        items: List<MediaItem>,
        currentIndex: Int,
        timeline: Timeline,
        playWhenReady: Boolean = true,
        playbackState: Int = Player.STATE_IDLE,
        playerError: PlaybackException? = networkError(),
        repeatMode: Int = Player.REPEAT_MODE_OFF,
        shuffleEnabled: Boolean = false,
    ): Player {
        val player = mock<Player>()
        whenever(player.mediaItemCount).thenReturn(items.size)
        whenever(player.currentMediaItemIndex).thenReturn(currentIndex)
        whenever(player.currentMediaItem).thenReturn(items.getOrNull(currentIndex))
        for (i in items.indices) {
            whenever(player.getMediaItemAt(i)).thenReturn(items[i])
        }
        whenever(player.currentTimeline).thenReturn(timeline)
        whenever(player.playWhenReady).thenReturn(playWhenReady)
        whenever(player.playbackState).thenReturn(playbackState)
        whenever(player.playerError).thenReturn(playerError)
        whenever(player.repeatMode).thenReturn(repeatMode)
        whenever(player.shuffleModeEnabled).thenReturn(shuffleEnabled)
        return player
    }

    private fun networkError(
        code: Int = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        cause: Throwable? = SocketTimeoutException("timeout"),
    ): PlaybackException {
        return PlaybackException("network error", cause, code)
    }

    private fun createRecovery(
        scheduler: FakeScheduler,
        localPlayer: Player,
        activePlayer: Player = localPlayer,
        stopped: () -> Boolean = { false },
        connected: () -> Boolean = { false },
        streamingCacheEnabled: () -> Boolean = { true },
        completedDownloads: Set<String> = emptySet(),
        completeStreamingIds: Set<String> = emptySet(),
        remap: (MediaItem) -> MediaItem = { it },
        serverId: String? = "srv",
        restoreShuffleOrder: (Player, IntArray) -> Unit = { _, _ -> },
        backgroundExecutor: Executor = Executor { it.run() },
    ): NetworkErrorPlaybackRecovery {
        return NetworkErrorPlaybackRecovery(
            localPlayerProvider = { localPlayer },
            activePlayerProvider = { activePlayer },
            isServiceDestroyed = { false },
            isStoppedSinceError = stopped,
            isConnected = connected,
            isStreamingCacheEnabled = streamingCacheEnabled,
            isDownloadCompleted = { completedDownloads.contains(it) },
            indexCompleteStreamingTrackIds = { completeStreamingIds },
            remapItemForLocalPlayback = remap,
            postToMain = { scheduler.post(it) },
            postDelayedToMain = { r, d -> scheduler.postDelayed(r, d) },
            removeMainCallbacks = { scheduler.remove(it) },
            backgroundExecutor = backgroundExecutor,
            clock = { scheduler.nowMs },
            serverIdProvider = { serverId },
            restoreShuffleOrder = restoreShuffleOrder,
        )
    }

    @Test
    fun optionA_skipsToNextStreamingCachedTrackInShuffleOrder() {
        val scheduler = FakeScheduler()
        val items = listOf(
            mockMediaItem("t0", mockUri("https", "t0")),
            mockMediaItem("t1", mockUri("https", "t1")),
            mockMediaItem("t2", mockUri("https", "t2")),
        )
        // Shuffle order: 0 -> 2 -> 1
        val timeline = mockTimeline(3, mapOf(0 to 2, 2 to 1))
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline, shuffleEnabled = true)

        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            completeStreamingIds = setOf("t1", "t2"),
        )

        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()

        // Must pick index 2 (first in shuffle order), not index 1.
        val order = inOrder(player)
        order.verify(player).seekTo(2, 0L)
        order.verify(player).prepare()
        order.verify(player).play()
        assertFalse(recovery.hasActiveEpisode())
    }

    @Test
    fun optionA_skipsIncompleteDownloadAndRemapsCompletedDownload() {
        val scheduler = FakeScheduler()
        val streamUri1 = mockUri("https", "t1")
        val streamUri2 = mockUri("https", "t2")
        val localUri2 = mockUri("content")
        val item0 = mockMediaItem("t0", mockUri("https", "t0"))
        val item1 = mockMediaItem("t1", streamUri1) // not in completedDownloads (e.g. queued/downloading)
        val item2 = mockMediaItem("t2", streamUri2) // completed download still carrying stream URI
        val remappedItem2 = mockMediaItem("t2", localUri2)

        val timeline = mockTimeline(3, mapOf(0 to 1, 1 to 2))
        val player = mockPlayer(listOf(item0, item1, item2), currentIndex = 0, timeline = timeline)

        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            completedDownloads = setOf("t2"),
            remap = { item -> if (item.mediaId == "t2") remappedItem2 else item },
        )

        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()

        val order = inOrder(player)
        order.verify(player).replaceMediaItem(2, remappedItem2)
        order.verify(player).seekTo(2, 0L)
        order.verify(player).prepare()
        order.verify(player).play()
    }

    @Test
    fun optionA_doesNotSeekIfQueueChangedDuringBackgroundScan() {
        val scheduler = FakeScheduler()
        val pendingBg = ArrayDeque<Runnable>()
        val items = listOf(
            mockMediaItem("t0", mockUri("https", "t0")),
            mockMediaItem("t1", mockUri("https", "t1")),
        )
        val timeline = mockTimeline(2, mapOf(0 to 1))
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline)

        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            completeStreamingIds = setOf("t1"),
            backgroundExecutor = Executor { pendingBg.addLast(it) },
        )

        assertTrue(recovery.onPlayerError(player, networkError()))
        // Queue mutates before background scan finishes: index 1 now holds a different track.
        val mutatedItem = mockMediaItem("t99", mockUri("https", "t99"))
        whenever(player.getMediaItemAt(1)).thenReturn(mutatedItem)

        pendingBg.removeFirst().run()
        scheduler.drainPosted()

        verify(player, never()).seekTo(any<Int>(), any<Long>())
    }

    @Test
    fun optionA_ignoresRemotePlayerAndPausedPlayer() {
        val scheduler = FakeScheduler()
        val items = listOf(
            mockMediaItem("t0", mockUri("https", "t0")),
            mockMediaItem("t1", mockUri("https", "t1")),
        )
        val timeline = mockTimeline(2, mapOf(0 to 1))
        val localPlayer = mockPlayer(items, currentIndex = 0, timeline = timeline, playWhenReady = true)
        val castPlayer = mockPlayer(items, currentIndex = 0, timeline = timeline, playWhenReady = true)

        // Cast is active, not local ExoPlayer.
        val recoveryRemote = createRecovery(
            scheduler = scheduler,
            localPlayer = localPlayer,
            activePlayer = castPlayer,
            completeStreamingIds = setOf("t1"),
        )
        assertFalse(recoveryRemote.onPlayerError(castPlayer, networkError()))
        verify(castPlayer, never()).seekTo(any<Int>(), any<Long>())

        // Local player is paused (playWhenReady = false).
        val pausedLocal = mockPlayer(items, currentIndex = 0, timeline = timeline, playWhenReady = false)
        val recoveryPaused = createRecovery(
            scheduler = scheduler,
            localPlayer = pausedLocal,
            completeStreamingIds = setOf("t1"),
        )
        assertFalse(recoveryPaused.onPlayerError(pausedLocal, networkError()))
        verify(pausedLocal, never()).seekTo(any<Int>(), any<Long>())
    }

    @Test
    fun optionB_resumesOnConnectivityReturnEvenAfterMoreThan60Seconds() {
        val scheduler = FakeScheduler()
        val items = listOf(mockMediaItem("t0", mockUri("https", "t0")))
        val timeline = mockTimeline(1, emptyMap())
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline)

        val recovery = createRecovery(scheduler = scheduler, localPlayer = player)

        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()
        assertTrue(recovery.hasActiveEpisode())
        verify(player, never()).prepare()

        // Advance 90 seconds (beyond old 60s cutoff): backoff timer fires, and later connectivity returns.
        scheduler.nowMs += 90_000L
        recovery.onConnectivityAvailable()
        scheduler.drainPosted()

        verify(player, times(1)).prepare()
    }

    @Test
    fun optionB_handlesConnectivityEventArrivingBeforeOrDuringErrorScan() {
        val scheduler = FakeScheduler()
        val pendingBg = ArrayDeque<Runnable>()
        val items = listOf(mockMediaItem("t0", mockUri("https", "t0")))
        val timeline = mockTimeline(1, emptyMap())
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline)

        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            backgroundExecutor = Executor { pendingBg.addLast(it) },
        )

        // Connectivity event arrives while scan is in flight.
        assertTrue(recovery.onPlayerError(player, networkError()))
        recovery.onConnectivityAvailable()
        scheduler.drainPosted()
        verify(player, never()).prepare()

        // Scan completes with no cached candidate -> immediately retries because connectivity just arrived.
        pendingBg.removeFirst().run()
        scheduler.drainPosted()
        verify(player, times(1)).prepare()
    }

    @Test
    fun optionB_retriesWithBackoffOnSameNetworkOutageAndCancelsOnPermanentError() {
        val scheduler = FakeScheduler()
        val items = listOf(mockMediaItem("t0", mockUri("https", "t0")))
        val timeline = mockTimeline(1, emptyMap())
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline)

        val recovery = createRecovery(scheduler = scheduler, localPlayer = player)

        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()

        // Backoff timer fires after 5s without any network callback.
        scheduler.advanceBy(NetworkErrorPlaybackRecovery.INITIAL_BACKOFF_MS)
        verify(player, times(1)).prepare()

        // Subsequent permanent HTTP 401/404 error cancels the episode.
        val permanentError = PlaybackException("401", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertFalse(recovery.onPlayerError(player, permanentError))
        assertFalse(recovery.hasActiveEpisode())

        // Advancing time does not retry again.
        scheduler.advanceBy(60_000L)
        verify(player, times(1)).prepare()
    }

    @Test
    fun errorClassification_rejectsLocalFileIoUnspecifiedError() {
        val fileUri = mockUri("file")
        val fileError = PlaybackException("missing", FileNotFoundException("gone"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        assertFalse(NetworkErrorPlaybackRecovery.isTransientNetworkError(fileError, fileUri))

        val httpUri = mockUri("https", "t0")
        assertTrue(NetworkErrorPlaybackRecovery.isTransientNetworkError(fileError, httpUri))
    }

    @Test
    fun http503IsClassifiedAsTransientWhileHttp401IsPermanent() {
        val spec = DataSpec.Builder().setUri(mockUri("https", "t0")).build()
        val cause503 = HttpDataSource.InvalidResponseCodeException(503, "Service Unavailable", null, emptyMap(), spec, ByteArray(0))
        val err503 = PlaybackException("503", cause503, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertTrue(NetworkErrorPlaybackRecovery.isTransientNetworkError(err503, mockUri("https", "t0")))

        val cause401 = HttpDataSource.InvalidResponseCodeException(401, "Unauthorized", null, emptyMap(), spec, ByteArray(0))
        val err401 = PlaybackException("401", cause401, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertFalse(NetworkErrorPlaybackRecovery.isTransientNetworkError(err401, mockUri("https", "t0")))
    }

    @Test
    fun currentTrackPartialPrimaryFailureWithCompleteAlternate_restartsCurrentTrackAtTimestamp() {
        CachedVariantSelector.clearPreferAlternateVariants()
        val scheduler = FakeScheduler()
        val items = listOf(
            mockMediaItem("t0", mockUri("https", "t0")),
            mockMediaItem("t1", mockUri("https", "t1")),
        )
        val timeline = mockTimeline(2, mapOf(0 to 1))
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline)
        whenever(player.currentPosition).thenReturn(42_000L)

        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            connected = { true },
            completeStreamingIds = setOf("t0"),
        )

        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()

        assertTrue(CachedVariantSelector.consumePreferAlternateVariant(CachedVariantSelector.TrackIdentity("srv", "t0")))
        val order = inOrder(player)
        order.verify(player).seekTo(0, 42_000L)
        order.verify(player).prepare()
        order.verify(player).play()
    }

    @Test
    fun optionA_requestsPreferAlternateForStreamingCacheDestination() {
        CachedVariantSelector.clearPreferAlternateVariants()
        val scheduler = FakeScheduler()
        val items = listOf(
            mockMediaItem("t0", mockUri("https", "t0")),
            mockMediaItem("t1", mockUri("https", "t1")),
        )
        val timeline = mockTimeline(2, mapOf(0 to 1))
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline)

        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            connected = { true },
            completeStreamingIds = setOf("t1"),
            serverId = "srv",
        )

        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()

        assertTrue(CachedVariantSelector.consumePreferAlternateVariant(CachedVariantSelector.TrackIdentity("srv", "t1")))
        val order = inOrder(player)
        order.verify(player).seekTo(1, 0L)
        order.verify(player).prepare()
        order.verify(player).play()
    }

    @Test
    fun cancellationClearsAttemptedCandidatesSoFreshRetryCanSelectCachedTrack() {
        CachedVariantSelector.clearPreferAlternateVariants()
        val scheduler = FakeScheduler()
        val items = listOf(
            mockMediaItem("t0", mockUri("https", "t0")),
            mockMediaItem("t1", mockUri("https", "t1")),
        )
        val timeline = mockTimeline(2, mapOf(0 to 1))
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline)

        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            completeStreamingIds = setOf("t1"),
        )

        // First error skips to t1 (recording t0 & t1 as attempted in this episode).
        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()
        verify(player, times(1)).seekTo(1, 0L)

        // User pauses (terminal cancellation without intervening STATE_READY).
        recovery.onPlayWhenReadyChanged(false)

        // Later fresh error on t0 must be able to skip to t1 again (not contaminated by prior attempts).
        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()
        verify(player, times(2)).seekTo(1, 0L)
    }

    @Test
    fun userTrackChangeDuringRecoveryContinuationClearsAttemptedCandidates() {
        CachedVariantSelector.clearPreferAlternateVariants()
        val scheduler = FakeScheduler()
        val items = listOf(
            mockMediaItem("t0", mockUri("https", "t0")),
            mockMediaItem("t1", mockUri("https", "t1")),
        )
        val timeline = mockTimeline(2, mapOf(0 to 1))
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline)

        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            completeStreamingIds = setOf("t1"),
        )

        // 1. Track t0 fails; recovery skips to cached track t1 (preserving attempts during continuation).
        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()
        verify(player, times(1)).seekTo(1, 0L)

        // 2. Expected internal transition to t1 at index 1 must NOT clear preserved attempts.
        recovery.onQueueOrTrackChanged("t1", 1)

        // 3. Before t1 reaches STATE_READY, user manually switches back to t0 at index 0.
        recovery.onQueueOrTrackChanged("t0", 0)

        // 4. Fresh failure on t0 must still be able to skip to cached track t1.
        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()
        verify(player, times(2)).seekTo(1, 0L)
    }

    @Test
    fun userSwitchToDuplicateTrackAtDifferentIndexDuringContinuationClearsAttemptedCandidates() {
        CachedVariantSelector.clearPreferAlternateVariants()
        val scheduler = FakeScheduler()
        val items = listOf(
            mockMediaItem("t0", mockUri("https", "t0")),
            mockMediaItem("t1", mockUri("https", "t1")),
            mockMediaItem("t0", mockUri("https", "t0")), // duplicate track at index 2
        )
        val timeline = mockTimeline(3, mapOf(0 to 1, 1 to 2))
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline)

        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            completeStreamingIds = setOf("t0"),
        )

        // 1. Track t0 at index 0 fails; recovery restarts t0 at index 0 using complete alternate.
        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()
        verify(player, times(1)).seekTo(0, 0L)

        // 2. Expected internal transition to t0 at index 0 preserves attempts.
        recovery.onQueueOrTrackChanged("t0", 0)

        // 3. User switches to duplicate occurrence of t0 at index 2 (no timeline change).
        recovery.onQueueOrTrackChanged("t0", 2)
        whenever(player.currentMediaItemIndex).thenReturn(2)
        whenever(player.currentMediaItem).thenReturn(items[2])

        // 4. Fresh failure on duplicate occurrence at index 2 must get its own alternate retry.
        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()
        verify(player, times(1)).seekTo(2, 0L)
    }
    @Test
    fun optionA_preservesShuffleOrderWhenRemappingCompletedDownload() {
        val scheduler = FakeScheduler()
        val item0 = mockMediaItem("t0", mockUri("https", "t0"))
        val item1 = mockMediaItem("t1", mockUri("https", "t1"))
        val item2 = mockMediaItem("t2", mockUri("https", "t2"))
        val remapped2 = mockMediaItem("t2", mockUri("content"))
        val items = listOf(item0, item1, item2)

        // Shuffle order: 0 -> 2 -> 1
        val timeline = mockTimeline(3, mapOf(0 to 2, 2 to 1))
        whenever(timeline.getFirstWindowIndex(true)).thenReturn(0)
        val player = mockPlayer(items, currentIndex = 0, timeline = timeline, shuffleEnabled = true)

        var restoredOrder: IntArray? = null
        val recovery = createRecovery(
            scheduler = scheduler,
            localPlayer = player,
            completedDownloads = setOf("t2"),
            remap = { item -> if (item.mediaId == "t2") remapped2 else item },
            restoreShuffleOrder = { _, order -> restoredOrder = order },
        )

        assertTrue(recovery.onPlayerError(player, networkError()))
        scheduler.drainPosted()

        org.junit.Assert.assertArrayEquals(intArrayOf(0, 2, 1), restoredOrder)
        val order = inOrder(player)
        order.verify(player).replaceMediaItem(2, remapped2)
        order.verify(player).seekTo(2, 0L)
        order.verify(player).prepare()
        order.verify(player).play()
    }
}
