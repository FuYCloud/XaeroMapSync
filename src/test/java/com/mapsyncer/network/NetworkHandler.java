package com.mapsyncer.network;

/**
 * Minimal stand-in for MapSyncer's platform-api NetworkHandler, containing only the payload id
 * constants that the copied client payload classes use. The real interface is much larger and
 * depends on the Minecraft/Fabric networking stack.
 */
public interface NetworkHandler<PLAYER_TYPE, EVENT_TYPE>
{
    String SYNC_REQUEST_ID = "sync_request";
    String SYNC_RESPONSE_ID = "sync_response";
    String SYNC_PROGRESS_ID = "sync_progress";
    String SERVER_INSTALLED_ID = "server_installed";
}
