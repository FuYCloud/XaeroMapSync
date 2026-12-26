package com.yunshu.xms;

import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * XaeroMapSync - serves server-side world map regions to clients running the
 * MapSyncer mod for Xaero's World Map (Fabric/NeoForge/Forge).
 *
 * <p>Xaero's own mods have no protocol for sending map regions from a server, so the
 * client needs the MapSyncer companion mod; this plugin implements MapSyncer's
 * server side for Paper without requiring a server-side mod loader.</p>
 */
public final class XmsPlugin extends JavaPlugin
{
    private static final String FORCE_RESYNC_FILE = "force-resync.txt";
    private volatile Config xmsConfig;
    private MapCacheService cache;
    private SyncService sync;
    private int cleanupTaskId = -1;

    @Override
    public void onEnable()
    {
        this.saveDefaultConfig();
        this.xmsConfig = Config.load(this);
        this.cache = new MapCacheService(this);
        this.sync = new SyncService(this, this.cache);
        this.loadForceResyncState();

        var messenger = this.getServer().getMessenger();
        messenger.registerOutgoingPluginChannel(this, Protocol.CH_SYNC_RESPONSE);
        messenger.registerOutgoingPluginChannel(this, Protocol.CH_SYNC_PROGRESS);
        messenger.registerOutgoingPluginChannel(this, Protocol.CH_SERVER_INSTALLED);
        messenger.registerIncomingPluginChannel(this, Protocol.CH_SYNC_REQUEST, new IncomingListener(this));

        this.getServer().getPluginManager().registerEvents(new PlayerListener(this), this);

        PluginCommand command = this.getCommand("xms");
        if (command != null)
        {
            XmsCommand executor = new XmsCommand(this);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }

        // Expire partial sync_request assemblies (e.g. when a split request was lost).
        this.cleanupTaskId = this.getServer().getScheduler()
            .runTaskTimer(this, () -> this.sync.expirePartialRequests(), 100L, 100L).getTaskId();

        this.getLogger().info("XaeroMapSync " + this.getDescription().getVersion() + " enabled. Cache: "
            + this.cache.cacheRoot() + " | worlds: " + this.cache.dimensions().size()
            + " | protocol: mapsyncer v1.0.5");
        for (MapCacheService.CacheDim dim : this.cache.dimensions())
        {
            this.getLogger().info("  serving " + dim.worldName() + " (" + dim.dimensionId() + ") -> "
                + dim.xaeroDir() + " from " + dim.regionDir());
        }

        if (this.xmsConfig.autoGenerate)
        {
            boolean started = this.cache.generateAsync("all", false,
                message -> this.getLogger().info(message));
            if (!started)
            {
                this.getLogger().warning("Automatic generation skipped: a generation run is already active.");
            }
        }
    }

    @Override
    public void onDisable()
    {
        if (this.cleanupTaskId != -1)
        {
            try
            {
                this.getServer().getScheduler().cancelTask(this.cleanupTaskId);
            }
            catch (Throwable ignored)
            {
            }
            this.cleanupTaskId = -1;
        }
        if (this.sync != null)
        {
            this.sync.shutdown();
            this.sync = null;
        }
        if (this.cache != null)
        {
            this.cache.shutdown();
        }
        var messenger = this.getServer().getMessenger();
        try
        {
            messenger.unregisterIncomingPluginChannel(this);
            messenger.unregisterOutgoingPluginChannel(this);
        }
        catch (Throwable ignored)
        {
        }
        this.getLogger().info("XaeroMapSync disabled.");
    }

    public Config xmsConfig()
    {
        return this.xmsConfig;
    }

    public MapCacheService cache()
    {
        return this.cache;
    }

    public SyncService sync()
    {
        return this.sync;
    }

    public boolean isForceResync()
    {
        return this.sync != null && this.sync.isForceResync();
    }

    /**
     * Toggle full client-map resync mode. The state is persisted with a marker file so a
     * running resync survives a server restart until the admin turns it off again.
     */
    public synchronized void setForceResync(boolean enabled)
    {
        if (this.sync != null) this.sync.setForceResync(enabled);
        Path marker = this.getDataFolder().toPath().resolve(FORCE_RESYNC_FILE);
        try
        {
            if (enabled)
            {
                Files.createDirectories(this.getDataFolder().toPath());
                Files.writeString(marker, "enabled\n", StandardCharsets.UTF_8);
            }
            else
            {
                Files.deleteIfExists(marker);
            }
        }
        catch (IOException e)
        {
            this.getLogger().warning("Unable to persist force-resync state: " + e.getMessage());
        }
    }

    private void loadForceResyncState()
    {
        Path marker = this.getDataFolder().toPath().resolve(FORCE_RESYNC_FILE);
        boolean enabled = Files.isRegularFile(marker);
        if (this.sync != null) this.sync.setForceResync(enabled);
        if (enabled)
        {
            this.getLogger().info("Force client resync is ON: client hash mismatches ignore timestamps until /xms resync off.");
        }
    }

    /** /xms reload: re-read config.yml and rediscover worlds/region folders. */
    public synchronized void reloadXmsSettings()
    {
        this.reloadConfig();
        this.xmsConfig = Config.load(this);
        this.cache.reload();
        this.getLogger().info("Configuration reloaded. Cache: " + this.cache.cacheRoot()
            + " | worlds: " + this.cache.dimensions().size());
    }
}
