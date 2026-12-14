package com.eddyizm.tempus.service

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.eddyizm.tempus.model.Queue
import com.eddyizm.tempus.repository.QueueRepository
import com.eddyizm.tempus.subsonic.models.Child
import com.eddyizm.tempus.util.ConnectionUtil
import com.eddyizm.tempus.util.MappingUtil
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Resolves the saved queue for Media3 [MediaSession.Callback.onPlaybackResumption] so hardware
 * media buttons (e.g. steering-wheel Play/Pause) can restart [BaseMediaService] and resume
 * playback after the OS or car head unit kills the paused background service.
 *
 * Kept standalone from [BaseSessionCallback] and [BaseMediaService] to minimize upstream merge
 * surface.
 */
@OptIn(UnstableApi::class)
class PlaybackResumptionLoader(
    private val executor: Executor = defaultExecutor,
    private val pingsOutstanding: () -> Boolean = { ConnectionUtil.pingsOutstanding() },
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val loadStoredQueue: () -> List<Child>? = { QueueRepository().media },
    private val loadLastPlayed: () -> Queue? = {
        try {
            QueueRepository().lastPlayedMedia
        } catch (_: Exception) {
            null
        }
    },
    private val mapItems: (List<Child>) -> List<MediaItem> = { MappingUtil.mapMediaItems(it) },
    private val findIndexByMediaId: (List<MediaItem>, String) -> Int = { items, id ->
        MappingUtil.indexOfMediaId(items, id)
    },
    private val resumePositionFor: (Queue) -> Long = { MediaManager.resumePosition(it) },
    private val maxPingWaitMs: Long = DEFAULT_MAX_PING_WAIT_MS
) {
    fun load(
        player: Player,
        isForPlayback: Boolean
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val count = player.mediaItemCount
        if (count > 0) {
            val items = (0 until count).map { player.getMediaItemAt(it) }
            val currentIndex = player.currentMediaItemIndex.takeIf { it in 0 until count } ?: 0
            val positionMs = if (player.playbackState == Player.STATE_ENDED) {
                0L
            } else {
                player.currentPosition.takeIf { it != C.TIME_UNSET && it >= 0L } ?: 0L
            }
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(items, currentIndex, positionMs)
            )
        }

        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        executor.execute {
            try {
                if (future.isCancelled) return@execute
                if (isForPlayback && maxPingWaitMs > 0L) {
                    val deadline = nowMs() + maxPingWaitMs
                    while (pingsOutstanding() && !future.isCancelled && nowMs() < deadline) {
                        sleepMs(PING_POLL_INTERVAL_MS)
                    }
                }
                if (future.isCancelled) return@execute

                val storedQueue = loadStoredQueue()
                if (storedQueue.isNullOrEmpty()) {
                    future.setException(NoSuchElementException("No saved queue available for playback resumption"))
                    return@execute
                }

                val mediaItems = mapItems(storedQueue)
                if (mediaItems.isEmpty()) {
                    future.setException(NoSuchElementException("Saved queue mapped to no playable items"))
                    return@execute
                }

                val lastPlayed = loadLastPlayed()
                var startIndex = 0
                var startPositionMs = 0L
                if (lastPlayed != null) {
                    val found = findIndexByMediaId(mediaItems, lastPlayed.id)
                    if (found >= 0) {
                        startIndex = found
                        startPositionMs = resumePositionFor(lastPlayed).coerceAtLeast(0L)
                    }
                }

                future.set(
                    MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs)
                )
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                future.setException(e)
            } catch (t: Throwable) {
                future.setException(t)
            }
        }
        return future
    }

    companion object {
        private const val DEFAULT_MAX_PING_WAIT_MS = 1_500L
        private const val PING_POLL_INTERVAL_MS = 25L

        private val defaultExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TempusPlaybackResumption").apply { isDaemon = true }
        }

        @JvmStatic
        val defaultInstance: PlaybackResumptionLoader = PlaybackResumptionLoader()
    }
}
