package com.eddyizm.tempus.service

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import com.eddyizm.tempus.util.Preferences
import com.google.common.util.concurrent.ListenableFuture

/**
 * Coordinates one-shot auto-play of an existing queue on cold app start.
 *
 * Supports both activity-attached consumption (via [onBrowserConnected]) and service-side
 * consumption (via [consumeOnServiceQueueRestored] / [onServiceQueueRestoreFinished]) so that
 * transient activity stops (screen lock, permission prompts, activity recreation) during
 * asynchronous queue restoration do not drop cold-start playback.
 *
 * Kept standalone from [com.eddyizm.tempus.ui.activity.MainActivity] and [BaseMediaService]
 * to minimize upstream merge surface.
 */
class AutoPlayOnStartController(
    private val isAutoPlayEnabled: () -> Boolean = { Preferences.isAutoPlayOnStartEnabled() },
    private val useSharedCoordinator: Boolean = true,
) {
    fun interface SavedQueueChecker {
        fun hasSavedQueue(): Boolean
    }

    private var armed = false
    private var requestToken: Long = 0L
    private var attachedPlayer: Player? = null
    private var pendingListener: Player.Listener? = null

    fun arm() {
        armed = true
        if (useSharedCoordinator) {
            if (isAutoPlayEnabled()) {
                requestToken = PendingStartCoordinator.arm(null)
            } else {
                requestToken = 0L
            }
        }
    }

    /**
     * Arms cold-start auto-play and retains a narrowly scoped application-context [MediaBrowser]
     * connection until the startup request reaches a terminal outcome (consumed, cancelled, empty
     * queue, or expired). This prevents [BaseMediaService] from being destroyed while async queue
     * restoration is still in flight if the activity stops early (e.g. screen lock on cold launch).
     */
    @OptIn(UnstableApi::class)
    fun arm(context: Context) {
        armed = true
        if (useSharedCoordinator) {
            if (isAutoPlayEnabled()) {
                requestToken = PendingStartCoordinator.arm(context.applicationContext)
            } else {
                requestToken = 0L
            }
        }
    }

    /**
     * Detaches the activity's [MediaBrowser] listener when the activity stops, without cancelling
     * a still-pending startup playback request owned by the coordinator.
     */
    fun onActivityStop() {
        detachListener()
    }

    fun cancel() {
        armed = false
        detachListener()
        if (useSharedCoordinator && requestToken != 0L) {
            PendingStartCoordinator.cancel(requestToken)
            requestToken = 0L
        }
    }

    /**
     * Cancels any pending cold-start auto-play request process-wide (e.g. when an explicit
     * playback intent arrives on a recreated activity whose controller did not arm the original
     * request).
     */
    fun cancelForExplicitPlayback() {
        armed = false
        detachListener()
        requestToken = 0L
        if (useSharedCoordinator) {
            PendingStartCoordinator.cancelAny()
        }
    }

    fun onBrowserConnected(player: Player, savedQueueChecker: SavedQueueChecker) {
        if (!armed) return

        if (!isAutoPlayEnabled()) {
            cancel()
            return
        }

        if (useSharedCoordinator && requestToken != 0L && !PendingStartCoordinator.isPending(requestToken)) {
            armed = false
            detachListener()
            requestToken = 0L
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
        val token = requestToken
        armed = false
        detachListener()
        requestToken = 0L
        if (useSharedCoordinator && token != 0L) {
            if (!PendingStartCoordinator.tryConsume(token)) {
                return
            }
        }
        startPlayback(player)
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

    companion object {
        internal const val REQUEST_TTL_MS = 30_000L

        internal fun startPlayback(player: Player) {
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

        /**
         * Called by [BaseMediaService.restorePlayerFromQueue] on the main thread right after
         * items have been loaded and `player.prepare()` called. If a cold-start auto-play request
         * is still pending (e.g. activity stopped or recreated during restore), consumes it
         * exactly once and starts playback on [player].
         */
        @JvmStatic
        fun consumeOnServiceQueueRestored(player: Player): Boolean {
            if (player.mediaItemCount <= 0) return false
            if (!PendingStartCoordinator.tryConsumeLatest()) return false
            startPlayback(player)
            return true
        }

        /**
         * Returns the token of the currently pending startup request (or 0 if none), so an async
         * service restore can bind its terminal callback to the request that existed when it
         * started and avoid cancelling a newer request armed later.
         */
        @JvmStatic
        fun currentPendingToken(): Long = PendingStartCoordinator.currentToken()

        /**
         * Called by [BaseMediaService.restorePlayerFromQueue] when restoration terminates without
         * loading any items (empty saved queue, unmappable queue, or service destroyed) so a
         * stale startup request cannot linger for a future unrelated service connection.
         * If [expectedToken] is non-zero, only clears if that exact token is still active.
         */
        @JvmStatic
        fun onServiceQueueRestoreTerminal(reason: String, expectedToken: Long) {
            PendingStartCoordinator.clearTerminal(expectedToken)
        }
        @VisibleForTesting
        internal fun resetCoordinatorForTest() {
            PendingStartCoordinator.resetForTest()
        }

        @VisibleForTesting
        internal fun setClockForTest(clock: () -> Long) {
            PendingStartCoordinator.clock = clock
        }
    }

    /**
     * Process-scoped, main-thread serialized coordinator for the single in-flight cold-start
     * auto-play request. Never retains an Activity.
     */
    @OptIn(UnstableApi::class)
    internal object PendingStartCoordinator {
        private var nextToken = 1L
        private var activeToken = 0L
        private var armedAtMs = 0L
        private var keepAliveBrowserFuture: ListenableFuture<MediaBrowser>? = null
        private var expiryRunnable: Runnable? = null
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        @Volatile
        internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

        @Synchronized
        fun arm(appContext: Context?): Long {
            releaseKeepAliveAndTimerLocked()
            val token = nextToken++
            activeToken = token
            armedAtMs = clock()
            if (appContext != null) {
                try {
                    keepAliveBrowserFuture = MediaBrowser.Builder(
                        appContext,
                        SessionToken(appContext, ComponentName(appContext, MediaService::class.java))
                    ).buildAsync()
                } catch (_: Throwable) {
                    // In unit tests or restricted contexts where MediaBrowser cannot bind, fall back cleanly.
                    keepAliveBrowserFuture = null
                }
                scheduleExpiryLocked(token)
            }
            return token
        }

        @Synchronized
        fun isPending(token: Long): Boolean {
            if (activeToken == 0L || activeToken != token) return false
            if (isExpiredLocked()) {
                clearLocked()
                return false
            }
            return true
        }

        @Synchronized
        fun tryConsume(token: Long): Boolean {
            if (!isPending(token)) return false
            clearLocked()
            return true
        }

        @Synchronized
        fun tryConsumeLatest(): Boolean {
            if (activeToken == 0L) return false
            if (isExpiredLocked()) {
                clearLocked()
                return false
            }
            clearLocked()
            return true
        }

        @Synchronized
        fun cancel(token: Long) {
            if (activeToken == token) {
                clearLocked()
            }
        }

        @Synchronized
        fun currentToken(): Long = activeToken


        @Synchronized
        fun cancelAny() {
            clearLocked()
        }
        @Synchronized
        fun clearTerminal(expectedToken: Long) {
            if (expectedToken != 0L && activeToken == expectedToken) {
                clearLocked()
            }
        }
        @Synchronized
        fun resetForTest() {
            clearLocked()
            clock = { SystemClock.elapsedRealtime() }
        }

        private fun isExpiredLocked(): Boolean {
            return clock() - armedAtMs > REQUEST_TTL_MS
        }

        private fun clearLocked() {
            activeToken = 0L
            armedAtMs = 0L
            releaseKeepAliveAndTimerLocked()
        }

        private fun releaseKeepAliveAndTimerLocked() {
            val future = keepAliveBrowserFuture
            keepAliveBrowserFuture = null
            if (future != null) {
                releaseFutureOnMain(future)
            }
            val timer = expiryRunnable
            expiryRunnable = null
            if (timer != null) {
                try {
                    mainHandler.removeCallbacks(timer)
                } catch (_: Throwable) {
                    // Ignore in non-Android JVM tests.
                }
            }
        }

        private fun releaseFutureOnMain(future: ListenableFuture<MediaBrowser>) {
            val release = Runnable {
                try {
                    MediaBrowser.releaseFuture(future)
                } catch (_: Throwable) {
                    // Ignore release failures in tests or already-released futures.
                }
            }
            try {
                val mainLooper = Looper.getMainLooper()
                if (mainLooper == null || Looper.myLooper() === mainLooper) {
                    release.run()
                } else {
                    mainHandler.post(release)
                }
            } catch (_: Throwable) {
                release.run()
            }
        }

        private fun scheduleExpiryLocked(token: Long) {
            val runnable = Runnable {
                cancel(token)
            }
            expiryRunnable = runnable
            try {
                mainHandler.postDelayed(runnable, REQUEST_TTL_MS)
            } catch (_: Throwable) {
                expiryRunnable = null
            }
        }
    }
}
