package com.yunshu.xms;

import org.bukkit.Bukkit;
import org.bukkit.Server;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Runtime throttle for region conversions. Conversion workers call {@link #acquire()} before a
 * region and {@link #release()} afterwards; how many workers may be active at once and how long
 * they rest afterwards depends on the momentary server load (TPS and average tick time).
 *
 * <p>When the server is healthy conversions run at the configured concurrency with no delay; when
 * TPS drops or MSPT rises the active concurrency is reduced and a rest delay is inserted. The
 * check is repeated for every task, so the speed follows load changes within seconds.</p>
 */
public final class AdaptiveThrottle
{
    private final XmsPlugin plugin;
    private static volatile Method tpsMethod;
    private static volatile Method msptMethod;
    private static volatile boolean methodsResolved;
    private volatile boolean enabled = true;
    private volatile int maxConcurrent = 2;
    private int active = 0;

    public AdaptiveThrottle(XmsPlugin plugin)
    {
        this.plugin = plugin;
    }

    public synchronized void configure(boolean enabled, int maxConcurrent)
    {
        this.enabled = enabled;
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.notifyAll();
    }

    public boolean isEnabled()
    {
        return this.enabled;
    }

    public int maxConcurrent()
    {
        return this.maxConcurrent;
    }

    /** Blocks until a conversion slot is available under the current load. */
    public synchronized void acquire() throws InterruptedException
    {
        while (this.active >= this.allowedConcurrency())
        {
            // Timed wait so a change in load can be picked up even if no task finishes.
            this.wait(500L);
        }
        this.active++;
    }

    public synchronized void release()
    {
        this.active = Math.max(0, this.active - 1);
        this.notifyAll();
    }

    private int allowedConcurrency()
    {
        if (!this.enabled) return Math.max(1, this.maxConcurrent);
        return AdaptivePolicy.allowedConcurrency(this.level(), this.maxConcurrent);
    }

    public long pacingDelayMillis()
    {
        if (!this.enabled) return 0L;
        return AdaptivePolicy.pacingDelayMillis(this.level());
    }

    public AdaptivePolicy.Level level()
    {
        if (!this.enabled) return AdaptivePolicy.Level.FAST;
        return AdaptivePolicy.levelFor(this.sampleTps(), this.sampleMspt());
    }

    public synchronized int active()
    {
        return this.active;
    }

    private double sampleTps()
    {
        try
        {
            Server server = Bukkit.getServer();
            if (server != null)
            {
                Method method = tpsMethod(server);
                if (method != null)
                {
                    double[] tps = (double[]) method.invoke(server);
                    if (tps != null && tps.length > 0 && tps[0] > 0.0) return tps[0];
                }
            }
        }
        catch (Throwable ignored)
        {
        }
        return 20.0;
    }

    private double sampleMspt()
    {
        try
        {
            Server server = Bukkit.getServer();
            if (server != null)
            {
                Method method = msptMethod(server);
                if (method != null)
                {
                    return ((Number) method.invoke(server)).doubleValue();
                }
            }
        }
        catch (Throwable ignored)
        {
        }
        return 0.0;
    }

    /**
     * Paper adds {@code getTPS()} and {@code getAverageTickTime()} to the server; Spigot does not.
     * Resolve them once by reflection so the same jar runs on both. When unavailable the throttle
     * falls back to a healthy reading (20 TPS / 0 ms, i.e. FAST).
     */
    private static void resolveLoadMethods(Server server)
    {
        if (server == null) return;
        if (!methodsResolved)
        {
            synchronized (AdaptiveThrottle.class)
            {
                if (!methodsResolved)
                {
                    try
                    {
                        tpsMethod = server.getClass().getMethod("getTPS");
                    }
                    catch (Throwable ignored)
                    {
                        tpsMethod = null;
                    }
                    try
                    {
                        msptMethod = server.getClass().getMethod("getAverageTickTime");
                    }
                    catch (Throwable ignored)
                    {
                        msptMethod = null;
                    }
                    methodsResolved = true;
                }
            }
        }
    }

    private static Method tpsMethod(Server server)
    {
        resolveLoadMethods(server);
        return tpsMethod;
    }

    private static Method msptMethod(Server server)
    {
        resolveLoadMethods(server);
        return msptMethod;
    }

    /** One-line state for /xms status. */
    public synchronized String describe()
    {
        double tps = this.sampleTps();
        double mspt = this.sampleMspt();
        AdaptivePolicy.Level level = this.enabled ? AdaptivePolicy.levelFor(tps, mspt) : AdaptivePolicy.Level.FAST;
        int allowed = this.enabled ? AdaptivePolicy.allowedConcurrency(level, this.maxConcurrent) : this.maxConcurrent;
        long delay = this.enabled ? AdaptivePolicy.pacingDelayMillis(level) : 0L;
        return String.format(Locale.ROOT, "tps=%.2f mspt=%.1fms level=%s concurrency=%d/%d pacing=%dms active=%d%s",
            tps, mspt, level, allowed, this.maxConcurrent, delay, this.active,
            this.enabled ? "" : " (adaptive off)");
    }
}
