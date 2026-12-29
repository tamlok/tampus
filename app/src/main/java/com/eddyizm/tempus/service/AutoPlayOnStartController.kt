package com.eddyizm.tempus.service

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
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
            val enabled = isAutoPlayEnabled()
            if (enabled) {
                requestToken = PendingStartCoordinator.arm(null)
                Log.i(TAG, "arm() armed startupRequestId=$requestToken (no keep-alive context)")
            } else {
                requestToken = 0L
                Log.i(TAG, "arm() setting disabled; startupRequestId=0")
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
            val enabled = isAutoPlayEnabled()
            if (enabled) {
                requestToken = PendingStartCoordinator.arm(context.applicationContext)
                Log.i(TAG, "arm(context) armed startupRequestId=$requestToken")
            } else {
                requestToken = 0L
                Log.i(TAG, "arm(context) setting disabled; startupRequestId=0")
            }
        }
    }

    /**
     * Marks the host activity as started (foreground) so cold-start auto-play knows
     * Media3 can safely promote [MediaService] to a foreground service on API 31+.
     */
    fun onActivityStart() {
        if (useSharedCoordinator) {
            PendingStartCoordinator.onActivityStart()
        }
    }

    /**
     * Detaches the activity's [MediaBrowser] listener when the activity stops, without cancelling
     * a still-pending startup playback request owned by the coordinator.
     */
    fun onActivityStop() {
        Log.i(TAG, "onActivityStop() detaching listener (armed=$armed, startupRequestId=$requestToken)")
        detachListener()
        if (useSharedCoordinator) {
            PendingStartCoordinator.onActivityStop()
        }
    }

    fun cancel() {
        Log.i(TAG, "cancel() (wasArmed=$armed, startupRequestId=$requestToken)")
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
        Log.i(TAG, "cancelForExplicitPlayback() (wasArmed=$armed, startupRequestId=$requestToken)")
        armed = false
        detachListener()
        requestToken = 0L
        if (useSharedCoordinator) {
            PendingStartCoordinator.cancelAny()
        }
    }

    fun onBrowserConnected(player: Player, savedQueueChecker: SavedQueueChecker) {
        val hasDeferred = useSharedCoordinator && PendingStartCoordinator.hasDeferredRequest()
        if (!armed && !hasDeferred) {
            Log.d(TAG, "onBrowserConnected() ignored: not armed")
            return
        }

        if (hasDeferred) {
            val isAutomaticDeferred = PendingStartCoordinator.isDeferredRequestAutomatic()
            if (isAutomaticDeferred && !isAutoPlayEnabled()) {
                Log.i(TAG, "onBrowserConnected() cancelling deferred automatic request: setting disabled")
                PendingStartCoordinator.cancelAny()
                return
            }
            val count = player.mediaItemCount
            Log.i(TAG, "onBrowserConnected() handling deferred startup request (mediaItemCount=$count, auto=$isAutomaticDeferred)")
            if (count > 0) {
                if (PendingStartCoordinator.tryConsumeDeferred(isAutoPlayEnabled())) {
                    Log.i(TAG, "onBrowserConnected() starting deferred playback immediately")
                    invokeStartupPlayback(player)
                }
                return
            }
            if (!savedQueueChecker.hasSavedQueue()) {
                Log.i(TAG, "onBrowserConnected() clearing deferred request: no saved queue in DB")
                PendingStartCoordinator.cancelAny()
                return
            }
            // Queue restore is in flight in a (possibly recreated) MediaService.
            // Re-arming the activity-side listener allows immediate start when timeline populates,
            // and service-side consumeOnServiceQueueRestored() can also consume the deferred request
            // now that the activity is foreground.
            armed = true
            requestToken = PendingStartCoordinator.currentToken()
            attachRestoreListener(player)
            return
        }

        if (useSharedCoordinator && requestToken != 0L && !PendingStartCoordinator.isPending(requestToken)) {
            Log.i(TAG, "onBrowserConnected() startupRequestId=$requestToken no longer pending (already consumed/cancelled/expired)")
            armed = false
            detachListener()
            requestToken = 0L
            return
        }

        val isAutomaticActive = !useSharedCoordinator ||
            requestToken == 0L ||
            PendingStartCoordinator.isActiveRequestAutomatic(requestToken)
        if (isAutomaticActive && !isAutoPlayEnabled()) {
            Log.i(TAG, "onBrowserConnected() cancelling: setting disabled")
            cancel()
            return
        }

        val count = player.mediaItemCount
        Log.i(TAG, "onBrowserConnected() startupRequestId=$requestToken mediaItemCount=$count")

        if (count > 0) {
            triggerPlayback(player, "browser_connected")
            return
        }

        if (!savedQueueChecker.hasSavedQueue()) {
            Log.i(TAG, "onBrowserConnected() cancelling: no saved queue in DB")
            cancel()
            return
        }

        Log.i(TAG, "onBrowserConnected() player empty with saved queue; attaching restore listener")
        attachRestoreListener(player)
    }

    private fun attachRestoreListener(player: Player) {
        detachListener()
        val listener = object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (armed) {
                    val itemCount = player.mediaItemCount
                    if (itemCount > 0) {
                        Log.i(TAG, "listener.onTimelineChanged(reason=$reason, count=$itemCount)")
                        triggerPlayback(player, "listener_timeline")
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (armed) {
                    val itemCount = player.mediaItemCount
                    if (itemCount > 0) {
                        Log.i(TAG, "listener.onMediaItemTransition(reason=$reason, count=$itemCount)")
                        triggerPlayback(player, "listener_transition")
                    }
                }
            }
        }
        attachedPlayer = player
        pendingListener = listener
        player.addListener(listener)
    }

    private fun triggerPlayback(player: Player, source: String) {
        val token = requestToken
        armed = false
        detachListener()
        requestToken = 0L
        if (useSharedCoordinator) {
            val consumed = if (token != 0L) {
                PendingStartCoordinator.tryConsume(token, isAutoPlayEnabled())
            } else {
                PendingStartCoordinator.tryConsumeDeferred(isAutoPlayEnabled())
            }
            if (!consumed) {
                Log.i(TAG, "triggerPlayback($source) skipped: startupRequestId=$token already consumed/cancelled/expired/disabled")
                return
            }
            Log.i(TAG, "triggerPlayback($source) starting playback (startupRequestId=$token)")
            invokeStartupPlayback(player)
            return
        }
        if (!isAutoPlayEnabled()) {
            Log.i(TAG, "triggerPlayback($source) skipped: setting disabled")
            return
        }
        Log.i(TAG, "triggerPlayback($source) starting playback (startupRequestId=$token)")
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
        private const val TAG = "AutoPlayOnStart"
        internal const val REQUEST_TTL_MS = 30_000L

        internal fun startPlayback(player: Player): Boolean {
            return when (val state = player.playbackState) {
                Player.STATE_ENDED -> {
                    Log.i(TAG, "startPlayback: STATE_ENDED -> seekToDefaultPosition() + play()")
                    player.seekToDefaultPosition()
                    player.play()
                    true
                }
                Player.STATE_IDLE -> {
                    Log.i(TAG, "startPlayback: STATE_IDLE -> prepare() + play()")
                    player.prepare()
                    player.play()
                    true
                }
                else -> {
                    if (!player.isPlaying && !player.playWhenReady) {
                        Log.i(TAG, "startPlayback: state=$state -> play()")
                        player.play()
                        true
                    } else {
                        Log.i(TAG, "startPlayback: state=$state already active; skipping play()")
                        false
                    }
                }
            }
        }

        private fun invokeStartupPlayback(player: Player) {
            // Arm tracking before invoking play() so synchronous state callbacks cannot clear
            // tracking before it is set; if startPlayback skips play() (already active), clear it.
            PendingStartCoordinator.recordStartupPlaybackAttempt(true)
            val started = startPlayback(player)
            if (!started) {
                PendingStartCoordinator.clearStartupPlaybackAttempt()
            }
        }

        /**
         * Called by [BaseMediaService.restorePlayerFromQueue] when an asynchronous queue restore
         * begins. If [previousGeneration] is non-zero (e.g. a logical restart after server address
         * changed mid-mapping), transfers ownership of any active request bound to
         * [previousGeneration] onto the new generation.
         */
        @JvmStatic
        @JvmOverloads
        fun onServiceQueueRestoreStarted(previousGeneration: Long = 0L): Long =
            PendingStartCoordinator.onServiceQueueRestoreStarted(previousGeneration)

        /**
         * Called by [BaseMediaService.restorePlayerFromQueue] on the main thread right after
         * items have been loaded and `player.prepare()` called. If a cold-start auto-play or
         * explicit media-key restore request is pending, consumes it once and starts playback on
         * [player] (or defers it on API 31+ if backgrounded).
         */
        @JvmStatic
        @JvmOverloads
        fun consumeOnServiceQueueRestored(
            player: Player,
            isAutoPlayEnabled: () -> Boolean = { PendingStartCoordinator.autoPlayEnabledProvider() }
        ): Boolean {
            val count = player.mediaItemCount
            if (count <= 0) {
                Log.i(TAG, "consumeOnServiceQueueRestored() ignored: mediaItemCount=$count")
                return false
            }
            return when (PendingStartCoordinator.tryConsumeOrDeferOnServiceRestore(isAutoPlayEnabled())) {
                PendingStartCoordinator.ConsumeOutcome.PLAY_NOW -> {
                    Log.i(TAG, "consumeOnServiceQueueRestored() consuming startup request on service player (count=$count)")
                    invokeStartupPlayback(player)
                    true
                }
                PendingStartCoordinator.ConsumeOutcome.DEFERRED -> {
                    Log.i(TAG, "consumeOnServiceQueueRestored() deferring playback until activity returns to foreground (count=$count)")
                    false
                }
                PendingStartCoordinator.ConsumeOutcome.NONE -> {
                    Log.d(TAG, "consumeOnServiceQueueRestored() no pending startup request")
                    false
                }
            }
        }

        /**
         * Called when a foreground-delivered Play/Play-Pause media key arrives while the service is
         * still asynchronously restoring the saved queue. Arms a one-shot explicit-user request
         * (independent of `auto_play_on_start` preference) bound to the active restore generation.
         */
        @JvmStatic
        fun requestPlayAfterRestore(): Boolean {
            return PendingStartCoordinator.requestPlayAfterRestore()
        }

        /**
         * Called when playback reaches `isPlaying=true`. Note that on API 31+, Media3 posts
         * `onForegroundServiceStartNotAllowedException` asynchronously right after playback begins
         * (typically within ~0.1-1.5s), so we do not drop FGS-rejection tracking while inside
         * `STARTUP_FGS_REJECTION_WINDOW_MS`; tracking expires automatically once the window passes.
         */
        @JvmStatic
        fun onPlaybackConfirmedPlaying() {
            PendingStartCoordinator.onPlaybackConfirmedPlaying()
        }

        /**
         * Cancels any pending or deferred startup playback request on an explicit user pause.
         * Ignores the synthetic pause callback produced while [onForegroundServiceStartNotAllowed]
         * pauses an unprotected startup playback attempt.
         */
        @JvmStatic
        fun onUserPauseRequested(reason: String) {
            if (PendingStartCoordinator.isHandlingRecoveryPause()) {
                Log.d(TAG, "onUserPauseRequested($reason) ignored: recovery pause in progress")
                return
            }
            cancelPendingOrDeferred(reason)
        }

        @JvmStatic
        fun cancelPendingOrDeferred(reason: String) {
            Log.i(TAG, "cancelPendingOrDeferred(reason=$reason)")
            PendingStartCoordinator.cancelAny()
        }

        /**
         * Returns `true` if a cold-start or deferred auto-play request is currently active.
         */
        @JvmStatic
        fun hasPendingOrDeferredRequest(): Boolean = PendingStartCoordinator.hasPendingOrDeferred()

        /**
         * Safety net for Media3's `MediaSessionService.Listener.onForegroundServiceStartNotAllowedException`:
         * if a just-consumed startup playback attempt on [player] failed foreground-service
         * promotion due to a lifecycle race, pauses the unprotected player (without self-cancelling
         * via `onPlayWhenReadyChanged`) and parks a deferred request preserving its origin.
         */
        @JvmStatic
        fun onForegroundServiceStartNotAllowed(player: Player): Boolean {
            if (!PendingStartCoordinator.deferAfterRejectedStartupPlayback()) {
                return false
            }
            Log.w(TAG, "onForegroundServiceStartNotAllowed() pausing unprotected startup playback and deferring until foreground return")
            PendingStartCoordinator.beginRecoveryPause()
            try {
                if (player.playWhenReady || player.isPlaying) {
                    player.pause()
                }
            } finally {
                PendingStartCoordinator.endRecoveryPause()
            }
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
         */
        @JvmStatic
        @JvmOverloads
        fun onServiceQueueRestoreTerminal(
            reason: String,
            expectedToken: Long,
            restoreGeneration: Long = 0L
        ) {
            Log.i(TAG, "onServiceQueueRestoreTerminal(reason=$reason, expectedStartupRequestId=$expectedToken, restoreGen=$restoreGeneration)")
            PendingStartCoordinator.clearTerminal(reason, expectedToken, restoreGeneration)
        }

        @VisibleForTesting
        internal fun resetCoordinatorForTest() {
            PendingStartCoordinator.resetForTest()
        }

        @VisibleForTesting
        internal fun setClockForTest(clock: () -> Long) {
            PendingStartCoordinator.clock = clock
        }

        @VisibleForTesting
        internal fun setSdkIntProviderForTest(provider: () -> Int) {
            PendingStartCoordinator.sdkIntProvider = provider
        }

        @VisibleForTesting
        internal fun setAutoPlayEnabledProviderForTest(provider: () -> Boolean) {
            PendingStartCoordinator.autoPlayEnabledProvider = provider
        }
    }
    /**
     * Process-scoped, main-thread serialized coordinator for the single in-flight cold-start
     * auto-play request. Never retains an Activity.
     */
    @OptIn(UnstableApi::class)
    internal object PendingStartCoordinator {
        enum class ConsumeOutcome {
            PLAY_NOW,
            DEFERRED,
            NONE,
        }
        private const val STARTUP_FGS_REJECTION_WINDOW_MS = 5_000L

        private var nextToken = 1L
        private var activeToken = 0L
        private var activeIsAutomatic = true
        private var activeRestoreGeneration = 0L
        private var armedAtMs = 0L

        private var deferredForForeground = false
        private var deferredIsAutomatic = true
        private var deferredRestoreGeneration = 0L

        private var currentRestoreGeneration = 0L
        private var startedActivityCount = 0

        // Tracks a just-started startup play() attempt (whether triggered via MediaBrowser or
        // directly on the service ExoPlayer) until playback is confirmed playing or the window
        // expires, so Media3's asynchronous FGS rejection callback can pause and defer it cleanly.
        private var lastStartupAttemptAtMs = 0L
        private var lastStartupWasAutomatic = true
        private var recoveryPauseDepth = 0

        private var keepAliveBrowserFuture: ListenableFuture<MediaBrowser>? = null
        private var expiryRunnable: Runnable? = null
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        @Volatile
        internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

        @Volatile
        internal var sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }

        @Volatile
        internal var autoPlayEnabledProvider: () -> Boolean = { Preferences.isAutoPlayOnStartEnabled() }

        @Synchronized
        fun onActivityStart() {
            startedActivityCount++
        }

        @Synchronized
        fun onActivityStop() {
            if (startedActivityCount > 0) {
                startedActivityCount--
            }
        }

        @Synchronized
        fun onServiceQueueRestoreStarted(previousGeneration: Long = 0L): Long {
            currentRestoreGeneration++
            if (previousGeneration != 0L && activeToken != 0L && activeRestoreGeneration == previousGeneration) {
                activeRestoreGeneration = currentRestoreGeneration
            }
            if (deferredForForeground) {
                deferredRestoreGeneration = currentRestoreGeneration
            }
            return currentRestoreGeneration
        }

        @Synchronized
        fun arm(appContext: Context?): Long {
            releaseKeepAliveAndTimerLocked()
            clearLastStartupAttemptLocked()
            val token = nextToken++
            activeToken = token
            activeIsAutomatic = true
            activeRestoreGeneration = 0L
            armedAtMs = clock()
            deferredForForeground = false
            deferredRestoreGeneration = 0L
            if (appContext != null) {
                try {
                    keepAliveBrowserFuture = MediaBrowser.Builder(
                        appContext,
                        SessionToken(appContext, ComponentName(appContext, MediaService::class.java))
                    ).buildAsync()
                } catch (t: Throwable) {
                    // In unit tests or restricted contexts where MediaBrowser cannot bind, fall back cleanly.
                    Log.w(TAG, "PendingStartCoordinator.arm: keep-alive MediaBrowser.buildAsync failed: ${t.message}")
                    keepAliveBrowserFuture = null
                }
                scheduleExpiryLocked(token)
            }
            return token
        }

        @Synchronized
        fun requestPlayAfterRestore(): Boolean {
            if (activeToken != 0L && !isExpiredLocked()) {
                // Upgrade to explicit user intent, bind to the current restore generation, and
                // refresh lifetime + expiry timer so a key press late in restore cannot expire early.
                activeIsAutomatic = false
                activeRestoreGeneration = currentRestoreGeneration
                armedAtMs = clock()
                rescheduleExpiryLocked(activeToken)
                return true
            }
            releaseKeepAliveAndTimerLocked()
            clearLastStartupAttemptLocked()
            val token = nextToken++
            activeToken = token
            activeIsAutomatic = false
            activeRestoreGeneration = currentRestoreGeneration
            armedAtMs = clock()
            deferredForForeground = false
            deferredRestoreGeneration = 0L
            return true
        }

        @Synchronized
        fun hasDeferredRequest(): Boolean = deferredForForeground

        @Synchronized
        fun isDeferredRequestAutomatic(): Boolean = deferredIsAutomatic

        @Synchronized
        fun isActiveRequestAutomatic(token: Long): Boolean {
            return activeToken != 0L && activeToken == token && activeIsAutomatic
        }
        @Synchronized
        fun hasPendingOrDeferred(): Boolean {
            if (deferredForForeground) return true
            if (activeToken == 0L) return false
            if (isExpiredLocked()) {
                clearLocked()
                return false
            }
            return true
        }

        @Synchronized
        fun isPending(token: Long): Boolean {
            if (activeToken == 0L || activeToken != token) return false
            if (isExpiredLocked()) {
                Log.i(TAG, "PendingStartCoordinator: startupRequestId=$token expired after ${clock() - armedAtMs}ms")
                clearLocked()
                return false
            }
            return true
        }

        @Synchronized
        fun tryConsume(token: Long, autoPlayEnabled: Boolean): Boolean {
            if (!isPending(token)) return false
            if (activeIsAutomatic && !autoPlayEnabled) {
                clearLocked()
                return false
            }
            lastStartupWasAutomatic = activeIsAutomatic
            clearLocked()
            return true
        }

        @Synchronized
        fun tryConsumeDeferred(autoPlayEnabled: Boolean): Boolean {
            if (!deferredForForeground) return false
            if (deferredIsAutomatic && !autoPlayEnabled) {
                clearLocked()
                return false
            }
            lastStartupWasAutomatic = deferredIsAutomatic
            clearLocked()
            return true
        }

        @Synchronized
        fun tryConsumeOrDeferOnServiceRestore(autoPlayEnabled: Boolean): ConsumeOutcome {
            if (deferredForForeground) {
                if (deferredIsAutomatic && !autoPlayEnabled) {
                    clearLocked()
                    return ConsumeOutcome.NONE
                }
                if (canPromoteForegroundLocked()) {
                    lastStartupWasAutomatic = deferredIsAutomatic
                    clearLocked()
                    return ConsumeOutcome.PLAY_NOW
                }
                return ConsumeOutcome.DEFERRED
            }
            if (activeToken == 0L) return ConsumeOutcome.NONE
            if (isExpiredLocked()) {
                Log.i(TAG, "PendingStartCoordinator: activeStartupRequestId=$activeToken expired after ${clock() - armedAtMs}ms")
                clearLocked()
                return ConsumeOutcome.NONE
            }
            if (activeIsAutomatic && !autoPlayEnabled) {
                clearLocked()
                return ConsumeOutcome.NONE
            }
            if (canPromoteForegroundLocked()) {
                lastStartupWasAutomatic = activeIsAutomatic
                clearLocked()
                return ConsumeOutcome.PLAY_NOW
            }
            // On API 31+ while backgrounded, starting playback on an un-foregrounded MediaService
            // triggers ForegroundServiceStartNotAllowedException and causes Android to tear down
            // the service shortly after. Release the restore keep-alive binding now and park a
            // lightweight deferred request so playback starts cleanly when MainActivity returns.
            val wasAuto = activeIsAutomatic
            activeToken = 0L
            activeRestoreGeneration = 0L
            armedAtMs = 0L
            deferredForForeground = true
            deferredIsAutomatic = wasAuto
            deferredRestoreGeneration = 0L
            releaseKeepAliveAndTimerLocked()
            return ConsumeOutcome.DEFERRED
        }

        @Synchronized
        fun recordStartupPlaybackAttempt(started: Boolean) {
            if (started) {
                lastStartupAttemptAtMs = clock()
            } else {
                clearLastStartupAttemptLocked()
            }
        }

        @Synchronized
        fun clearStartupPlaybackAttempt() {
            clearLastStartupAttemptLocked()
        }

        @Synchronized
        fun onPlaybackConfirmedPlaying() {
            if (lastStartupAttemptAtMs != 0L && clock() - lastStartupAttemptAtMs > STARTUP_FGS_REJECTION_WINDOW_MS) {
                clearLastStartupAttemptLocked()
            }
        }

        @Synchronized
        fun deferAfterRejectedStartupPlayback(): Boolean {
            val now = clock()
            if (lastStartupAttemptAtMs == 0L || now - lastStartupAttemptAtMs > STARTUP_FGS_REJECTION_WINDOW_MS) {
                clearLastStartupAttemptLocked()
                return false
            }
            // Do not overwrite a newer armed request.
            if (activeToken != 0L && !isExpiredLocked()) {
                clearLastStartupAttemptLocked()
                return false
            }
            clearLastStartupAttemptLocked()
            activeToken = 0L
            activeRestoreGeneration = 0L
            armedAtMs = 0L
            deferredForForeground = true
            deferredIsAutomatic = lastStartupWasAutomatic
            deferredRestoreGeneration = 0L
            releaseKeepAliveAndTimerLocked()
            return true
        }
        @Synchronized
        fun beginRecoveryPause() {
            recoveryPauseDepth++
        }

        @Synchronized
        fun endRecoveryPause() {
            if (recoveryPauseDepth > 0) {
                recoveryPauseDepth--
            }
        }

        @Synchronized
        fun isHandlingRecoveryPause(): Boolean = recoveryPauseDepth > 0

        @Synchronized
        fun cancel(token: Long) {
            if (activeToken == token) {
                clearLastStartupAttemptLocked()
                clearLocked()
            }
        }

        @Synchronized
        fun currentToken(): Long = activeToken

        @Synchronized
        fun cancelAny() {
            clearLastStartupAttemptLocked()
            clearLocked()
        }

        @Synchronized
        fun clearTerminal(reason: String, expectedToken: Long, restoreGeneration: Long) {
            if (activeToken != 0L) {
                // If the active request is explicitly bound to a restore generation (e.g. upgraded
                // by a foreground Play key during restore), generation ownership takes precedence
                // over token matching so a stale callback from an earlier restore cannot clear it.
                if (activeRestoreGeneration != 0L) {
                    if (restoreGeneration != 0L && activeRestoreGeneration == restoreGeneration) {
                        clearLocked()
                    }
                    return
                }
                if (expectedToken != 0L && activeToken == expectedToken) {
                    clearLocked()
                    return
                }
            }
            if (deferredForForeground &&
                restoreGeneration != 0L &&
                deferredRestoreGeneration == restoreGeneration &&
                reason != "service destroyed"
            ) {
                clearLocked()
            }
        }

        @Synchronized
        fun resetForTest() {
            clearLastStartupAttemptLocked()
            recoveryPauseDepth = 0
            startedActivityCount = 0
            currentRestoreGeneration = 0L
            clearLocked()
            clock = { SystemClock.elapsedRealtime() }
            sdkIntProvider = { Build.VERSION.SDK_INT }
            autoPlayEnabledProvider = { true }
        }

        private fun canPromoteForegroundLocked(): Boolean {
            return sdkIntProvider() < Build.VERSION_CODES.S || startedActivityCount > 0
        }

        private fun isExpiredLocked(): Boolean {
            return clock() - armedAtMs > REQUEST_TTL_MS
        }

        private fun clearLastStartupAttemptLocked() {
            lastStartupAttemptAtMs = 0L
        }
        private fun clearLocked() {
            activeToken = 0L
            activeIsAutomatic = true
            activeRestoreGeneration = 0L
            armedAtMs = 0L
            deferredForForeground = false
            deferredIsAutomatic = true
            deferredRestoreGeneration = 0L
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

        private fun rescheduleExpiryLocked(token: Long) {
            val timer = expiryRunnable
            expiryRunnable = null
            if (timer != null) {
                try {
                    mainHandler.removeCallbacks(timer)
                } catch (_: Throwable) {
                    // Ignore in non-Android JVM tests.
                }
                scheduleExpiryLocked(token)
            }
        }

        private fun scheduleExpiryLocked(token: Long) {
            val runnable = Runnable {
                onExpiryTimer(token)
            }
            expiryRunnable = runnable
            try {
                mainHandler.postDelayed(runnable, REQUEST_TTL_MS)
            } catch (_: Throwable) {
                expiryRunnable = null
            }
        }

        @Synchronized
        private fun onExpiryTimer(token: Long) {
            if (activeToken == token) {
                Log.i(TAG, "PendingStartCoordinator: startupRequestId=$token expired via timer after ${clock() - armedAtMs}ms")
                clearLocked()
            }
        }
    }
}
