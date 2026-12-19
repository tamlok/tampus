package com.eddyizm.tempus.util

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@UnstableApi
class CachedVariantSelectorTest {

    private fun mockUri(
        scheme: String = "https",
        id: String? = "track-1",
        timeOffset: String? = null,
    ): Uri {
        val uri = mock<Uri>()
        whenever(uri.scheme).thenReturn(scheme)
        whenever(uri.getQueryParameter("id")).thenReturn(id)
        whenever(uri.getQueryParameter("timeOffset")).thenReturn(timeOffset)
        return uri
    }

    private fun mockMetadata(contentLength: Long): ContentMetadata {
        val meta = mock<ContentMetadata>()
        whenever(meta.get(ContentMetadata.KEY_CONTENT_LENGTH, C.LENGTH_UNSET.toLong())).thenReturn(contentLength)
        return meta
    }

    @Test
    fun findCompleteVariantKey_prefersPrimaryWhenComplete() {
        val cache = mock<Cache>()
        val primary = "srv|track-1|0|raw|"
        val alt = "srv|track-1|128|mp3|"
        val meta1000 = mockMetadata(1000L)
        whenever(cache.keys).thenReturn(setOf(primary, alt))
        whenever(cache.getContentMetadata(primary)).thenReturn(meta1000)
        whenever(cache.isCached(primary, 0L, 1000L)).thenReturn(true)

        val selected = CachedVariantSelector.findCompleteVariantKey(cache, mockUri(), "srv", primary)
        assertEquals(primary, selected)
    }

    @Test
    fun findCompleteVariantKey_fallsBackToCompleteAlternateVariantWhenPrimaryPartialOrMissing() {
        val cache = mock<Cache>()
        val primary = "srv|track-1|0|raw|"
        val alt = "srv|track-1|128|mp3|"
        val meta1000 = mockMetadata(1000L)
        val meta500 = mockMetadata(500L)
        whenever(cache.keys).thenReturn(setOf(primary, alt))
        whenever(cache.getContentMetadata(primary)).thenReturn(meta1000)
        whenever(cache.isCached(primary, 0L, 1000L)).thenReturn(false)
        whenever(cache.getContentMetadata(alt)).thenReturn(meta500)
        whenever(cache.isCached(alt, 0L, 500L)).thenReturn(true)

        val selected = CachedVariantSelector.findCompleteVariantKey(cache, mockUri(), "srv", primary)
        assertEquals(alt, selected)
    }

    @Test
    fun findCompleteVariantKey_ignoresOtherServersAndTimeOffsetEntriesAndIncompleteEntries() {
        val cache = mock<Cache>()
        val primary = "srv1|track-1|0|raw|"
        val otherServer = "srv2|track-1|128|mp3|"
        val timeOffsetKey = "srv1|track-1|128|mp3|30"
        val partialKey = "srv1|track-1|192|mp3|"
        val unsetMeta = mockMetadata(C.LENGTH_UNSET.toLong())
        val meta500 = mockMetadata(500L)
        whenever(cache.keys).thenReturn(setOf(otherServer, timeOffsetKey, partialKey))
        whenever(cache.getContentMetadata(primary)).thenReturn(unsetMeta)
        whenever(cache.getContentMetadata(otherServer)).thenReturn(meta500)
        whenever(cache.isCached(otherServer, 0L, 500L)).thenReturn(true)
        whenever(cache.getContentMetadata(timeOffsetKey)).thenReturn(meta500)
        whenever(cache.isCached(timeOffsetKey, 0L, 500L)).thenReturn(true)
        whenever(cache.getContentMetadata(partialKey)).thenReturn(meta500)
        whenever(cache.isCached(partialKey, 0L, 500L)).thenReturn(false)

        val selected = CachedVariantSelector.findCompleteVariantKey(cache, mockUri(), "srv1", primary)
        assertNull(selected)
    }

    @Test
    fun findCompleteVariantKey_returnsNullForTimeOffsetRequest() {
        val cache = mock<Cache>()
        val primary = "srv1|track-1|128|mp3|45"
        val alt = "srv1|track-1|128|mp3|"
        val unsetMeta = mockMetadata(C.LENGTH_UNSET.toLong())
        val meta500 = mockMetadata(500L)
        whenever(cache.keys).thenReturn(setOf(alt))
        whenever(cache.getContentMetadata(primary)).thenReturn(unsetMeta)
        whenever(cache.getContentMetadata(alt)).thenReturn(meta500)
        whenever(cache.isCached(alt, 0L, 500L)).thenReturn(true)

        val selected = CachedVariantSelector.findCompleteVariantKey(cache, mockUri(timeOffset = "45"), "srv1", primary)
        assertNull(selected)
    }

    @Test
    fun indexCompleteTrackIds_indexesOnlyCompleteNonTimeOffsetTracksForServer() {
        val cache = mock<Cache>()
        val k1 = "srv1|t1|128|mp3|"
        val k2 = "srv1|t2|128|mp3|"
        val k3 = "srv1|t3|128|mp3|15"
        val k4 = "srv2|t4|128|mp3|"
        val meta100 = mockMetadata(100L)
        whenever(cache.keys).thenReturn(setOf(k1, k2, k3, k4))
        whenever(cache.getContentMetadata(k1)).thenReturn(meta100)
        whenever(cache.isCached(k1, 0L, 100L)).thenReturn(true)
        whenever(cache.getContentMetadata(k2)).thenReturn(meta100)
        whenever(cache.isCached(k2, 0L, 100L)).thenReturn(false)
        whenever(cache.getContentMetadata(k3)).thenReturn(meta100)
        whenever(cache.isCached(k3, 0L, 100L)).thenReturn(true)
        whenever(cache.getContentMetadata(k4)).thenReturn(meta100)
        whenever(cache.isCached(k4, 0L, 100L)).thenReturn(true)

        val indexed = CachedVariantSelector.indexCompleteTrackIds(cache, "srv1")
        assertTrue(indexed.contains("t1"))
        assertFalse(indexed.contains("t2"))
        assertFalse(indexed.contains("t3"))
        assertFalse(indexed.contains("t4"))
    }
}
