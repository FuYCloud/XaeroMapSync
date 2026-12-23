package com.yunshu.xms;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Announces the server to MapSyncer clients and cleans up sync state on quit. */
public final class PlayerListener implements Listener
{
    private final XmsPlugin plugin;
    private final Map<UUID, Long> lastAnnounce = new ConcurrentHashMap<>();

    public PlayerListener(XmsPlugin plugin)
    {
        this.plugin = plugin;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event)
    {
        Player player = event.getPlayer();
        // MapSyncer clients usually register their payload channels just after joining.
        this.plugin.getServer().getScheduler().runTaskLater(this.plugin, () -> {
            if (!player.isOnline()) return;
            this.announceOnce(player);
        }, 40L);
    }

    @EventHandler
    public void onRegisterChannel(PlayerRegisterChannelEvent event)
    {
        String channel = event.getChannel();
        if (channel == null || !channel.startsWith(Protocol.MOD_ID + ":")) return;
        Player player = event.getPlayer();
        this.plugin.getLogger().info("Player " + player.getName() + " announced MapSyncer channel " + channel);
        this.plugin.getServer().getScheduler().runTaskLater(this.plugin, () -> {
            if (player.isOnline()) this.announceOnce(player);
        }, 1L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event)
    {
        this.lastAnnounce.remove(event.getPlayer().getUniqueId());
        this.plugin.sync().onQuit(event.getPlayer());
    }

    /** Sends server_installed once per join/announcement window (avoids duplicate auto-sync triggers). */
    private void announceOnce(Player player)
    {
        long now = System.currentTimeMillis();
        Long previous = this.lastAnnounce.get(player.getUniqueId());
        if (previous != null && now - previous < 30_000L)
        {
            return;
        }
        this.lastAnnounce.put(player.getUniqueId(), now);
        this.plugin.sync().sendServerInstalled(player);
    }
}
