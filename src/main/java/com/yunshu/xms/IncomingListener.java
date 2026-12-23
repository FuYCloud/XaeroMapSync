package com.yunshu.xms;

import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.PluginMessageListener;

/** Receives mapsyncer:sync_request from clients running the MapSyncer mod. */
public final class IncomingListener implements PluginMessageListener
{
    private final XmsPlugin plugin;

    public IncomingListener(XmsPlugin plugin)
    {
        this.plugin = plugin;
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message)
    {
        if (!Protocol.CH_SYNC_REQUEST.equals(channel)) return;
        this.plugin.sync().handleRequest(player, message);
    }
}
