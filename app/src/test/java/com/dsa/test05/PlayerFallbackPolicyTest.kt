package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerFallbackPolicyTest {

    @Test
    fun firstErrorOpensWebOnceAndBlocksRetryLoop() {
        val policy = PlayerFallbackPolicy()
        assertTrue(policy.canAutoFallback)

        assertTrue(policy.onTrigger(FallbackTrigger.PLAYER_ERROR))
        assertEquals(1, policy.autoFallbackCount)
        assertTrue(policy.webOpenedAlready)
        assertFalse(policy.canAutoFallback)

        // 같은 오류가 반복되거나 다른 이유가 겹쳐도 다시 웹을 열지 않습니다(무한 루프 방지).
        assertFalse(policy.onTrigger(FallbackTrigger.PLAYER_ERROR))
        assertFalse(policy.onTrigger(FallbackTrigger.PLAYABILITY))
        assertFalse(policy.onTrigger(FallbackTrigger.TIMEOUT))
        assertEquals(1, policy.autoFallbackCount)
    }

    @Test
    fun manualWebOpenPreventsAutoFallback() {
        val policy = PlayerFallbackPolicy()
        policy.onManualWebOpened()
        assertTrue(policy.webOpenedAlready)
        assertFalse(policy.canAutoFallback)
        assertFalse(policy.onTrigger(FallbackTrigger.PLAYER_ERROR))
        assertEquals(0, policy.autoFallbackCount)
    }

    @Test
    fun noPlainUrlAndPlayabilityTriggersAreAcceptedOnce() {
        val policy = PlayerFallbackPolicy()
        assertTrue(policy.onTrigger(FallbackTrigger.NO_PLAIN_URL))
        assertFalse(policy.onTrigger(FallbackTrigger.NO_PLAIN_URL))
    }

    @Test
    fun extractionAttemptsAreCappedAtTwoPerVideo() {
        assertEquals(2, PlayerFallbackPolicy.MAX_EXTRACTION_ATTEMPTS)
        assertTrue(PlayerFallbackPolicy.hasMoreExtractionAttempts(0))
        assertFalse(PlayerFallbackPolicy.hasMoreExtractionAttempts(1))
        assertFalse(PlayerFallbackPolicy.hasMoreExtractionAttempts(2))
    }

    @Test
    fun everyTriggerHasNonBlankUserNotice() {
        val policy = PlayerFallbackPolicy()
        for (trigger in FallbackTrigger.values()) {
            assertTrue(policy.messageFor(trigger).isNotBlank())
        }
    }

    @Test
    fun selectorReasonsMapToFallbackTriggers() {
        assertEquals(
            FallbackTrigger.PLAYABILITY,
            PlayerFallbackPolicy.triggerForReason(StreamSelector.REASON_NOT_PLAYABLE)
        )
        assertEquals(
            FallbackTrigger.NO_STREAM,
            PlayerFallbackPolicy.triggerForReason(StreamSelector.REASON_NO_STREAMING_DATA)
        )
        assertEquals(
            FallbackTrigger.NO_PLAIN_URL,
            PlayerFallbackPolicy.triggerForReason(StreamSelector.REASON_NO_PLAIN_URL)
        )
        assertEquals(
            FallbackTrigger.EXTRACT_FAILED,
            PlayerFallbackPolicy.triggerForReason(StreamSelector.REASON_INVALID_RESPONSE)
        )
    }
}
