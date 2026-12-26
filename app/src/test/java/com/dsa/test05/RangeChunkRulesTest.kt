package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.43 재생경로 청킹·프로브·phoneStable 규칙 상수 검증(순수 상수). */
class RangeChunkRulesTest {

    @Test
    fun chunkSizesMatchSpec() {
        // pos=0 공통 256KB
        assertEquals(256L * 1024L, PhoneRangeDataSource.INITIAL_POS0_CHUNK_SIZE)
        // PHONE 이후 512KB 고정(2MB 승격 없음)
        assertEquals(512L * 1024L, PhoneRangeDataSource.PHONE_CHUNK_SIZE)
        // SERVER/프록시 이후 1MB
        assertEquals(1024L * 1024L, PhoneRangeDataSource.SERVER_CHUNK_SIZE)
        // 403 방어 512KB
        assertEquals(512L * 1024L, PhoneRangeDataSource.FALLBACK_CHUNK_SIZE)
        assertTrue(PhoneRangeDataSource.SERVER_CHUNK_SIZE > PhoneRangeDataSource.FALLBACK_CHUNK_SIZE)
    }

    @Test
    fun probe1MIsExactlyOneMegabyte() {
        assertEquals(1_048_576L, PhoneRangeDataSource.PROBE_1M_LEN)
        assertEquals(1_048_575L, PhoneRangeDataSource.PROBE_1M_RANGE_END)
        // bytes=0-1048575 는 정확히 1,048,576 바이트(1MB)
        assertEquals(PhoneRangeDataSource.PROBE_1M_LEN, PhoneRangeDataSource.PROBE_1M_RANGE_END + 1L)
    }

    @Test
    fun phoneStableThresholdIsTwoMegabytes() {
        assertEquals(2L * 1024L * 1024L, PhoneRangeDataSource.PHONE_STABLE_BYTES)
        // PHONE 512KB 청크 4개 = 2MB
        assertEquals(4L, PhoneRangeDataSource.PHONE_STABLE_BYTES / PhoneRangeDataSource.PHONE_CHUNK_SIZE)
    }
}
