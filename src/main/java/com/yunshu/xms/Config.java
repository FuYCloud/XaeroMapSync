package com.yunshu.xms;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Immutable snapshot of config.yml. */
public final class Config
{
    public final String serverName;
    public final int worldId;
    public final Path cacheDir;
    public final boolean autoGenerate;
    public final int maxConcurrentConversions;
    public final int maxRegionRadius;
    /** Convert region files near a player on demand when a client syncs, instead of only serving pre-generated cache. */
    public final boolean onDemand;
    /** Square radius in map regions (512 blocks each) around the player; 0 = unlimited. */
    public final int syncRadiusRegions;
    /** Maximum regions handled in one sync (player-centred expansion batch); 0 is not allowed. */
    public final int expansionBatchRegions;
    /** Soft byte budget of region data per sync (KiB); 0 = unlimited by bytes. */
    public final int expansionBatchKib;
    /** Pace conversions according to server TPS/MSPT. */
    public final boolean adaptiveThrottle;
    public final Set<String> worlds;
    public final int maxPacketSize;
    public final int syncSpeedLimitKbps;
    public final boolean useRegionAck;
    public final int ackTimeoutSeconds;
    public final String updateMode;
    public final int autoSyncIntervalMinutes;
    public final int incrementalUpdateIntervalTicks;
    /** Minimum seconds between two sends of the same already-synced region (0 = no cooldown). */
    public final int incrementalUpdateCooldownSeconds;
    public final String serverVersion;

    private Config(String serverName, int worldId, Path cacheDir, boolean autoGenerate,
                   int maxConcurrentConversions, int maxRegionRadius, boolean onDemand,
                   int syncRadiusRegions, int expansionBatchRegions, int expansionBatchKib,
                   boolean adaptiveThrottle, Set<String> worlds,
                   int maxPacketSize, int syncSpeedLimitKbps, boolean useRegionAck, int ackTimeoutSeconds,
                   String updateMode, int autoSyncIntervalMinutes, int incrementalUpdateIntervalTicks,
                   int incrementalUpdateCooldownSeconds, String serverVersion)
    {
        this.serverName = serverName;
        this.worldId = worldId;
        this.cacheDir = cacheDir;
        this.autoGenerate = autoGenerate;
        this.maxConcurrentConversions = maxConcurrentConversions;
        this.maxRegionRadius = maxRegionRadius;
        this.onDemand = onDemand;
        this.syncRadiusRegions = syncRadiusRegions;
        this.expansionBatchRegions = expansionBatchRegions;
        this.expansionBatchKib = expansionBatchKib;
        this.adaptiveThrottle = adaptiveThrottle;
        this.worlds = worlds;
        this.maxPacketSize = maxPacketSize;
        this.syncSpeedLimitKbps = syncSpeedLimitKbps;
        this.useRegionAck = useRegionAck;
        this.ackTimeoutSeconds = ackTimeoutSeconds;
        this.updateMode = updateMode;
        this.autoSyncIntervalMinutes = autoSyncIntervalMinutes;
        this.incrementalUpdateIntervalTicks = incrementalUpdateIntervalTicks;
        this.incrementalUpdateCooldownSeconds = incrementalUpdateCooldownSeconds;
        this.serverVersion = serverVersion;
    }

    public static Config load(JavaPlugin plugin)
    {
        FileConfiguration c = plugin.getConfig();
        String cacheDirString = c.getString("cache-dir", "server_map_cache");
        Path cacheDir = plugin.getDataFolder().toPath().resolve(cacheDirString).normalize();

        Set<String> worlds = new HashSet<>();
        List<String> configuredWorlds = c.getStringList("worlds");
        if (configuredWorlds == null || configuredWorlds.isEmpty())
        {
            worlds.add("*");
        }
        else
        {
            for (String name : configuredWorlds)
            {
                if (name != null && !name.isBlank()) worlds.add(name.trim());
            }
            if (worlds.isEmpty()) worlds.add("*");
        }

        String serverName = c.getString("server-name", "");
        if (serverName == null) serverName = "";

        String updateMode = c.getString("update-mode", "TICK");
        if (updateMode == null) updateMode = "TICK";
        updateMode = updateMode.trim().toUpperCase(Locale.ROOT);

        String serverVersion = c.getString("server-version", plugin.getDescription().getVersion());
        if (serverVersion == null || serverVersion.isBlank()) serverVersion = plugin.getDescription().getVersion();

        return new Config(
            serverName,
            c.getInt("world-id", 0),
            cacheDir,
            c.getBoolean("auto-generate", false),
            clamp(c.getInt("max-concurrent-conversions", 2), 1, 16),
            Math.max(0, c.getInt("max-region-radius", 0)),
            c.getBoolean("on-demand", true),
            clamp(c.getInt("sync-radius-regions", 0), 0, 512),
            clamp(c.getInt("expansion-batch-regions", 8), 1, 256),
            clamp(c.getInt("expansion-batch-kib", 2048), 0, 1_048_576),
            c.getBoolean("adaptive-throttle", true),
            worlds,
            clamp(c.getInt("max-packet-size", 262144), 16384, 1000000),
            Math.max(0, c.getInt("sync-speed-limit-kbps", 1024)),
            c.getBoolean("use-region-ack", true),
            clamp(c.getInt("ack-timeout-seconds", 30), 5, 600),
            updateMode,
            c.getInt("auto-sync-interval-minutes", 5),
            c.getInt("incremental-update-interval-ticks", 1200),
            clamp(c.getInt("incremental-update-cooldown-seconds", 300), 0, 86400),
            serverVersion
        );
    }

    private static int clamp(int value, int min, int max)
    {
        return Math.max(min, Math.min(max, value));
    }

    public boolean acceptsWorld(String name)
    {
        return this.worlds.contains("*") || this.worlds.contains(name);
    }

    /** MapSyncer UpdateMode enum ordinal: DISABLED=0, TICK=1, SCHEDULED=2. */
    public int updateModeOrdinal()
    {
        switch (this.updateMode)
        {
            case "TICK": return 1;
            case "SCHEDULED": return 2;
            case "DISABLED": return 0;
            default: return 2;
        }
    }
}
