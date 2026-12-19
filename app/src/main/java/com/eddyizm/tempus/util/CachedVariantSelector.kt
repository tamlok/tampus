package com.eddyizm.tempus.util

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata

/**
 * Shared policy for locating complete cached audio variants in the Media3 streaming cache.
 *
 * Used by both [StreamingCacheDataSource] (read-only offline/fallback playback) and
 * [com.eddyizm.tempus.service.NetworkErrorPlaybackRecovery] (skip-to-cached recovery) so both
 * agree on which tracks are genuinely playable without network access.
 *
 * Keys follow [StreamingCacheKeyFactory] format: `"$server|$id|$bitrate|$format|$timeOffset"`.
 * Only variants with an empty `timeOffset` segment and a known, completely cached content length
 * are eligible.
 */
@UnstableApi
object CachedVariantSelector {
    private val preferAlternateIdentities: MutableSet<TrackIdentity> =
        java.util.Collections.synchronizedSet(HashSet())

    /**
     * Marks [identity] so the next fresh stream open at position 0 prefers any complete cached
     * alternate variant over a partially cached primary variant (e.g., when a partial primary
     * failed mid-stream during a server outage while Android still reports connectivity, or when
     * Option A skips to a cached track).
     */
    fun requestPreferAlternateVariant(identity: TrackIdentity) {
        preferAlternateIdentities.add(identity)
    }

    fun consumePreferAlternateVariant(identity: TrackIdentity): Boolean {
        return preferAlternateIdentities.remove(identity)
    }

    fun clearPreferAlternateVariants() {
        preferAlternateIdentities.clear()
    }


    data class TrackIdentity(val serverId: String, val trackId: String)

    fun parseTrackIdentity(uri: Uri?, serverId: String?): TrackIdentity? {
        if (uri == null) return null
        val scheme = uri.scheme
        if (scheme != "http" && scheme != "https") return null
        val id = try {
            uri.getQueryParameter("id")
        } catch (_: UnsupportedOperationException) {
            null
        }
        if (id.isNullOrEmpty()) return null
        val timeOffset = try {
            uri.getQueryParameter("timeOffset").orEmpty()
        } catch (_: UnsupportedOperationException) {
            ""
        }
        if (timeOffset.isNotEmpty()) return null
        return TrackIdentity(serverId.orEmpty(), id)
    }

    fun isKeyComplete(cache: Cache, key: String): Boolean {
        val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        return contentLength != C.LENGTH_UNSET.toLong() &&
            contentLength > 0L &&
            cache.isCached(key, 0L, contentLength)
    }

    /**
     * Returns [primaryKey] if it is complete in [cache]; otherwise returns the first complete
     * non-timeOffset variant key for the same `(serverId, trackId)` in [cache], or `null`.
     */
    fun findCompleteVariantKey(
        cache: Cache,
        uri: Uri?,
        serverId: String?,
        primaryKey: String
    ): String? {
        if (isKeyComplete(cache, primaryKey)) return primaryKey
        val identity = parseTrackIdentity(uri, serverId) ?: return null
        val prefix = "${identity.serverId}|${identity.trackId}|"
        for (key in cache.keys) {
            if (!key.startsWith(prefix)) continue
            if (!hasEmptyTimeOffset(key)) continue
            if (isKeyComplete(cache, key)) return key
        }
        return null
    }

    /**
     * Single O(K) pass over [cache] keys returning all track IDs that have at least one complete
     * non-timeOffset cached variant for [serverId].
     */
    fun indexCompleteTrackIds(cache: Cache, serverId: String?): Set<String> {
        val server = serverId.orEmpty()
        val serverPrefix = "$server|"
        val result = HashSet<String>()
        for (key in cache.keys) {
            if (!key.startsWith(serverPrefix)) continue
            val trackId = extractTrackIdIfEmptyTimeOffset(key, server) ?: continue
            if (result.contains(trackId)) continue
            if (isKeyComplete(cache, key)) {
                result.add(trackId)
            }
        }
        return result
    }

    private fun hasEmptyTimeOffset(key: String): Boolean {
        val parts = key.split('|')
        return parts.size == 5 && parts[4].isEmpty()
    }

    private fun extractTrackIdIfEmptyTimeOffset(key: String, expectedServer: String): String? {
        val parts = key.split('|')
        if (parts.size != 5) return null
        if (parts[0] != expectedServer) return null
        if (parts[1].isEmpty()) return null
        if (parts[4].isNotEmpty()) return null
        return parts[1]
    }
}
