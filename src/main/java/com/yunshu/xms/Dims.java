package com.yunshu.xms;

import com.mapsyncer.mca.DimensionTypeInfo;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** World / dimension helpers: Xaero folder names, 26.x region paths, dimension type info. */
public final class Dims
{
    private Dims() {}

    /** Xaero's world map directory name for a dimension, e.g. null, DIM-1, DIM1, ns$path. */
    public static String xaeroDir(World world)
    {
        NamespacedKey key = world.getKey();
        String ns = key.getNamespace();
        String path = key.getKey();
        if ("minecraft".equals(ns))
        {
            if ("overworld".equals(path)) return "null";
            if ("the_nether".equals(path)) return "DIM-1";
            if ("the_end".equals(path)) return "DIM1";
        }
        return ns + "$" + path;
    }

    public static String serverDimensionId(World world)
    {
        return world.getKey().toString();
    }

    public static boolean safeXaeroFolder(String name)
    {
        if (name == null || name.isEmpty() || name.length() > 200) return false;
        if (name.equals(".") || name.equals("..")) return false;
        for (int i = 0; i < name.length(); i++)
        {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|' || c < 0x20)
            {
                return false;
            }
        }
        return true;
    }

    public static DimensionTypeInfo typeInfo(World world)
    {
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight();
        int height = Math.max(16, maxY - minY);
        int logicalHeight = world.getLogicalHeight();
        if (logicalHeight <= 0 || logicalHeight > height) logicalHeight = height;
        return new DimensionTypeInfo(world.hasSkyLight(), world.hasCeiling(), minY, height, logicalHeight);
    }

    /**
     * Find the directory that holds vanilla region files for a Bukkit world.
     * 26.x stores every dimension under {@code <world>/dimensions/<namespace>/<path>/region}.
     * Older layouts ({@code <world>/region}, {@code <world>/DIM-1/region}) are kept as fallbacks.
     */
    public static Path regionDir(World world)
    {
        List<Path> candidates = new ArrayList<>();

        NamespacedKey key = world.getKey();
        Path worldFolder;
        try
        {
            worldFolder = world.getWorldFolder().toPath();
        }
        catch (Throwable ignored)
        {
            worldFolder = null;
        }

        if (worldFolder != null)
        {
            candidates.add(worldFolder.resolve("region"));
            candidates.add(worldFolder.resolve("dimensions").resolve(key.getNamespace()).resolve(key.getKey()).resolve("region"));
        }

        // Every dimension of the default world lives in the primary world folder on 26.x.
        List<World> worlds = Bukkit.getWorlds();
        if (!worlds.isEmpty())
        {
            Path primary = worlds.get(0).getWorldFolder().toPath();
            candidates.add(primary.resolve("dimensions").resolve(key.getNamespace()).resolve(key.getKey()).resolve("region"));
            if ("minecraft:the_nether".equals(key.toString()))
            {
                candidates.add(primary.resolve("DIM-1").resolve("region"));
            }
            else if ("minecraft:the_end".equals(key.toString()))
            {
                candidates.add(primary.resolve("DIM1").resolve("region"));
            }
        }

        Set<Path> seen = new LinkedHashSet<>();
        for (Path candidate : candidates)
        {
            if (candidate == null) continue;
            Path normalized = candidate.toAbsolutePath().normalize();
            if (!seen.add(normalized)) continue;
            if (Files.isDirectory(normalized)) return normalized;
        }
        return null;
    }

    /**
     * Xaero server world id. Priority:
     * <ol>
     *   <li>the configured value when non-zero;</li>
     *   <li>XaeroTracker's {@code level-id} when that plugin is enabled and is sending it
     *       (XaeroTracker sends this value as Xaero's server level ID, so MapSyncer must use
     *       the same id to write into the {@code mw$<id>} folder Xaero uses);</li>
     *   <li>the {@code id:<n>} line of {@code <world>/xaeromap.txt};</li>
     *   <li>the {@code id:<n>} line of {@code <serverRoot>/xaeromap.txt} (Xaero Map Spigot /
     *       similar world-id helpers write this file at the server root);</li>
     *   <li>0.</li>
     * </ol>
     * Clients prefer the mw$ folder Xaero created itself, so 0 is a safe fallback.
     */
    public static int readWorldId(int configured)
    {
        if (configured != 0) return configured;

        Integer trackerId = readXaeroTrackerLevelId();
        if (trackerId != null) return trackerId;

        List<World> worlds = Bukkit.getWorlds();
        if (!worlds.isEmpty())
        {
            Integer worldId = readXaeromapId(worlds.get(0).getWorldFolder().toPath().resolve("xaeromap.txt"));
            if (worldId != null) return worldId;
        }

        try
        {
            Integer rootId = readXaeromapId(Bukkit.getWorldContainer().toPath().resolve("xaeromap.txt"));
            if (rootId != null) return rootId;
        }
        catch (Throwable ignored)
        {
        }
        return 0;
    }

    /**
     * Reads XaeroTracker's {@code level-id} from its config. Returns null when XaeroTracker is
     * absent/disabled, is not sending the level id itself, or has no numeric level-id.
     */
    private static Integer readXaeroTrackerLevelId()
    {
        try
        {
            Plugin tracker = Bukkit.getPluginManager().getPlugin("XaeroTracker");
            if (tracker == null || !tracker.isEnabled()) return null;
            Path configFile = tracker.getDataFolder().toPath().resolve("config.yml");
            if (!Files.isRegularFile(configFile)) return null;
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(configFile.toFile());
            if (!yaml.getBoolean("should-send-level-id", true)) return null;
            if (!yaml.contains("level-id")) return null;
            if (!yaml.isInt("level-id")) return null;
            return yaml.getInt("level-id");
        }
        catch (Throwable ignored)
        {
            return null;
        }
    }

    /** Parses an Xaero {@code xaeromap.txt} containing an {@code id:<int>} line. */
    private static Integer readXaeromapId(Path file)
    {
        if (!Files.isRegularFile(file)) return null;
        try
        {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8))
            {
                int idx = line.indexOf(':');
                if (idx <= 0) continue;
                if (!line.substring(0, idx).trim().equalsIgnoreCase("id")) continue;
                try
                {
                    return Integer.parseInt(line.substring(idx + 1).trim());
                }
                catch (NumberFormatException ignored)
                {
                    return null;
                }
            }
        }
        catch (IOException ignored)
        {
        }
        return null;
    }
}
