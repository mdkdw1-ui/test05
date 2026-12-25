package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheCleanupRulesTest {

    @Test
    fun formatBytesCoversAllUnits() {
        assertEquals("0 B", CacheCleanupRules.formatBytes(0L))
        assertEquals("512 B", CacheCleanupRules.formatBytes(512L))
        assertEquals("1 KB", CacheCleanupRules.formatBytes(1024L))
        assertEquals("2 KB", CacheCleanupRules.formatBytes(2048L))
        assertEquals("1.5 MB", CacheCleanupRules.formatBytes(1_572_864L))
        assertEquals("1.00 GB", CacheCleanupRules.formatBytes(1_073_741_824L))
        assertEquals("0 B", CacheCleanupRules.formatBytes(-10L))
    }

    @Test
    fun orphanProgressIdsReturnsOnlyUnknownIdsSorted() {
        val known = listOf("aaaaaaaaaaa", "bbbbbbbbbbb")
        val progress = listOf("ccccccccccc", "aaaaaaaaaaa", "ddddddddddd", "ccccccccccc")
        assertEquals(listOf("ccccccccccc", "ddddddddddd"), CacheCleanupRules.orphanProgressIds(progress, known))
    }

    @Test
    fun orphanProgressIdsEmptyWhenAllKnownOrEmpty() {
        assertTrue(CacheCleanupRules.orphanProgressIds(emptyList(), listOf("aaaaaaaaaaa")).isEmpty())
        assertTrue(CacheCleanupRules.orphanProgressIds(listOf("aaaaaaaaaaa"), listOf("aaaaaaaaaaa")).isEmpty())
        assertEquals(listOf("ccccccccccc"), CacheCleanupRules.orphanProgressIds(listOf(" ccccccccccc ", ""), emptyList()))
    }

    @Test
    fun summaryLinesAlwaysHaveFourLinesWithSizes() {
        val stats = CacheStats(
            thumbDiskFiles = 12,
            thumbDiskBytes = 1_572_864L,
            memoryThumbEntries = 5,
            memoryThumbKb = 2048L,
            prefetchEntries = 3,
            progressEntries = 7,
            debugLogEntries = 40
        )
        val lines = CacheCleanupRules.summaryLines(stats)
        assertEquals(4, lines.size)
        assertTrue(lines[0].contains("파일 12개"))
        assertTrue(lines[0].contains("1.5 MB"))
        assertTrue(lines[0].contains("5개"))
        assertTrue(lines[1].contains("3개"))
        assertTrue(lines[2].contains("7개"))
        assertTrue(lines[3].contains("40줄"))
    }

    @Test
    fun compactSummaryFitsOneLine() {
        val s = CacheCleanupRules.compactSummary(CacheStats(thumbDiskFiles = 3, thumbDiskBytes = 1024L, prefetchEntries = 1, progressEntries = 2))
        assertEquals("썸네일 3개 · 1 KB · 스트림 1개 · 재생기록 2개", s)
    }

    @Test
    fun cleanupLabelPrefersOrphanCount() {
        assertEquals("목록에 없는 재생기록 4개 지우기", CacheCleanupRules.cleanupLabel(4, 10))
        assertEquals("썸네일 캐시 10개 비우기", CacheCleanupRules.cleanupLabel(0, 10))
    }
}
