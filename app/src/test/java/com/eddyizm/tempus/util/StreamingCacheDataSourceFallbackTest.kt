package com.eddyizm.tempus.util

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.ContentMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.IOException

@UnstableApi
class StreamingCacheDataSourceFallbackTest {

    private fun mockUri(id: String = "track-1"): Uri {
        val uri = mock<Uri>()
        whenever(uri.scheme).thenReturn("https")
        whenever(uri.getQueryParameter("id")).thenReturn(id)
        whenever(uri.getQueryParameter("timeOffset")).thenReturn(null)
        return uri
    }

    private fun mockMetadata(contentLength: Long): ContentMetadata {
        val meta = mock<ContentMetadata>()
        whenever(meta.get(ContentMetadata.KEY_CONTENT_LENGTH, C.LENGTH_UNSET.toLong())).thenReturn(contentLength)
        return meta
    }

    private fun setupPrimaryAndCache(
        primaryKey: String,
        altKey: String?,
        primaryComplete: Boolean = false,
        altComplete: Boolean = true,
    ): Pair<CacheDataSource, Cache> {
        val cache = mock<Cache>()
        val keys = buildSet {
            add(primaryKey)
            if (altKey != null) add(altKey)
        }
        val primaryMeta = mockMetadata(if (primaryComplete) 1000L else C.LENGTH_UNSET.toLong())
        val altMeta = if (altKey != null) mockMetadata(500L) else null
        whenever(cache.keys).thenReturn(keys)
        whenever(cache.getContentMetadata(primaryKey)).thenReturn(primaryMeta)
        whenever(cache.isCached(primaryKey, 0L, 1000L)).thenReturn(primaryComplete)
        if (altKey != null && altMeta != null) {
            whenever(cache.getContentMetadata(altKey)).thenReturn(altMeta)
            whenever(cache.isCached(altKey, 0L, 500L)).thenReturn(altComplete)
        }

        val primary = mock<CacheDataSource>()
        whenever(primary.cache).thenReturn(cache)
        whenever(primary.cacheKeyFactory).thenReturn(CacheKeyFactory { primaryKey })
        return primary to cache
    }

    @Test
    fun offlineAtPositionZero_usesReadOnlyAlternateAndKeepsPinnedAcrossSeekEvenAfterOnline() {
        val primaryKey = "srv|track-1|0|raw|"
        val altKey = "srv|track-1|128|mp3|"
        val (primary, _) = setupPrimaryAndCache(primaryKey, altKey)
        var connected = false
        val fallbackSources = mutableListOf<DataSource>()
        val openedSpecs = mutableListOf<DataSpec>()

        val ds = StreamingCacheDataSource(
            cacheDataSource = primary,
            isConnected = { connected },
            serverIdProvider = { "srv" },
            readOnlyFallbackFactory = {
                val fb = mock<DataSource>()
                whenever(fb.open(any())).thenAnswer { inv ->
                    openedSpecs.add(inv.getArgument(0))
                    500L
                }
                fallbackSources.add(fb)
                fb
            }
        )

        val uri = mockUri("track-1")
        // Initial offline open at position 0 selects complete alternate variant.
        assertEquals(500L, ds.open(DataSpec.Builder().setUri(uri).setPosition(0L).build()))
        verify(primary, never()).open(any())
        assertEquals(altKey, openedSpecs[0].key)
        ds.close()
        verify(fallbackSources[0], times(1)).close()
        verify(primary, never()).close()

        // Network returns, then extractor seeks to nonzero byte offset on same track:
        // must stay pinned to the same alternate variant so byte offsets remain consistent.
        connected = true
        assertEquals(500L, ds.open(DataSpec.Builder().setUri(uri).setPosition(200L).build()))
        verify(primary, never()).open(any())
        assertEquals(altKey, openedSpecs[1].key)
        assertEquals(200L, openedSpecs[1].position)
        ds.close()
    }

    @Test
    fun nonzeroPositionWithoutPinnedFallback_neverSwitchesToDifferentVariant() {
        val primaryKey = "srv|track-1|0|raw|"
        val altKey = "srv|track-1|128|mp3|"
        val (primary, _) = setupPrimaryAndCache(primaryKey, altKey)
        whenever(primary.open(any())).thenThrow(IOException("network failed"))
        val fallbackFactory = mock<(Cache) -> DataSource>()

        val ds = StreamingCacheDataSource(
            cacheDataSource = primary,
            isConnected = { false },
            serverIdProvider = { "srv" },
            readOnlyFallbackFactory = fallbackFactory,
        )

        val uri = mockUri("track-1")
        try {
            ds.open(DataSpec.Builder().setUri(uri).setPosition(4096L).build())
            fail("Expected IOException")
        } catch (_: IOException) {
            // Expected
        }
        // Primary must be closed even on failed open, and no alternate variant may be opened at nonzero offset.
        verify(primary, times(1)).close()
        verify(fallbackFactory, never()).invoke(any())
    }

