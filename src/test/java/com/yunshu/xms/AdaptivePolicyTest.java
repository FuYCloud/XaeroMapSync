package com.yunshu.xms;

import junit.framework.TestCase;

public class AdaptivePolicyTest extends TestCase
{
    public void testLevelThresholds()
    {
        assertEquals(AdaptivePolicy.Level.FAST, AdaptivePolicy.levelFor(20.0, 10.0));
        assertEquals(AdaptivePolicy.Level.FAST, AdaptivePolicy.levelFor(19.5, 35.0));
        assertEquals(AdaptivePolicy.Level.NORMAL, AdaptivePolicy.levelFor(19.49, 20.0));
        assertEquals(AdaptivePolicy.Level.NORMAL, AdaptivePolicy.levelFor(20.0, 35.1));
        assertEquals(AdaptivePolicy.Level.NORMAL, AdaptivePolicy.levelFor(18.0, 50.0));
        assertEquals(AdaptivePolicy.Level.SLOW, AdaptivePolicy.levelFor(17.99, 20.0));
        assertEquals(AdaptivePolicy.Level.SLOW, AdaptivePolicy.levelFor(20.0, 50.1));
        assertEquals(AdaptivePolicy.Level.SLOW, AdaptivePolicy.levelFor(15.0, 80.0));
        assertEquals(AdaptivePolicy.Level.PAUSED, AdaptivePolicy.levelFor(14.99, 20.0));
        assertEquals(AdaptivePolicy.Level.PAUSED, AdaptivePolicy.levelFor(20.0, 80.1));
        // A server in a long tick freeze (very low TPS) is PAUSED even with a low mspt average.
        assertEquals(AdaptivePolicy.Level.PAUSED, AdaptivePolicy.levelFor(8.0, 20.0));
    }

    public void testAllowedConcurrency()
    {
        assertEquals(2, AdaptivePolicy.allowedConcurrency(AdaptivePolicy.Level.FAST, 2));
        assertEquals(4, AdaptivePolicy.allowedConcurrency(AdaptivePolicy.Level.FAST, 4));
        assertEquals(1, AdaptivePolicy.allowedConcurrency(AdaptivePolicy.Level.NORMAL, 2));
        assertEquals(2, AdaptivePolicy.allowedConcurrency(AdaptivePolicy.Level.NORMAL, 4));
        assertEquals(1, AdaptivePolicy.allowedConcurrency(AdaptivePolicy.Level.SLOW, 8));
        assertEquals(1, AdaptivePolicy.allowedConcurrency(AdaptivePolicy.Level.PAUSED, 8));
        // Never zero (workers would deadlock) and never more than configured.
        assertEquals(1, AdaptivePolicy.allowedConcurrency(AdaptivePolicy.Level.FAST, 0));
        assertEquals(1, AdaptivePolicy.allowedConcurrency(AdaptivePolicy.Level.NORMAL, 1));
    }

    public void testPacingDelays()
    {
        assertEquals(0L, AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.FAST));
        assertEquals(100L, AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.NORMAL));
        assertEquals(500L, AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.SLOW));
        assertEquals(1500L, AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.PAUSED));
        assertTrue(AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.FAST)
            < AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.NORMAL));
        assertTrue(AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.NORMAL)
            < AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.SLOW));
        assertTrue(AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.SLOW)
            < AdaptivePolicy.pacingDelayMillis(AdaptivePolicy.Level.PAUSED));
    }

    public void testRateAfterAck()
    {
        long cap = 4096L * 1024L;
        long start = 2048L * 1024L;
        // High ack RTT halves the rate ...
        assertEquals(start / 2L, AdaptivePolicy.rateAfterAck(start, cap, 1500L));
        assertEquals(AdaptivePolicy.MIN_RATE_BYTES,
            AdaptivePolicy.rateAfterAck(AdaptivePolicy.MIN_RATE_BYTES, cap, 5000L));
        // ... low RTT raises it by 25% up to the cap ...
        assertEquals(start + start / 4L, AdaptivePolicy.rateAfterAck(start, cap, 50L));
        assertEquals(cap, AdaptivePolicy.rateAfterAck(cap, cap, 10L));
        // ... mid-range and invalid samples keep the rate.
        assertEquals(start, AdaptivePolicy.rateAfterAck(start, cap, 400L));
        assertEquals(start, AdaptivePolicy.rateAfterAck(start, cap, 0L));
        assertEquals(start, AdaptivePolicy.rateAfterAck(start, cap, -5L));
        // Exactly at the thresholds neither branch applies (800 is not > 800; 150 is not < 150).
        assertEquals(start, AdaptivePolicy.rateAfterAck(start, cap, 800L));
        assertEquals(start, AdaptivePolicy.rateAfterAck(start, cap, 150L));
        assertTrue(AdaptivePolicy.isHighLatency(801L));
        assertFalse(AdaptivePolicy.isHighLatency(800L));
    }
}
