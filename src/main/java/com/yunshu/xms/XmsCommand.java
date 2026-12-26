package com.yunshu.xms;

import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** /xms status | generate [world|all] [force] | reload | resync <on|off|status> */
public final class XmsCommand implements CommandExecutor, TabCompleter
{
    private final XmsPlugin plugin;

    public XmsCommand(XmsPlugin plugin)
    {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, String[] args)
    {
        if (args.length == 0 || args[0].equalsIgnoreCase("status"))
        {
            this.sendStatus(sender);
            return true;
        }
        if (args[0].equalsIgnoreCase("reload"))
        {
            this.plugin.reloadXmsSettings();
            sender.sendMessage("[XaeroMapSync] Configuration reloaded. Cache: " + this.plugin.cache().cacheRoot());
            return true;
        }
        if (args[0].equalsIgnoreCase("generate"))
        {
            String target = args.length >= 2 ? args[1] : "all";
            boolean force = false;
            for (int i = 2; i < args.length; i++)
            {
                if (args[i].equalsIgnoreCase("force") || args[i].equalsIgnoreCase("--force")) force = true;
            }
            MapCacheService cache = this.plugin.cache();
            boolean started = cache.generateAsync(target, force,
                message -> sender.sendMessage("[XaeroMapSync] " + message));
            if (!started)
            {
                sender.sendMessage("[XaeroMapSync] Generation already running: " + cache.progressLine());
            }
            else
            {
                sender.sendMessage("[XaeroMapSync] Generation started for '" + target + "'"
                    + (force ? " (force)" : "") + ". Cache: " + cache.cacheRoot());
            }
            return true;
        }
        if (args[0].equalsIgnoreCase("resync"))
        {
            String action = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "status";
            if (action.equals("on") || action.equals("off"))
            {
                boolean enabled = action.equals("on");
                this.plugin.setForceResync(enabled);
                if (enabled)
                {
                    sender.sendMessage("[XaeroMapSync] Full client resync is ON: regions whose client hash differs will be re-sent regardless of client timestamps.");
                    sender.sendMessage("[XaeroMapSync] Sync pace is still limited by expansion-batch-regions / incremental-update-interval-ticks; raise the batch or shorten the interval temporarily, then run /xms resync off when finished.");
                }
                else
                {
                    sender.sendMessage("[XaeroMapSync] Full client resync is OFF: client timestamps protect local maps again.");
                }
            }
            else
            {
                sender.sendMessage("[XaeroMapSync] Full client resync is " + (this.plugin.isForceResync() ? "ON" : "OFF")
                    + ". Usage: /xms resync <on|off|status>");
            }
            return true;
        }
        sender.sendMessage("[XaeroMapSync] Usage: /xms <status|generate [world|all] [force]|reload|resync <on|off|status>>");
        return true;
    }

    private void sendStatus(CommandSender sender)
    {
        MapCacheService cache = this.plugin.cache();
        Config cfg = cache.config();
        long zipCount = 0;
        long bytes = 0;
        List<String> lines = new ArrayList<>();
        lines.add("[XaeroMapSync] " + this.plugin.getDescription().getVersion()
            + " | cache: " + cache.cacheRoot() + " | world id: " + cache.worldId());
        for (MapCacheService.CacheDim dim : cache.dimensions())
        {
            List<MapCacheService.CacheRegion> regions = cache.regions(dim.xaeroDir());
            zipCount += regions.size();
            for (MapCacheService.CacheRegion region : regions)
            {
                try
                {
                    bytes += Files.size(region.zip());
                }
                catch (Exception ignored)
                {
                }
            }
            lines.add("  - " + dim.worldName() + " (" + dim.dimensionId() + ") -> " + dim.xaeroDir()
                + " | cache zips: " + regions.size() + " | region dir: " + dim.regionDir());
        }
        long ts = cache.lastGenerationTimestamp();
        lines.add("  cached regions: " + zipCount + " (~" + (bytes / 1024 / 1024) + " MiB) | last generation timestamp: "
            + ts + (ts > 0 ? " (" + Instant.ofEpochSecond(ts) + ")" : ""));
        lines.add("  generation: " + cache.progressLine());
        lines.add("  queue: " + cache.pendingConversions() + " pending conversions | throttle: "
            + cache.throttle().describe());
        lines.add("  on-demand: " + cfg.onDemand + " | sync radius: "
            + (cfg.syncRadiusRegions == 0 ? "unlimited" : cfg.syncRadiusRegions + " region(s)")
            + " | batch: " + cfg.expansionBatchRegions + " regions / "
            + (cfg.expansionBatchKib == 0 ? "unlimited" : cfg.expansionBatchKib + " KiB") + " per sync"
            + " | adaptive throttle: " + cfg.adaptiveThrottle + " | auto-generate: " + cfg.autoGenerate
            + " | max-region-radius: " + cfg.maxRegionRadius);
        lines.add("  protocol: mapsyncer v1.0.5 | update mode: " + cfg.updateMode + " | auto-sync interval: "
            + cfg.autoSyncIntervalMinutes + " min | periodic sync: " + cfg.incrementalUpdateIntervalTicks + " ticks"
            + " | ack flow control: " + cfg.useRegionAck
            + " | speed limit: " + cfg.syncSpeedLimitKbps + " KiB/s (adaptive by ack RTT)");
        lines.add("  full client resync: " + (this.plugin.isForceResync()
            ? "ON (hash mismatch overrides client timestamps)"
            : "OFF (client timestamps protect local maps)"));
        int listeners = 0;
        StringBuilder names = new StringBuilder();
        for (Player player : this.plugin.getServer().getOnlinePlayers())
        {
            if (SyncService.clientHasMapSyncer(player))
            {
                listeners++;
                if (names.length() > 0) names.append(", ");
                names.append(player.getName());
            }
        }
        lines.add("  online MapSyncer clients: " + listeners + (names.length() > 0 ? " (" + names + ")" : ""));
        lines.add("  active sync sessions: " + this.plugin.sync().trackedSessions());
        for (String line : lines) sender.sendMessage(line);
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, String[] args)
    {
        if (args.length == 1)
        {
            return filter(Arrays.asList("status", "generate", "reload", "resync"), args[0]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("resync"))
        {
            return filter(Arrays.asList("on", "off", "status"), args[1]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("generate"))
        {
            List<String> options = new ArrayList<>();
            options.add("all");
            for (World world : this.plugin.getServer().getWorlds()) options.add(world.getName());
            return filter(options, args[1]);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("generate"))
        {
            return filter(Arrays.asList("force"), args[2]);
        }
        return List.of();
    }

    private static List<String> filter(List<String> options, String prefix)
    {
        String lower = prefix.toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String option : options)
        {
            if (option.toLowerCase(Locale.ROOT).startsWith(lower)) result.add(option);
        }
        return result;
    }
}
