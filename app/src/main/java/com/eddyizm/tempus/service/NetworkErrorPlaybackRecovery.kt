package com.eddyizm.tempus.service

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.datasource.HttpDataSource
import com.eddyizm.tempus.subsonic.utils.CacheUtil
import com.eddyizm.tempus.util.CachedVariantSelector
import com.eddyizm.tempus.util.Constants
import com.eddyizm.tempus.util.DownloadUtil
import com.eddyizm.tempus.util.MappingUtil
import com.eddyizm.tempus.util.Preferences
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlin.random.Random
import java.net.UnknownHostException
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Coordinates unified recovery for transient network playback failures on the local ExoPlayer:
 *
 * - **Option A (skip to cached/downloaded track):** scans upcoming queue items in actual playback
 *   order (`Timeline.getNextWindowIndex`) on a background executor using a single O(K) streaming-cache
 *   index plus completed-download / local-URI checks. If a playable local/cached track is found,
 *   remaps it if needed (e.g., newly completed download), seeks to it, and starts playback.
 * - **Option B (auto-resume when network/server recovers):** when no locally playable track exists,
 *   arms a recovery episode that retries immediately on connectivity/address restoration (even when
 *   no `localAddress` is configured) and also retries with capped exponential backoff for same-network
 *   server outages where Android emits no network callback.
 *
 * Kept standalone from [BaseMediaService] to minimize upstream merge surface.
 */