    @Test
    fun onlinePrimaryOpenThrows_closesPrimaryBeforeOpeningReadOnlyAlternate() {
        val primaryKey = "srv|track-1|320|mp3|"
        val altKey = "srv|track-1|128|mp3|"
        val (primary, cache) = setupPrimaryAndCache(primaryKey, altKey)
        whenever(primary.open(any())).thenThrow(IOException("timeout"))
        val fallback = mock<DataSource>()
        whenever(fallback.open(any())).thenReturn(500L)

        val ds = StreamingCacheDataSource(
            cacheDataSource = primary,
            isConnected = { true },
            serverIdProvider = { "srv" },
            readOnlyFallbackFactory = { fallback },
        )

        val len = ds.open(DataSpec.Builder().setUri(mockUri("track-1")).setPosition(0L).build())
        assertEquals(500L, len)

        // Primary must be closed after throwing so cache hole spans are released, without removeResource.
        verify(primary, times(1)).close()
        verify(cache, never()).removeResource(any())

        val specCaptor = argumentCaptor<DataSpec>()
        verify(fallback, times(1)).open(specCaptor.capture())
        assertEquals(altKey, specCaptor.firstValue.key)

        ds.close()
        verify(fallback, times(1)).close()
        // Primary was not opened for this session so close() must not close it again or touch cache.
        verify(primary, times(1)).close()
    }

    @Test
    fun closeUsesPinnedPrimaryKeyEvenIfKeyFactoryChangesBetweenOpenAndClose() {
        val cache = mock<Cache>()
        val keyAtOpen = "srv|track-1|128|mp3|"
        val keyAtClose = "srv|track-1|0|raw|"
        var currentKey = keyAtOpen
        val unsetMeta = mockMetadata(C.LENGTH_UNSET.toLong())
        whenever(cache.getContentMetadata(keyAtOpen)).thenReturn(unsetMeta)

        val primary = mock<CacheDataSource>()
        whenever(primary.cache).thenReturn(cache)
        whenever(primary.cacheKeyFactory).thenReturn(CacheKeyFactory { currentKey })
        whenever(primary.open(any())).thenReturn(C.LENGTH_UNSET.toLong())

        val ds = StreamingCacheDataSource(
            cacheDataSource = primary,
            isConnected = { true },
            serverIdProvider = { "srv" },
        )

        ds.open(DataSpec.Builder().setUri(mockUri("track-1")).setPosition(0L).build())
        currentKey = keyAtClose
        ds.close()

        verify(cache, times(1)).removeResource(keyAtOpen)
        verify(cache, never()).removeResource(keyAtClose)
    }

    @Test
    fun unknownLengthPrimaryStreamReachedEof_finalizesLengthAndDoesNotRemoveResource() {
        val cache = mock<Cache>()
        val key = "srv|track-1|128|mp3|"
        val unsetMeta = mockMetadata(C.LENGTH_UNSET.toLong())
        whenever(cache.getContentMetadata(key)).thenReturn(unsetMeta)

        val primary = mock<CacheDataSource>()
        whenever(primary.cache).thenReturn(cache)
        whenever(primary.cacheKeyFactory).thenReturn(CacheKeyFactory { key })
        whenever(primary.open(any())).thenReturn(C.LENGTH_UNSET.toLong())
        var reads = 0
        whenever(primary.read(any(), any(), any())).thenAnswer {
            if (reads++ == 0) 256 else C.RESULT_END_OF_INPUT
        }

        val ds = StreamingCacheDataSource(
            cacheDataSource = primary,
            isConnected = { true },
            serverIdProvider = { "srv" },
        )

        val buf = ByteArray(512)
        ds.open(DataSpec.Builder().setUri(mockUri("track-1")).setPosition(0L).build())
        assertEquals(256, ds.read(buf, 0, buf.size))
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(buf, 0, buf.size))
        ds.close()

        verify(cache, times(1)).applyContentMetadataMutations(org.mockito.kotlin.eq(key), any())
        verify(cache, never()).removeResource(key)
    }

    @Test
    fun onlineWithPreferAlternateRequested_selectsCompleteAlternateAtPositionZeroEvenIfPrimaryPartial() {
        CachedVariantSelector.clearPreferAlternateVariants()
        val primaryKey = "srv|track-1|320|mp3|"
        val altKey = "srv|track-1|128|mp3|"
        val (primary, _) = setupPrimaryAndCache(primaryKey, altKey, primaryComplete = false, altComplete = true)
        val fallback = mock<DataSource>()
        whenever(fallback.open(any())).thenReturn(500L)

        val identity = CachedVariantSelector.TrackIdentity("srv", "track-1")
        CachedVariantSelector.requestPreferAlternateVariant(identity)
        val ds = StreamingCacheDataSource(
            cacheDataSource = primary,
            isConnected = { true },
            serverIdProvider = { "srv" },
            readOnlyFallbackFactory = { fallback },
        )

        assertEquals(500L, ds.open(DataSpec.Builder().setUri(mockUri("track-1")).setPosition(0L).build()))
        verify(primary, never()).open(any())
        val specCaptor = argumentCaptor<DataSpec>()
        verify(fallback, times(1)).open(specCaptor.capture())
        assertEquals(altKey, specCaptor.firstValue.key)
        ds.close()
        // One-shot hint must have been consumed.
        assertEquals(false, CachedVariantSelector.consumePreferAlternateVariant(identity))
    }
}
