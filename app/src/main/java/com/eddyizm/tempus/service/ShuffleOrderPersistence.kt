package com.eddyizm.tempus.service

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline

/**
 * Serialization, validation, and extraction of ExoPlayer's shuffle permutation so a
 * shuffled queue keeps the same play order across service/app restarts.
 */
object ShuffleOrderPersistence {

    @JvmStatic
    fun serialize(order: IntArray): String = order.joinToString(",")

    /**
     * Parses a serialized shuffle permutation and verifies that it is an exact permutation
     * of `0 until itemCount` (same length, all indices in bounds, no duplicates).
     * Returns null if missing, malformed, or mismatched to the current queue size.
     */
    @JvmStatic
    fun parseAndValidate(raw: String?, itemCount: Int): IntArray? {
        if (raw.isNullOrBlank() || itemCount <= 0) return null
        val parts = raw.split(',')
        if (parts.size != itemCount) return null

        val result = IntArray(itemCount)
        val seen = BooleanArray(itemCount)
        for (i in parts.indices) {
            val idx = parts[i].trim().toIntOrNull() ?: return null
            if (idx !in 0 until itemCount || seen[idx]) return null
            seen[idx] = true
            result[i] = idx
        }
        return result
    }

    /**
     * Extracts the current shuffle traversal order from a non-empty [Timeline].
     * Returns null if the timeline is empty or does not yield a full permutation.
     */
    @JvmStatic
    fun extractOrder(timeline: Timeline): IntArray? {
        val count = timeline.windowCount
        if (count <= 0) return null
        val order = IntArray(count)
        val seen = BooleanArray(count)
        var pos = 0
        var w = timeline.getFirstWindowIndex(true)
        while (w != C.INDEX_UNSET && pos < count) {
            if (w !in 0 until count || seen[w]) return null
            seen[w] = true
            order[pos++] = w
            w = timeline.getNextWindowIndex(w, Player.REPEAT_MODE_OFF, true)
        }
        return if (pos == count) order else null
    }
}