@UnstableApi
class NetworkErrorPlaybackRecovery internal constructor(
    private val localPlayerProvider: () -> Player?,
    private val activePlayerProvider: () -> Player?,
    private val isServiceDestroyed: () -> Boolean,
    private val isStoppedSinceError: () -> Boolean,
    private val isConnected: () -> Boolean,
    private val isStreamingCacheEnabled: () -> Boolean,
    private val isDownloadCompleted: (String) -> Boolean,
    private val indexCompleteStreamingTrackIds: () -> Set<String>,
    private val remapItemForLocalPlayback: (MediaItem) -> MediaItem,
    private val postToMain: (Runnable) -> Unit,
    private val postDelayedToMain: (Runnable, Long) -> Unit,
    private val removeMainCallbacks: (Runnable) -> Unit,
    private val backgroundExecutor: Executor,
    private val clock: () -> Long,
    private val initialBackoffMs: Long = INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = MAX_BACKOFF_MS,
    private val maxEpisodeDurationMs: Long = MAX_EPISODE_DURATION_MS,
    private val recentConnectivityWindowMs: Long = RECENT_CONNECTIVITY_WINDOW_MS,
    private val serverIdProvider: () -> String? = { null },
    private val restoreShuffleOrder: (Player, IntArray) -> Unit = { player, order ->
        if (player is ExoPlayer) {
            player.shuffleOrder = ShuffleOrder.DefaultShuffleOrder(order, Random.nextLong())
        }
    },
) {
    constructor(
        context: Context,
        localPlayerProvider: () -> Player?,
        activePlayerProvider: () -> Player?,
        isServiceDestroyed: () -> Boolean,
        isStoppedSinceError: () -> Boolean,
        mainHandler: Handler = Handler(Looper.getMainLooper()),
    ) : this(
        localPlayerProvider = localPlayerProvider,
        activePlayerProvider = activePlayerProvider,
        isServiceDestroyed = isServiceDestroyed,
        isStoppedSinceError = isStoppedSinceError,
        isConnected = { CacheUtil.isConnected() },
        isStreamingCacheEnabled = { Preferences.getStreamingCacheSize() > 0L },
        isDownloadCompleted = { mediaId ->
            DownloadUtil.getDownloadTracker(context.applicationContext).isDownloadCompleted(mediaId)
        },
        indexCompleteStreamingTrackIds = {
            if (Preferences.getStreamingCacheSize() <= 0L) {
                emptySet()
            } else {
                try {
                    CachedVariantSelector.indexCompleteTrackIds(
                        DownloadUtil.getStreamingCacheForPreload(context.applicationContext),
                        Preferences.getServerId()
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to index streaming cache keys", e)
                    emptySet()
                }
            }
        },
        serverIdProvider = { Preferences.getServerId() },
        remapItemForLocalPlayback = { item -> MappingUtil.mapMediaItem(item) },
        postToMain = { mainHandler.post(it) },
        postDelayedToMain = { r, delay -> mainHandler.postDelayed(r, delay) },
        removeMainCallbacks = { mainHandler.removeCallbacks(it) },
        backgroundExecutor = defaultExecutor,
        clock = { SystemClock.elapsedRealtime() },
    )

    internal data class CandidateSnapshot(
        val index: Int,
        val mediaId: String,
        val uri: Uri?,
        val isRadio: Boolean,
        val item: MediaItem,
    )

    private data class RecoveryEpisode(
        val generation: Long,
        val failedIndex: Int,
        val failedMediaId: String,
        val armedAtMs: Long,
        var nextBackoffMs: Long,
        var lastRetryAtMs: Long,
        var scanning: Boolean,
    )

    private var continuationTargetMediaId: String? = null
    private var continuationTargetIndex: Int = C.INDEX_UNSET

    private val attemptedCurrentAlternateIds = HashSet<String>()
    private var generation = 0L
    private var episode: RecoveryEpisode? = null
    private val attemptedSkipMediaIds = HashSet<String>()
    private var lastConnectivityEventAtMs = Long.MIN_VALUE
    private var scheduledRetryRunnable: Runnable? = null

    /**
     * Handles a player error on the main thread.
     *
     * Returns `true` if this controller took ownership of the error (either started a skip scan,
     * armed network recovery, or cancelled an existing episode on a permanent error).
     */
    fun onPlayerError(player: Player, error: PlaybackException): Boolean {
        if (isServiceDestroyed()) return false
        if (!isActiveLocalPlayer(player)) return false

        val currentItem = player.currentMediaItem
        val failedIndex = player.currentMediaItemIndex
        val currentUri = currentItem?.localConfiguration?.uri ?: currentItem?.requestMetadata?.mediaUri

        if (!isTransientNetworkError(error, currentUri)) {
            // Permanent failure (401/403/404, decoder error, local file I/O error): stop any active
            // recovery episode so we don't keep retrying a permanently failing track.
            clearEpisode("non-recoverable error ${error.errorCodeName}")
            return false
        }

        if (isStoppedSinceError() || !player.playWhenReady) {
            clearEpisode("no playback intent")
            return false
        }

        if (currentItem == null || failedIndex == C.INDEX_UNSET) {
            return false
        }

        val now = clock()
        val failedMediaId = currentItem.mediaId
        attemptedSkipMediaIds.add(failedMediaId)

        // Preserve episode start time and backoff if this is a retry failure for the same episode.
        val existing = episode
        val sameEpisode = existing != null && existing.failedMediaId == failedMediaId && existing.failedIndex == failedIndex
        val armedAt = if (sameEpisode) existing!!.armedAtMs else now
        if (now - armedAt > maxEpisodeDurationMs) {
            clearEpisode("recovery episode expired")
            return true
        }

        val nextBackoff = if (sameEpisode) {
            (existing!!.nextBackoffMs * 2L).coerceAtMost(maxBackoffMs)
        } else {
            initialBackoffMs
        }

        cancelScheduledRetry()
        val episodeGen = ++generation
        val currentEpisode = RecoveryEpisode(
            generation = episodeGen,
            failedIndex = failedIndex,
            failedMediaId = failedMediaId,
            armedAtMs = armedAt,
            nextBackoffMs = nextBackoff,
            lastRetryAtMs = if (sameEpisode) existing!!.lastRetryAtMs else 0L,
            scanning = true,
        )
        episode = currentEpisode

        // Capture upcoming candidates in actual playback order on the main thread (shuffle-safe).
        val failedResumePositionMs = player.currentPosition.coerceAtLeast(0L)
        val failedType = currentItem.mediaMetadata.extras?.getString("type")
        val failedIsRadio = failedType == Constants.MEDIA_TYPE_RADIO || failedMediaId.startsWith("ir-")
        val canTryCurrentAlternate = !failedIsRadio && !attemptedCurrentAlternateIds.contains(failedMediaId)
        val candidates = captureCandidatesInPlaybackOrder(player, failedIndex)
        val allowStreamingCache = isStreamingCacheEnabled()
        val attemptedSnapshot = HashSet(attemptedSkipMediaIds)
        val serverId = serverIdProvider()

        backgroundExecutor.execute {
            var completeStreamingIds: Set<String>? = null
            var retryCurrentIdentity: CachedVariantSelector.TrackIdentity? = null
            if (canTryCurrentAlternate && allowStreamingCache) {
                val identity = CachedVariantSelector.parseTrackIdentity(currentUri, serverId)
                if (identity != null) {
                    completeStreamingIds = indexCompleteStreamingTrackIds()
                    if (completeStreamingIds.contains(identity.trackId)) {
                        retryCurrentIdentity = identity
                    }
                }
            }

            val selected = if (retryCurrentIdentity != null) {
                null
            } else {
                findBestLocalCandidate(
                    candidates = candidates,
                    attemptedMediaIds = attemptedSnapshot,
                    allowStreamingCache = allowStreamingCache,
                    serverId = serverId,
                    precomputedStreamingIds = completeStreamingIds,
                )
            }

            postToMain(Runnable {
                handleScanResult(
                    episodeGen = episodeGen,
                    player = player,
                    failedIndex = failedIndex,
                    failedMediaId = failedMediaId,
                    failedResumePositionMs = failedResumePositionMs,
                    retryCurrentIdentity = retryCurrentIdentity,
                    selected = selected,
                )
            })
        }

        return true
    }

    /**
     * Called when Android reports network availability/capability restoration or when a ping /
     * server-address switch resolves. Safe to call from any thread.
     */
    fun onConnectivityAvailable() {
        postToMain(Runnable {
            if (isServiceDestroyed()) return@Runnable
            val now = clock()
            lastConnectivityEventAtMs = now
            val activeEpisode = episode ?: return@Runnable
            if (activeEpisode.scanning) {
                // Scan is still running; handleScanResult will see lastConnectivityEventAtMs >= armedAtMs
                // and trigger an immediate retry if no cached track was found.
                return@Runnable
            }
            val player = activePlayerProvider() ?: return@Runnable
            if (!isActiveLocalPlayer(player)) {
                clearEpisode("player switched away from local")
                return@Runnable
            }
            if (isStoppedSinceError() || !player.playWhenReady) {
                clearEpisode("no playback intent on connectivity")
                return@Runnable
            }
            if (now - activeEpisode.armedAtMs > maxEpisodeDurationMs) {
                clearEpisode("recovery episode expired on connectivity")
                return@Runnable
            }
            // Reset backoff on fresh connectivity and retry immediately if player is still failed/idle.
            activeEpisode.nextBackoffMs = initialBackoffMs
            attemptPrepareRetry(player, activeEpisode, forceImmediate = true)
        })
    }

    fun onPlaybackReadyOrPlaying() {
        attemptedSkipMediaIds.clear()
        attemptedCurrentAlternateIds.clear()
        clearEpisode("playback recovered")
    }

    fun onPlayWhenReadyChanged(playWhenReady: Boolean) {
        if (!playWhenReady) {
            clearEpisode("playWhenReady=false")
        }
    }

    fun onQueueOrTrackChanged(currentMediaId: String?, currentIndex: Int) {
        val active = episode
        if (active != null && (currentMediaId != active.failedMediaId || currentIndex != active.failedIndex)) {
            clearEpisode("track changed")
            return
        }
        val expectedTarget = continuationTargetMediaId
        if (expectedTarget != null && (currentMediaId != expectedTarget || currentIndex != continuationTargetIndex)) {
            clearEpisode("track changed away from recovery continuation target")
        }
    }

    fun onTimelineChanged(player: Player) {
        val active = episode
        val currentId = player.currentMediaItem?.mediaId
        val currentIdx = player.currentMediaItemIndex
        if (active != null) {
            if (currentId != active.failedMediaId || currentIdx != active.failedIndex) {
                clearEpisode("timeline changed")
            }
            return
        }
        val expectedTarget = continuationTargetMediaId
        if (expectedTarget != null && (currentId != expectedTarget || currentIdx != continuationTargetIndex)) {
            clearEpisode("timeline changed away from recovery continuation target")
        }
    }

    fun onPlayerSwitched() {
        clearEpisode("player switched")
    }
    fun onDestroy() {
        attemptedSkipMediaIds.clear()
        attemptedCurrentAlternateIds.clear()
        CachedVariantSelector.clearPreferAlternateVariants()
        clearEpisode("service destroyed")
    }

    @VisibleForTesting
    internal fun hasActiveEpisode(): Boolean = episode != null

    private fun handleScanResult(
        episodeGen: Long,
        player: Player,
        failedIndex: Int,
        failedMediaId: String,
        failedResumePositionMs: Long,
        retryCurrentIdentity: CachedVariantSelector.TrackIdentity?,
        selected: SelectedCandidate?,
    ) {
        if (isServiceDestroyed()) return
        val active = episode ?: return
        if (active.generation != episodeGen) return
        active.scanning = false

        if (!isActiveLocalPlayer(player) || isStoppedSinceError() || !player.playWhenReady) {
            clearEpisode("invalidated before scan result")
            return
        }

        if (player.currentMediaItemIndex != failedIndex || player.currentMediaItem?.mediaId != failedMediaId) {
            clearEpisode("current item changed during scan")
            return
        }

        // If playback already recovered (e.g. from an earlier prepare), do nothing.
        if (player.playbackState != Player.STATE_IDLE || player.playerError == null) {
            clearEpisode("player no longer in error state")
            return
        }

        // If the current track itself has a complete alternate variant in the streaming cache
        // (e.g., partial primary failed mid-stream while Android still reports connectivity),
        // restart the current track at its playback timestamp using a fresh stream boundary so
        // StreamingCacheDataSource selects the complete alternate variant cleanly.
        if (retryCurrentIdentity != null) {
            attemptedCurrentAlternateIds.add(failedMediaId)
            CachedVariantSelector.requestPreferAlternateVariant(retryCurrentIdentity)
            Log.i(TAG, "Restarting track $failedMediaId with complete cached alternate at ${failedResumePositionMs}ms")
            clearEpisode("restarting current track with complete cached alternate", preserveAttempts = true)
            continuationTargetMediaId = failedMediaId
            continuationTargetIndex = failedIndex
            player.seekTo(failedIndex, failedResumePositionMs)
            player.prepare()
            player.play()
            return
        }

        if (selected != null) {
            // Revalidate destination index & identity before seeking.
            val destIndex = selected.snapshot.index
            if (destIndex in 0 until player.mediaItemCount &&
                player.getMediaItemAt(destIndex).mediaId == selected.snapshot.mediaId
            ) {
                if (selected.needsRemap) {
                    val remapped = selected.remappedItem
                    if (remapped != null && remapped.mediaId == selected.snapshot.mediaId) {
                        replaceMediaItemPreservingShuffleOrder(player, destIndex, remapped)
                    }
                }
                if (selected.streamingCacheIdentity != null) {
                    CachedVariantSelector.requestPreferAlternateVariant(selected.streamingCacheIdentity)
                }
                Log.i(TAG, "Skipping unavailable track $failedMediaId -> locally available ${selected.snapshot.mediaId} at index $destIndex")
                attemptedSkipMediaIds.add(selected.snapshot.mediaId)
                clearEpisode("skipped to cached track", preserveAttempts = true)
                continuationTargetMediaId = selected.snapshot.mediaId
                continuationTargetIndex = destIndex
                player.seekTo(destIndex, 0L)
                player.prepare()
                player.play()
                return
            }
        }
        // Option B: no locally playable track found — wait for network/server recovery.
        val now = clock()
        val hadRecentConnectivity = lastConnectivityEventAtMs != Long.MIN_VALUE &&
            (now - lastConnectivityEventAtMs) in 0L..recentConnectivityWindowMs
        if (hadRecentConnectivity && now - active.lastRetryAtMs >= MIN_RETRY_INTERVAL_MS) {
            attemptPrepareRetry(player, active, forceImmediate = true)
        } else {
            scheduleNextBackoffRetry(active)
        }
    }

    private fun attemptPrepareRetry(player: Player, active: RecoveryEpisode, forceImmediate: Boolean) {
        if (isServiceDestroyed()) return
        if (!isActiveLocalPlayer(player) || isStoppedSinceError() || !player.playWhenReady) {
            clearEpisode("no playback intent at retry")
            return
        }
        val now = clock()
        if (now - active.armedAtMs > maxEpisodeDurationMs) {
            clearEpisode("recovery episode expired")
            return
        }
        if (player.playbackState != Player.STATE_IDLE || player.playerError == null) {
            // Already preparing/buffering/playing.
            return
        }
        if (!forceImmediate && now - active.lastRetryAtMs < MIN_RETRY_INTERVAL_MS) {
            scheduleNextBackoffRetry(active)
            return
        }
        if (forceImmediate && now - active.lastRetryAtMs < MIN_IMMEDIATE_RETRY_GAP_MS) {
            // Deduplicate rapid back-to-back onAvailable + onCapabilitiesChanged + ping callbacks.
            scheduleNextBackoffRetry(active)
            return
        }

        cancelScheduledRetry()
        active.lastRetryAtMs = now
        Log.i(TAG, "Retrying playback preparation for ${active.failedMediaId}")
        player.prepare()
    }

    private fun scheduleNextBackoffRetry(active: RecoveryEpisode) {
        cancelScheduledRetry()
        val targetGen = active.generation
        val delayMs = active.nextBackoffMs
        val runnable = Runnable {
            scheduledRetryRunnable = null
            if (isServiceDestroyed()) return@Runnable
            val current = episode ?: return@Runnable
            if (current.generation != targetGen) return@Runnable
            val player = activePlayerProvider() ?: return@Runnable
            if (!isActiveLocalPlayer(player) || isStoppedSinceError() || !player.playWhenReady) {
                clearEpisode("no playback intent on timer")
                return@Runnable
            }
            if (clock() - current.armedAtMs > maxEpisodeDurationMs) {
                clearEpisode("recovery episode expired on timer")
                return@Runnable
            }
            if (player.playbackState == Player.STATE_IDLE && player.playerError != null) {
                attemptPrepareRetry(player, current, forceImmediate = false)
            }
        }
        scheduledRetryRunnable = runnable
        postDelayedToMain(runnable, delayMs)
    }

    private fun cancelScheduledRetry() {
        scheduledRetryRunnable?.let { removeMainCallbacks(it) }
        scheduledRetryRunnable = null
    }

    private fun clearEpisode(reason: String, preserveAttempts: Boolean = false) {
        generation++
        cancelScheduledRetry()
        if (!preserveAttempts) {
            continuationTargetMediaId = null
            continuationTargetIndex = C.INDEX_UNSET
            attemptedSkipMediaIds.clear()
            attemptedCurrentAlternateIds.clear()
            CachedVariantSelector.clearPreferAlternateVariants()
        }
        if (episode != null) {
            Log.d(TAG, "Clearing network recovery episode: $reason")
            episode = null
        }
    }

    private fun isActiveLocalPlayer(player: Player): Boolean {
        val local = localPlayerProvider() ?: return false
        val active = activePlayerProvider() ?: return false
        return player === local && active === local
    }

    private fun captureCandidatesInPlaybackOrder(
        player: Player,
        startIndex: Int,
    ): List<CandidateSnapshot> {
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return emptyList()
        val windowCount = timeline.windowCount
        if (windowCount <= 1) return emptyList()

        // Under REPEAT_MODE_ONE, Timeline.getNextWindowIndex always returns the same index.
        // Fall back to REPEAT_MODE_OFF when scanning for an alternate cached track so we can
        // actually traverse the rest of the queue if the current track is unreachable.
        val traversalRepeatMode = if (player.repeatMode == Player.REPEAT_MODE_ONE) {
            Player.REPEAT_MODE_OFF
        } else {
            player.repeatMode
        }
        val shuffleEnabled = player.shuffleModeEnabled

        val result = ArrayList<CandidateSnapshot>()
        val visited = HashSet<Int>()
        visited.add(startIndex)
        var idx = startIndex

        repeat(windowCount - 1) {
            idx = timeline.getNextWindowIndex(idx, traversalRepeatMode, shuffleEnabled)
            if (idx == C.INDEX_UNSET || !visited.add(idx)) return result
            if (idx !in 0 until player.mediaItemCount) return result
            val item = player.getMediaItemAt(idx)
            val uri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri
            val type = item.mediaMetadata.extras?.getString("type")
            val isRadio = type == Constants.MEDIA_TYPE_RADIO || item.mediaId.startsWith("ir-")
            result.add(
                CandidateSnapshot(
                    index = idx,
                    mediaId = item.mediaId,
                    uri = uri,
                    isRadio = isRadio,
                    item = item,
                )
            )
        }
        return result
    }

    private data class SelectedCandidate(
        val snapshot: CandidateSnapshot,
        val needsRemap: Boolean,
        val remappedItem: MediaItem?,
        val streamingCacheIdentity: CachedVariantSelector.TrackIdentity? = null,
    )

    private fun replaceMediaItemPreservingShuffleOrder(player: Player, index: Int, item: MediaItem) {
        val savedOrder = if (player.shuffleModeEnabled) {
            ShuffleOrderPersistence.extractOrder(player.currentTimeline)
        } else {
            null
        }
        player.replaceMediaItem(index, item)
        if (savedOrder != null && savedOrder.size == player.mediaItemCount) {
            restoreShuffleOrder(player, savedOrder)
        }
    }

    private fun findBestLocalCandidate(
        candidates: List<CandidateSnapshot>,
        attemptedMediaIds: Set<String>,
        allowStreamingCache: Boolean,
        serverId: String?,
        precomputedStreamingIds: Set<String>? = null,
    ): SelectedCandidate? {
        if (candidates.isEmpty()) return null

        var cachedTrackIds: Set<String>? = precomputedStreamingIds
        for (candidate in candidates) {
            if (attemptedMediaIds.contains(candidate.mediaId)) continue
            if (candidate.isRadio) continue

            // 1. Direct local file/content URI.
            if (isLocalPlayableUri(candidate.uri)) {
                return SelectedCandidate(candidate, needsRemap = false, remappedItem = null)
            }

            // 2. Completed Media3 download.
            if (isDownloadCompleted(candidate.mediaId)) {
                val remapped = try {
                    remapItemForLocalPlayback(candidate.item)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to remap completed download ${candidate.mediaId}", e)
                    null
                }
                val remappedUri = remapped?.localConfiguration?.uri ?: remapped?.requestMetadata?.mediaUri
                val needsRemap = remapped != null && remappedUri != candidate.uri
                return SelectedCandidate(candidate, needsRemap = needsRemap, remappedItem = remapped)
            }

            // 3. Complete streaming-cache variant (single O(K) index lazily built once per scan).
            if (allowStreamingCache) {
                val identity = CachedVariantSelector.parseTrackIdentity(candidate.uri, serverId)
                if (identity != null) {
                    if (cachedTrackIds == null) {
                        cachedTrackIds = indexCompleteStreamingTrackIds()
                    }
                    if (cachedTrackIds.contains(identity.trackId)) {
                        return SelectedCandidate(
                            snapshot = candidate,
                            needsRemap = false,
                            remappedItem = null,
                            streamingCacheIdentity = identity,
                        )
                    }
                }
            }
        }
        return null
    }

    companion object {
        private const val TAG = "NetworkErrorRecovery"
        internal const val INITIAL_BACKOFF_MS = 5_000L
        internal const val MAX_BACKOFF_MS = 30_000L
        internal const val MAX_EPISODE_DURATION_MS = 10 * 60_000L
        internal const val RECENT_CONNECTIVITY_WINDOW_MS = 3_000L
        private const val MIN_RETRY_INTERVAL_MS = 1_000L
        private const val MIN_IMMEDIATE_RETRY_GAP_MS = 1_500L

        private val defaultExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TempusNetworkRecovery").apply { isDaemon = true }
        }

        @VisibleForTesting
        internal fun isLocalPlayableUri(uri: Uri?): Boolean {
            val scheme = uri?.scheme?.lowercase() ?: return false
            return scheme == "file" || scheme == "content"
        }

        @VisibleForTesting
        internal fun isTransientNetworkError(error: PlaybackException, currentUri: Uri?): Boolean {
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> true
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> isTransientHttpStatus(error.cause)
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> {
                    val isHttpSource = currentUri?.scheme?.lowercase() in setOf("http", "https")
                    isHttpSource || hasNetworkCause(error.cause)
                }
                else -> false
            }
        }

        private fun isTransientHttpStatus(cause: Throwable?): Boolean {
            var current = cause
            var depth = 0
            while (current != null && depth < 8) {
                if (current is HttpDataSource.InvalidResponseCodeException) {
                    return current.responseCode == 408 ||
                        current.responseCode == 429 ||
                        current.responseCode == 502 ||
                        current.responseCode == 503 ||
                        current.responseCode == 504
                }
                current = current.cause
                depth++
            }
            return false
        }

        private fun hasNetworkCause(cause: Throwable?): Boolean {
            var current = cause
            var depth = 0
            while (current != null && depth < 8) {
                if (current is HttpDataSource.HttpDataSourceException ||
                    current is UnknownHostException ||
                    current is SocketTimeoutException ||
                    current is SocketException
                ) {
                    return true
                }
                // Non-network IOExceptions (e.g. local FileNotFoundException) do not match above.
                current = current.cause
                depth++
            }
            return false
        }
    }
}
