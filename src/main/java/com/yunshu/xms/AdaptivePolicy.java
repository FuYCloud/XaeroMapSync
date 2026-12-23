package com.yunshu.xms;

/**
 * Pure, Bukkit-free decision logic for adaptive conversion pacing. Kept separate from
 * {@link AdaptiveThrottle} so it can be unit tested without a server.
 */
public final class AdaptivePolicy
{
    public enum Level { FAST, NORMAL, SLOW, PAUSED }

    private AdaptivePolicy()
    {
    }

    /** Network pacing constants (ack round-trip time). */
    public static final long MIN_RATE_BYTES = 256L * 1024L;
    public static final long RTT_SLOW_MILLIS = 800L;
    public static final long RTT_FAST_MILLIS = 150L;

    /**
     * New per-player send rate after an acknowledgement round-trip measurement. High latency
     * halves the rate (never below 256 KiB/s); low latency raises it by 25% up to the cap.
     * Latency in between leaves the rate unchanged.
     */
    public static long rateAfterAck(long currentBytesPerSecond, long capBytesPerSecond, long rttMillis)
    {
        if (rttMillis <= 0L) return currentBytesPerSecond;
        if (rttMillis > RTT_SLOW_MILLIS)
        {
            return Math.max(MIN_RATE_BYTES, currentBytesPerSecond / 2L);
        }
        if (rttMillis < RTT_FAST_MILLIS)
        {
            return Math.min(capBytesPerSecond, currentBytesPerSecond + Math.max(MIN_RATE_BYTES / 4L, currentBytesPerSecond / 4L));
        }
        return currentBytesPerSecond;
    }

    /** True when this ack round-trip is slow enough to reduce the current sync batch size. */
    public static boolean isHighLatency(long rttMillis)
    {
        return rttMillis > RTT_SLOW_MILLIS;
    }

    /**
     * Chooses a load level from the 1-minute TPS average and the average tick time (MSPT).
     * The server starts throttling at 19.5 TPS / 35 ms to keep some headroom before players notice.
     */
    public static Level levelFor(double tps, double mspt)
    {
        if (tps >= 19.5 && mspt <= 35.0) return Level.FAST;
        if (tps >= 18.0 && mspt <= 50.0) return Level.NORMAL;
        if (tps >= 15.0 && mspt <= 80.0) return Level.SLOW;
        return Level.PAUSED;
    }

    /** How many region conversions may run at the same time under the given load. */
    public static int allowedConcurrency(Level level, int configuredMax)
    {
        int max = Math.max(1, configuredMax);
        switch (level)
        {
            case FAST: return max;
            case NORMAL: return Math.max(1, (max + 1) / 2);
            case SLOW:
            case PAUSED:
            default: return 1;
        }
    }

    /** Delay inserted after each conversion (and while paused) to let the server catch up. */
    public static long pacingDelayMillis(Level level)
    {
        switch (level)
        {
            case FAST: return 0L;
            case NORMAL: return 100L;
            case SLOW: return 500L;
            case PAUSED: return 1500L;
            default: return 0L;
        }
    }
}
