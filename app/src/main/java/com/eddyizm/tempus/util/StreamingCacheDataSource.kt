package com.eddyizm.tempus.util

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import com.eddyizm.tempus.subsonic.utils.CacheUtil
import java.io.IOException

@UnstableApi
class StreamingCacheDataSource internal constructor(
    private val cacheDataSource: CacheDataSource,
    private val isConnected: () -> Boolean = { CacheUtil.isConnected() },
    private val serverIdProvider: () -> String? = { Preferences.getServerId() },
    private val readOnlyFallbackFactory: (Cache) -> DataSource = { cache ->
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(null)
            .setCacheWriteDataSinkFactory(null)
            .setCacheKeyFactory { spec -> spec.key ?: spec.uri.toString() }
            .createDataSource()
    },
) : DataSource {
    private val TAG = "StreamingCacheDataSource"

    private var currentDataSpec: DataSpec? = null
    private var openedCacheKey: String? = null
    private var bytesRead: Long = 0L
    private var reachedEof: Boolean = false
    private var primaryOpened: Boolean = false

    // Pinned across subsequent range/seek opens on this DataSource instance when an alternate
    // complete cached variant is selected at position 0 (safe stream boundary).
    private var pinnedFallbackKey: String? = null
    private var pinnedFallbackIdentity: CachedVariantSelector.TrackIdentity? = null
    private var activeFallbackDataSource: DataSource? = null
    private val transferListeners = mutableListOf<TransferListener>()

    class Factory(private val cacheDatasourceFactory: CacheDataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            return StreamingCacheDataSource(cacheDatasourceFactory.createDataSource())
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val fallback = activeFallbackDataSource
        if (fallback != null) {
            return fallback.read(buffer, offset, length)
        }
        val read = cacheDataSource.read(buffer, offset, length)
        if (read == C.RESULT_END_OF_INPUT) {
            reachedEof = true
        } else if (read > 0) {
            bytesRead += read.toLong()
        }
        return read
    }

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners.add(transferListener)
        cacheDataSource.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        resetPerOpenState()

        val cache = cacheDataSource.cache
        val serverId = serverIdProvider()
        val identity = CachedVariantSelector.parseTrackIdentity(dataSpec.uri, serverId)
        val primaryKey = cacheDataSource.cacheKeyFactory.buildCacheKey(dataSpec)

        // If this DataSource already pinned an alternate complete variant for the same track,
        // keep serving subsequent range/seek opens from that same variant so byte offsets stay
        // consistent with the extractor's frame table.
        if (pinnedFallbackKey != null) {
            if (identity != null && identity == pinnedFallbackIdentity) {
                return openReadOnlyFallback(cache, dataSpec, pinnedFallbackKey!!)
            } else {
                clearPinnedFallback()
            }
        }

        // Only select a different cached variant at position 0 (safe stream boundary).
        // Always consume any one-shot prefer-alternate hint at position 0 so it cannot linger
        // after an offline open where !isConnected() would otherwise short-circuit consumption.
        val preferAlternateHint = if (dataSpec.position == 0L && identity != null) {
            CachedVariantSelector.consumePreferAlternateVariant(identity)
        } else {
            false
        }
        val preferCompleteAlternate = dataSpec.position == 0L &&
            !CachedVariantSelector.isKeyComplete(cache, primaryKey) &&
            (!isConnected() || preferAlternateHint)
        if (preferCompleteAlternate) {
            val altKey = CachedVariantSelector.findCompleteVariantKey(cache, dataSpec.uri, serverId, primaryKey)
            if (altKey != null && altKey != primaryKey) {
                return pinAndOpenReadOnlyFallback(cache, dataSpec, identity, altKey)
            }
        }

        return try {
            val ret = cacheDataSource.open(dataSpec)
            currentDataSpec = dataSpec
            openedCacheKey = primaryKey
            bytesRead = dataSpec.position
            reachedEof = false
            primaryOpened = true
            ret
        } catch (primaryError: IOException) {
            // Media3 requires closing a DataSource even when open() throws so any acquired cache
            // hole span is released. Do NOT run normal EOF finalization/removal on a failed open.
            runCatching { cacheDataSource.close() }
            resetPerOpenState()

            if (dataSpec.position == 0L) {
                val altKey = CachedVariantSelector.findCompleteVariantKey(cache, dataSpec.uri, serverId, primaryKey)
                if (altKey != null && altKey != primaryKey) {
                    return try {
                        pinAndOpenReadOnlyFallback(cache, dataSpec, identity, altKey)
                    } catch (fallbackError: IOException) {
                        Log.w(TAG, "Read-only cached variant fallback failed for key=$altKey", fallbackError)
                        throw primaryError
                    }
                }
            }
            throw primaryError
        }
    }

    private fun pinAndOpenReadOnlyFallback(
        cache: Cache,
        dataSpec: DataSpec,
        identity: CachedVariantSelector.TrackIdentity?,
        altKey: String
    ): Long {
        val ret = openReadOnlyFallback(cache, dataSpec, altKey)
        pinnedFallbackKey = altKey
        pinnedFallbackIdentity = identity
        Log.d(TAG, "Serving complete cached variant $altKey (read-only fallback)")
        return ret
    }

    private fun openReadOnlyFallback(cache: Cache, dataSpec: DataSpec, altKey: String): Long {
        val fallback = readOnlyFallbackFactory(cache)
        transferListeners.forEach { fallback.addTransferListener(it) }
        val fallbackSpec = dataSpec.buildUpon().setKey(altKey).build()
        return try {
            val ret = fallback.open(fallbackSpec)
            activeFallbackDataSource = fallback
            ret
        } catch (e: IOException) {
            runCatching { fallback.close() }
            throw e
        }
    }

    override fun getUri(): Uri? {
        return activeFallbackDataSource?.uri ?: cacheDataSource.uri
    }

    override fun close() {
        val fallback = activeFallbackDataSource
        if (fallback != null) {
            activeFallbackDataSource = null
            try {
                fallback.close()
            } finally {
                resetPerOpenState()
            }
            return
        }

        val wasPrimaryOpened = primaryOpened
        val dataSpec = currentDataSpec
        val cacheKey = openedCacheKey
        val wasReachedEof = reachedEof
        val totalBytesRead = bytesRead
        try {
            cacheDataSource.close()
        } finally {
            resetPerOpenState()
        }

        if (wasPrimaryOpened && dataSpec != null && cacheKey != null) {
            val streamId = try {
                dataSpec.uri.getQueryParameter("id") ?: "unknown"
            } catch (_: UnsupportedOperationException) {
                "unknown"
            }
            var contentLength = ContentMetadata.getContentLength(cacheDataSource.cache.getContentMetadata(cacheKey))

            // If the stream reached EOF from position 0, we now know the full total length
            // even if the server did not supply Content-Length (chunked transcoding).
            if (contentLength == C.LENGTH_UNSET.toLong() &&
                dataSpec.length == C.LENGTH_UNSET.toLong() &&
                wasReachedEof &&
                dataSpec.position == 0L &&
                totalBytesRead > 0L
            ) {
                try {
                    val mutations = ContentMetadataMutations()
                    ContentMetadataMutations.setContentLength(mutations, totalBytesRead)
                    cacheDataSource.cache.applyContentMetadataMutations(cacheKey, mutations)
                    contentLength = totalBytesRead
                    Log.d(TAG, "Finalized unknown-length stream $streamId with $totalBytesRead bytes")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to finalize unknown-length stream", e)
                }
            }

            if (contentLength == C.LENGTH_UNSET.toLong()) {
                Log.d(TAG, "Removing partial stream cache for $streamId")
                cacheDataSource.cache.removeResource(cacheKey)
            } else {
                Log.d(TAG, "Stream $streamId has known content length ($contentLength bytes)")
            }
        }
    }

    private fun resetPerOpenState() {
        currentDataSpec = null
        openedCacheKey = null
        bytesRead = 0L
        reachedEof = false
        primaryOpened = false
    }

    private fun clearPinnedFallback() {
        pinnedFallbackKey = null
        pinnedFallbackIdentity = null
    }
}