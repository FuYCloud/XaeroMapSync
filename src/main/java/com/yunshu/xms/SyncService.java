package com.yunshu.xms;

import com.mapsyncer.util.HashUtils;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Implements the server side of the MapSyncer sync protocol on top of Bukkit plugin messages.
 *
 * <p>Flow: the server announces itself with server_installed; the client answers with a
 * sync_request (client-side region hashes, possibly split over several packets); the server
 * compares those hashes with its region cache, then streams sync_response packets (split into
 * 28000-byte parts and batced, optionally waiting for region_ack acknowledgements), with
 * sync_progress updates in between.</p>
 */
public final class SyncService
{
    public record PlayerSnapshot(UUID playerId, String playerName, String xaeroDir,
                                 int blockX, int blockZ, int viewDistanceChunks) {}

    /**
     * One region that is relevant for this sync. {@code region} is set directly when the cache
     * is fresh; otherwise {@code targetDim} is set and a conversion is queued only if the region
     * is selected for the current batch.
     */
    private static final class SyncCandidate
    {
        final String xaeroDir;
        final int regionX;
        final int regionZ;
        final int distance;
        final MapCacheService.CacheRegion region;
        final MapCacheService.CacheDim targetDim;
        CompletableFuture<MapCacheService.ConversionResult> conversion;

        SyncCandidate(String xaeroDir, int regionX, int regionZ, int distance,
                      MapCacheService.CacheRegion region, MapCacheService.CacheDim targetDim)
        {
            this.xaeroDir = xaeroDir;
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.distance = distance;
            this.region = region;
            this.targetDim = targetDim;
        }
    }

    private static final class Session
    {
        final UUID playerId;

        // Partial SyncRequest assembly; only touched from the server (main) thread.
        final Map<Integer, Protocol.SyncRequest> parts = new HashMap<>();
        long partialRequestId;
        int partialTotalParts = -1;
        boolean partialSyncAll;
        String partialTarget = "";
        boolean partialSilent;
        long partialFirstActivity;

        // Current sync token; workers check it before each packet. Guarded by "this".
        volatile long token;

        private CompletableFuture<Long> ackFuture;
        private long ackExpected;

        Session(UUID playerId)
        {
            this.playerId = playerId;
        }

        synchronized long beginSync()
        {
            this.token = this.token + 1;
            CompletableFuture<Long> pending = this.ackFuture;
            this.ackFuture = null;
            this.ackExpected = 0;
            if (pending != null) pending.cancel(true);
            return this.token;
        }

        synchronized void cancel()
        {
            this.token = this.token + 1;
            CompletableFuture<Long> pending = this.ackFuture;
            this.ackFuture = null;
            this.ackExpected = 0;
            if (pending != null) pending.cancel(true);
        }

        boolean isCurrent(long expected)
        {
            return this.token == expected;
        }

        synchronized CompletableFuture<Long> armAck(long id)
        {
            if (this.ackFuture != null) return null;
            CompletableFuture<Long> future = new CompletableFuture<>();
            this.ackFuture = future;
            this.ackExpected = id;
            return future;
        }

        synchronized void acknowledge(long id)
        {
            if (this.ackFuture != null && this.ackExpected == id)
            {
                CompletableFuture<Long> future = this.ackFuture;
                this.ackFuture = null;
                this.ackExpected = 0;
                future.complete(id);
            }
        }

        void clearPartial()
        {
            this.parts.clear();
            this.partialTotalParts = -1;
            this.partialRequestId = 0;
            this.partialSyncAll = false;
            this.partialTarget = "";
            this.partialSilent = false;
            this.partialFirstActivity = 0L;
        }
    }

    private final XmsPlugin plugin;
    private final MapCacheService cache;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    /** Region key -> time this server process last actually sent the region (for update cooldown). */
    private final Map<String, Long> lastSentMillis = new ConcurrentHashMap<>();
    /**
     * When true, a mismatch between the server cache hash and the client-reported hash always
     * wins over the client's timestamp protection. Used for a full client-map resync.
     */
    private volatile boolean forceResync = false;
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "xms-sync");
        thread.setDaemon(true);
        return thread;
    });

    public SyncService(XmsPlugin plugin, MapCacheService cache)
    {
        this.plugin = plugin;
        this.cache = cache;
    }

    public boolean isForceResync()
    {
        return this.forceResync;
    }

    public void setForceResync(boolean forceResync)
    {
        this.forceResync = forceResync;
    }

    // ------------------------------------------------------------------ events (main thread)

    /** Called from the plugin message listener on the main thread. */
    public void handleRequest(Player player, byte[] data)
    {
        Protocol.SyncRequest request;
        try
        {
            request = Protocol.decodeSyncRequest(data);
        }
        catch (IOException | RuntimeException e)
        {
            this.plugin.getLogger().warning("Invalid sync_request from " + player.getName() + ": " + e.getMessage());
            return;
        }

        Session session = this.sessions.computeIfAbsent(player.getUniqueId(), Session::new);

        if (Protocol.isAcknowledgment(request))
        {
            session.acknowledge(request.requestId());
            return;
        }

        int worldId = this.cache.worldId();
        if (!request.syncAll() && !request.targetDimension().isEmpty()
            && !Dims.safeXaeroFolder(request.targetDimension()))
        {
            this.sendResponse(player.getUniqueId(), new Protocol.SyncResponse(worldId, List.of(), true, "dim_not_available"));
            return;
        }

        Protocol.SyncRequest full = request;
        if (request.totalParts() > 1)
        {
            if (session.partialTotalParts == -1
                || session.partialRequestId != request.requestId()
                || session.partialTotalParts != request.totalParts()
                || session.partialSyncAll != request.syncAll()
                || !session.partialTarget.equals(request.targetDimension())
                || session.partialSilent != request.silent())
            {
                session.clearPartial();
                session.partialRequestId = request.requestId();
                session.partialTotalParts = request.totalParts();
                session.partialSyncAll = request.syncAll();
                session.partialTarget = request.targetDimension();
                session.partialSilent = request.silent();
            }
            session.partialFirstActivity = System.currentTimeMillis();
            session.parts.put(request.partIndex(), request);

            long entries = 0;
            long chars = 0;
            for (Protocol.SyncRequest part : session.parts.values())
            {
                entries += part.clientMeta().size();
                for (Map.Entry<String, Protocol.ClientMeta> entry : part.clientMeta().entrySet())
                {
                    chars += entry.getKey().length() + entry.getValue().hash().length();
                }
            }
            if (entries > Protocol.MAX_META_ENTRIES || chars > Protocol.MAX_ASSEMBLED_CHARS)
            {
                session.clearPartial();
                this.sendProgress(player.getUniqueId(), 0, 0, "aborted:request_too_large");
                return;
            }
            if (session.parts.size() < request.totalParts())
            {
                this.plugin.getLogger().fine("SyncRequest part " + (request.partIndex() + 1) + "/"
                    + request.totalParts() + " from " + player.getName());
                return;
            }

            Map<String, Protocol.ClientMeta> merged = new HashMap<>();
            Protocol.SyncRequest reference = null;
            for (Protocol.SyncRequest part : session.parts.values())
            {
                merged.putAll(part.clientMeta());
                if (reference == null) reference = part;
            }
            full = new Protocol.SyncRequest(merged, reference.partIndex(), reference.totalParts(),
                reference.syncAll(), reference.targetDimension(), reference.silent(), reference.requestId());
            session.clearPartial();
        }
        else
        {
            session.clearPartial();
        }

        long token = session.beginSync();

        PlayerSnapshot snapshot = new PlayerSnapshot(
            player.getUniqueId(),
            player.getName(),
            Dims.xaeroDir(player.getWorld()),
            player.getLocation().getBlockX(),
            player.getLocation().getBlockZ(),
            viewDistanceChunks()
        );

        Protocol.SyncRequest finalRequest = full;
        this.workers.submit(() -> this.runSync(session, snapshot, finalRequest, token, worldId));
    }

    private static int viewDistanceChunks()
    {
        try
        {
            return Math.max(2, Bukkit.getViewDistance());
        }
        catch (Throwable ignored)
        {
            return 10;
        }
    }

    /** Periodic cleanup of partial request assemblies (main thread). */
    public void expirePartialRequests()
    {
        long now = System.currentTimeMillis();
        for (Session session : this.sessions.values())
        {
            if (session.partialTotalParts != -1 && now - session.partialFirstActivity > 20_000L)
            {
                int received = session.parts.size();
                int total = session.partialTotalParts;
                session.clearPartial();
                this.plugin.getLogger().fine("Incomplete SyncRequest from " + session.playerId + " ("
                    + received + "/" + total + " parts), requesting retry");
                this.sendProgress(session.playerId, 0, 0, "aborted:request_partial_timeout");
            }
        }
    }

    public void onQuit(Player player)
    {
        Session session = this.sessions.remove(player.getUniqueId());
        if (session != null) session.cancel();
    }

    public void shutdown()
    {
        for (Session session : this.sessions.values())
        {
            session.cancel();
        }
        this.sessions.clear();
        this.workers.shutdownNow();
    }

    public int trackedSessions()
    {
        return this.sessions.size();
    }

    /** Called on the main thread. Sends the MapSyncer "server installed" notice. */
    public void sendServerInstalled(Player player)
    {
        Config cfg = this.cache.config();
        Protocol.ServerInstalled payload = new Protocol.ServerInstalled(
            cfg.serverVersion,
            this.cache.lastGenerationTimestamp(),
            cfg.autoSyncIntervalMinutes,
            cfg.updateModeOrdinal(),
            cfg.incrementalUpdateIntervalTicks,
            cfg.serverName == null ? "" : cfg.serverName
        );
        try
        {
            player.sendPluginMessage(this.plugin, Protocol.CH_SERVER_INSTALLED, Protocol.encodeServerInstalled(payload));
            this.plugin.getLogger().fine("Sent server_installed to " + player.getName() + " (listening: "
                + player.getListeningPluginChannels() + ")");
        }
        catch (Throwable t)
        {
            this.plugin.getLogger().warning("Could not send server_installed to " + player.getName() + ": " + t);
        }
    }

    /** True when the client announced that it listens on MapSyncer channels. */
    public static boolean clientHasMapSyncer(Player player)
    {
        try
        {
            for (String channel : player.getListeningPluginChannels())
            {
                if (channel != null && channel.startsWith(Protocol.MOD_ID + ":")) return true;
            }
        }
        catch (Throwable ignored)
        {
        }
        return false;
    }

    // ------------------------------------------------------------------ worker side

    private void runSync(Session session, PlayerSnapshot snap, Protocol.SyncRequest request, long token, int worldId)
    {
        UUID pid = snap.playerId();
        Config cfg = this.cache.config();
        try
        {
            Map<String, Protocol.ClientMeta> rawMeta = request.clientMeta();
            boolean waitForClient = cfg.useRegionAck && Protocol.supportsAcknowledgments(rawMeta);
            Map<String, Protocol.ClientMeta> meta = Protocol.normalizeMeta(Protocol.copyWithoutCapability(rawMeta));

            Set<String> requested = new LinkedHashSet<>();
            if (request.syncAll())
            {
                requested.addAll(this.cache.cachedDimensions());
                if (cfg.onDemand)
                {
                    // On-demand mode also serves dimensions that have no cache yet: their regions
                    // are converted around the player as part of this sync.
                    for (MapCacheService.CacheDim dim : this.cache.dimensions()) requested.add(dim.xaeroDir());
                }
            }
            else if (!request.targetDimension().isEmpty())
            {
                requested.add(request.targetDimension());
            }
            else
            {
                for (String key : meta.keySet())
                {
                    int slash = key.indexOf('/');
                    if (slash > 0) requested.add(key.substring(0, slash));
                }
            }

            final int playerRegionX = snap.blockX() >> 9;
            final int playerRegionZ = snap.blockZ() >> 9;
            final int radius = cfg.syncRadiusRegions;
            final long cooldownMs = Math.max(0, cfg.incrementalUpdateCooldownSeconds) * 1000L;
            final long nowMillis = System.currentTimeMillis();

            boolean anyValidDimension = false;
            List<SyncCandidate> candidates = new ArrayList<>();
            for (String dim : requested)
            {
                if (!Dims.safeXaeroFolder(dim)) continue;
                Path dimDir = this.cache.cacheRoot().resolve(dim);
                boolean dirExists = Files.isDirectory(dimDir);
                MapCacheService.CacheDim cacheDim = this.cache.dim(dim);
                if (!dirExists && !(cfg.onDemand && cacheDim != null)) continue;
                anyValidDimension = true;
                if (cfg.onDemand && cacheDim != null)
                {
                    for (MapCacheService.RegionEntry entry : this.cache.regionEntries(cacheDim))
                    {
                        if (!session.isCurrent(token)) return;
                        if (entry.emptyKnown()) continue;
                        int distance = Math.max(Math.abs(entry.regionX() - playerRegionX),
                            Math.abs(entry.regionZ() - playerRegionZ));
                        if (radius > 0 && distance > radius) continue;
                        if (entry.cacheFresh())
                        {
                            long ts = entry.sourceTimestampSeconds();
                            if (ts <= 0L)
                            {
                                try
                                {
                                    ts = Files.getLastModifiedTime(entry.zip()).toMillis() / 1000L;
                                }
                                catch (IOException e)
                                {
                                    continue;
                                }
                            }
                            MapCacheService.CacheRegion region = new MapCacheService.CacheRegion(
                                dim + "/" + entry.regionX() + "_" + entry.regionZ(), dim,
                                entry.regionX(), entry.regionZ(), Integer.MAX_VALUE, entry.zip(), ts);
                            if (this.clientUpToDate(region, meta.get(region.key()))) continue;
                            if (this.recentlySent(region.key(), nowMillis, cooldownMs)) continue;
                            candidates.add(new SyncCandidate(dim, entry.regionX(), entry.regionZ(), distance, region, null));
                        }
                        else
                        {
                            // Not cached (or older than its .mca). It enters the conversion queue
                            // only if it is picked into the nearest batch below, so the map grows
                            // outward from the player in small batches instead of converting the
                            // whole world at once.
                            String key = dim + "/" + entry.regionX() + "_" + entry.regionZ();
                            if (this.recentlySent(key, nowMillis, cooldownMs)) continue;
                            candidates.add(new SyncCandidate(dim, entry.regionX(), entry.regionZ(), distance, null, cacheDim));
                        }
                    }
                }
                else if (dirExists)
                {
                    for (MapCacheService.CacheRegion region : this.cache.regions(dim))
                    {
                        if (!session.isCurrent(token)) return;
                        int distance = Math.max(Math.abs(region.regionX() - playerRegionX),
                            Math.abs(region.regionZ() - playerRegionZ));
                        if (radius > 0 && distance > radius) continue;
                        if (this.clientUpToDate(region, meta.get(region.key()))) continue;
                        if (this.recentlySent(region.key(), nowMillis, cooldownMs)) continue;
                        candidates.add(new SyncCandidate(dim, region.regionX(), region.regionZ(), distance, region, null));
                    }
                }
            }

            if (!anyValidDimension)
            {
                String status = (!request.syncAll() && !request.targetDimension().isEmpty())
                    ? "dim_not_available" : "no_cache";
                this.sendResponse(pid, new Protocol.SyncResponse(worldId, List.of(), true, status));
                return;
            }
            if (candidates.isEmpty())
            {
                this.sendResponse(pid, new Protocol.SyncResponse(worldId, List.of(), true, "uptodate"));
                return;
            }

            candidates.sort((a, b) -> {
                int cmp = Integer.compare(a.distance, b.distance);
                if (cmp != 0) return cmp;
                boolean aCurrent = a.xaeroDir.equals(snap.xaeroDir());
                boolean bCurrent = b.xaeroDir.equals(snap.xaeroDir());
                if (aCurrent != bCurrent) return aCurrent ? -1 : 1;
                cmp = a.xaeroDir.compareTo(b.xaeroDir);
                if (cmp != 0) return cmp;
                cmp = Integer.compare(a.regionX, b.regionX);
                if (cmp != 0) return cmp;
                return Integer.compare(a.regionZ, b.regionZ);
            });

            // Player-centred expansion batch: take the nearest regions that still need work.
            // Each periodic sync advances the outermost ring; conversions are queued only for
            // this batch, so a large world is processed gradually instead of all at once.
            int batchLimit = Math.min(candidates.size(), cfg.expansionBatchRegions);
            List<SyncCandidate> selected = new ArrayList<>(candidates.subList(0, batchLimit));
            int queuedConversions = 0;
            for (SyncCandidate candidate : selected)
            {
                if (candidate.region == null && candidate.targetDim != null)
                {
                    candidate.conversion = this.cache.ensureConverted(
                        candidate.targetDim, candidate.regionX, candidate.regionZ, false, candidate.distance);
                    queuedConversions++;
                }
            }

            boolean hasMoreAfterBatch = candidates.size() > selected.size();
            int totalRegions = selected.size();
            int processed = 0;
            int sentRegions = 0;
            int failedRegions = 0;
            long sentBytes = 0L;
            long batchByteBudget = cfg.expansionBatchKib > 0 ? (long) cfg.expansionBatchKib * 1024L : 0L;
            boolean stopEarly = false;
            this.sendProgress(pid, 0, totalRegions, "Sync started");

            int byteBudget = Math.max(16_384, cfg.maxPacketSize - 1024);
            List<Protocol.ChunkMapData> packet = new ArrayList<>();
            int packetBytes = 0;
            RateLimiter limiter = new RateLimiter(cfg.syncSpeedLimitKbps);

            for (int i = 0; i < totalRegions; i++)
            {
                if (!session.isCurrent(token)) return;
                SyncCandidate candidate = selected.get(i);
                MapCacheService.CacheRegion region = candidate.region;
                if (candidate.conversion != null)
                {
                    MapCacheService.ConversionResult result =
                        this.awaitConversion(session, token, pid, candidate.conversion);
                    if (result == null) return; // session cancelled/superseded
                    if (!result.hasZip())
                    {
                        if (result.outcome() != MapCacheService.ConversionOutcome.EMPTY)
                        {
                            failedRegions++;
                        }
                        processed++;
                        this.sendProgressIfDue(pid, processed, totalRegions);
                        continue;
                    }
                    long ts = result.timestampSeconds();
                    if (ts <= 0L)
                    {
                        try
                        {
                            ts = Files.getLastModifiedTime(result.zip()).toMillis() / 1000L;
                        }
                        catch (IOException e)
                        {
                            failedRegions++;
                            processed++;
                            continue;
                        }
                    }
                    region = new MapCacheService.CacheRegion(
                        candidate.xaeroDir + "/" + candidate.regionX + "_" + candidate.regionZ,
                        candidate.xaeroDir, candidate.regionX, candidate.regionZ,
                        Integer.MAX_VALUE, result.zip(), ts);
                }
                if (region == null)
                {
                    failedRegions++;
                    processed++;
                    continue;
                }

                Protocol.ClientMeta known = meta.get(region.key());
                String hash;
                try
                {
                    hash = this.cache.cachedHash(region.zip());
                }
                catch (Exception e)
                {
                    failedRegions++;
                    processed++;
                    continue;
                }
                if (!shouldTransfer(region, hash, region.timestampSeconds(), known))
                {
                    processed++;
                    this.sendProgressIfDue(pid, processed, totalRegions);
                    continue;
                }

                byte[] data;
                try
                {
                    data = Files.readAllBytes(region.zip());
                }
                catch (IOException e)
                {
                    failedRegions++;
                    processed++;
                    continue;
                }
                if (!HashUtils.isValidRegionZip(data) || data.length > Protocol.MAX_REGION_BYTES)
                {
                    failedRegions++;
                    processed++;
                    continue;
                }
                Protocol.ChunkMapData whole = new Protocol.ChunkMapData(region.regionX(), region.regionZ(),
                    region.xaeroDir(), data, region.timestampSeconds(), region.caveLayer(), 0, 0);
                List<Protocol.ChunkMapData> pieces = Protocol.ChunkMapData.split(whole);
                for (Protocol.ChunkMapData piece : pieces)
                {
                    if (!packet.isEmpty() && (packet.size() >= Protocol.MAX_CHUNKS_PER_PACKET
                        || packetBytes + piece.data().length > byteBudget))
                    {
                        if (!this.flushPacket(session, token, pid, worldId, packet, waitForClient, limiter, null))
                        {
                            return;
                        }
                        packet = new ArrayList<>();
                        packetBytes = 0;
                    }
                    packet.add(piece);
                    packetBytes += piece.data().length;
                }
                processed++;
                sentRegions++;
                this.lastSentMillis.put(region.key(), System.currentTimeMillis());
                sentBytes += data.length;
                if (processed == totalRegions || (processed % 8) == 0)
                {
                    this.sendProgress(pid, processed, totalRegions, "Sending regions " + processed + "/" + totalRegions);
                }

                // With region_ack flow control, send each region as its own packet (unless it is
                // the last one in this batch) so the client's acknowledgement round-trip time
                // reflects its current processing latency. If the client is lagging, stop this
                // batch early; the remaining regions are picked up by the next periodic sync.
                if (waitForClient && !packet.isEmpty() && i + 1 < totalRegions)
                {
                    if (!this.flushPacket(session, token, pid, worldId, packet, true, limiter, null))
                    {
                        return;
                    }
                    packet = new ArrayList<>();
                    packetBytes = 0;
                    if (limiter.isHighLatency() && sentRegions >= 2)
                    {
                        stopEarly = true;
                        break;
                    }
                }
                if (batchByteBudget > 0L && sentBytes >= batchByteBudget)
                {
                    break;
                }
            }

            if (!session.isCurrent(token)) return;
            String finalStatus = failedRegions > 0 ? "partial" : (sentRegions == 0 ? "uptodate" : "ok");
            boolean terminalSent = false;
            if (!packet.isEmpty())
            {
                if (!this.flushPacket(session, token, pid, worldId, packet, waitForClient, limiter, finalStatus))
                {
                    return;
                }
                terminalSent = true;
            }
            if (!terminalSent)
            {
                this.sendResponse(pid, new Protocol.SyncResponse(worldId, List.of(), true, finalStatus));
            }
            this.sendProgress(pid, totalRegions, totalRegions, "completed");
            this.plugin.getLogger().info("Map sync to " + snap.playerName() + ": " + sentRegions + " regions sent, "
                + failedRegions + " failed, " + queuedConversions + " queued for generation, batch "
                + totalRegions + "/" + candidates.size() + (hasMoreAfterBatch ? " (more remain)" : "")
                + (stopEarly ? ", stopped early on high latency" : "") + ", limit="
                + limiter.describe() + " (" + (waitForClient ? "region_ack flow control" : "no ack flow control") + ")");
        }
        catch (Throwable t)
        {
            this.plugin.getLogger().warning("Sync failed for " + snap.playerName() + ": " + t);
            this.plugin.getLogger().log(java.util.logging.Level.FINE, "Sync failure details", t);
            if (session.isCurrent(token))
            {
                this.sendProgress(pid, 0, 0, "aborted:server_error");
            }
        }
    }

    /**
     * Waits for a queued on-demand conversion while keeping the client informed. While waiting
     * the server sends "waiting_for_generation" progress every 10 seconds so the client's 60s
     * first-response timeout does not fire during a throttled conversion.
     *
     * @return the conversion result, or null when this sync was cancelled/superseded
     */
    private MapCacheService.ConversionResult awaitConversion(Session session, long token, UUID pid,
                                                              CompletableFuture<MapCacheService.ConversionResult> future)
    {
        if (!future.isDone())
        {
            this.sendProgress(pid, 0, 0, "waiting_for_generation");
        }
        long lastHeartbeat = System.currentTimeMillis();
        while (true)
        {
            if (!session.isCurrent(token)) return null;
            try
            {
                return future.get(10L, TimeUnit.SECONDS);
            }
            catch (TimeoutException e)
            {
                if (System.currentTimeMillis() - lastHeartbeat >= 10_000L)
                {
                    this.sendProgress(pid, 0, 0, "waiting_for_generation");
                    lastHeartbeat = System.currentTimeMillis();
                }
            }
            catch (CancellationException | ExecutionException e)
            {
                return new MapCacheService.ConversionResult(
                    MapCacheService.ConversionOutcome.FAILED, null, 0L, e.toString());
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    private void sendProgressIfDue(UUID pid, int processed, int total)
    {
        if (processed == total || (processed % 8) == 0)
        {
            this.sendProgress(pid, processed, total, "Sending regions " + processed + "/" + total);
        }
    }

    /**
     * Sends one sync_response packet. When waitForClient is enabled and this is not the final
     * packet, the packet carries ok:region_ack:&lt;id&gt; and this method waits for the matching ack.
     *
     * @return false when the sync was cancelled, timed out or ack state was inconsistent
     */
    private boolean flushPacket(Session session, long token, UUID pid, int worldId,
                                List<Protocol.ChunkMapData> chunks, boolean waitForClient,
                                RateLimiter limiter, String terminalStatus)
    {
        if (!session.isCurrent(token)) return false;
        boolean terminal = terminalStatus != null;
        long ackId = 0;
        CompletableFuture<Long> ackFuture = null;
        if (!terminal && waitForClient)
        {
            ackId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
            ackFuture = session.armAck(ackId);
            if (ackFuture == null)
            {
                if (session.isCurrent(token))
                {
                    this.sendProgress(pid, 0, 0, "aborted:ack_state");
                }
                return false;
            }
        }
        String status = terminal ? terminalStatus
            : (ackId != 0 ? Protocol.responseStatus(ackId) : "ok");
        byte[] payload = Protocol.encodeSyncResponse(
            new Protocol.SyncResponse(worldId, List.copyOf(chunks), terminal, status));
        try
        {
            if (!limiter.acquire(payload.length, session, token))
            {
                return false;
            }
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            return false;
        }

        this.sendRaw(pid, Protocol.CH_SYNC_RESPONSE, payload);

        if (ackId != 0)
        {
            long ackStartedNanos = System.nanoTime();
            try
            {
                ackFuture.get(this.cache.config().ackTimeoutSeconds, TimeUnit.SECONDS);
                limiter.observeAck((System.nanoTime() - ackStartedNanos) / 1_000_000L);
            }
            catch (TimeoutException e)
            {
                boolean current = session.isCurrent(token);
                session.cancel();
                if (current)
                {
                    this.sendProgress(pid, 0, 0, "aborted:ack_timeout");
                }
                return false;
            }
            catch (CancellationException e)
            {
                return false;
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                return false;
            }
            catch (ExecutionException e)
            {
                return false;
            }
        }
        return true;
    }

    private boolean shouldTransfer(MapCacheService.CacheRegion region, String serverHash, long serverTimestamp,
                                   Protocol.ClientMeta clientMeta)
    {
        if (clientMeta == null) return true;
        String clientHash = clientMeta.hash();
        if (!HashUtils.isValidHash(clientHash)) return true;
        if (serverHash.equals(clientHash)) return false;
        // Full resync mode: send whenever the hashes differ, even if the client's recorded
        // timestamp is newer (the client may have its own or an older server-derived copy).
        if (this.forceResync) return true;
        // Regions that the old converter had touched must be replaced by the corrected version
        // whenever the client's copy differs, regardless of its timestamp or exact old hash.
        if (this.cache.isLegacyRegion(region.xaeroDir(), region.regionX(), region.regionZ())) return true;
        // Old converter output must be replaced by the corrected map even if the client's
        // recorded timestamp is newer (the corrected timestamp is the source .mca time).
        if (this.cache.isLegacyClientHash(clientHash)) return true;
        if (clientMeta.timestampSeconds() >= serverTimestamp) return false;
        return true;
    }

    private boolean recentlySent(String regionKey, long nowMillis, long cooldownMs)
    {
        if (cooldownMs <= 0L) return false;
        Long last = this.lastSentMillis.get(regionKey);
        return last != null && nowMillis - last < cooldownMs;
    }

    /**
     * Cheap pre-selection check: true when the client already has this region (matching hash or a
     * timestamp at least as new as the cache zip). Such regions are not counted against the
     * expansion batch, so the outer ring keeps advancing on every periodic sync.
     */
    private boolean clientUpToDate(MapCacheService.CacheRegion region, Protocol.ClientMeta known)
    {
        if (known == null) return false;
        if (!HashUtils.isValidHash(known.hash())) return false;
        String hash = this.cache.cachedHash(region.zip());
        if (hash != null && hash.equals(known.hash())) return true;
        if (this.forceResync) return false;
        if (this.cache.isLegacyRegion(region.xaeroDir(), region.regionX(), region.regionZ())) return false;
        if (this.cache.isLegacyClientHash(known.hash())) return false;
        return known.timestampSeconds() >= region.timestampSeconds();
    }

    // ------------------------------------------------------------------ sending helpers

    private void sendResponse(UUID pid, Protocol.SyncResponse response)
    {
        this.sendRaw(pid, Protocol.CH_SYNC_RESPONSE, Protocol.encodeSyncResponse(response));
    }

    private void sendProgress(UUID pid, int processed, int total, String status)
    {
        this.sendRaw(pid, Protocol.CH_SYNC_PROGRESS,
            Protocol.encodeSyncProgress(new Protocol.SyncProgress(processed, total, status)));
    }

    private void sendRaw(UUID pid, String channel, byte[] payload)
    {
        Bukkit.getScheduler().runTask(this.plugin, () -> {
            Player player = Bukkit.getPlayer(pid);
            if (player == null || !player.isOnline()) return;
            try
            {
                player.sendPluginMessage(this.plugin, channel, payload);
            }
            catch (Throwable t)
            {
                this.plugin.getLogger().warning("Unable to send " + channel + " to " + player.getName() + ": " + t);
            }
        });
    }

    /**
     * Per-player bandwidth limiter for outgoing region data. It adapts to the observed
     * acknowledgement round-trip time: high latency halves the rate (down to 256 KiB/s), low
     * latency raises it by 25% up to the configured limit (or 8192 KiB/s when the config says 0).
     */
    private static final class RateLimiter
    {
        private static final long ADAPTIVE_CAP_BYTES = 8192L * 1024L;

        private final long capBytesPerSecond;
        private volatile long bytesPerSecond;
        private volatile long lastRttMillis;
        private long cycleStartMillis;
        private long bytesInCycle;

        RateLimiter(long kilobytesPerSecond)
        {
            long configured = Math.max(0L, kilobytesPerSecond) * 1024L;
            // 0 used to mean "unlimited"; with adaptive pacing the rate still starts at 8 MiB/s
            // so it can back off on high latency and recover when the link is healthy again.
            this.capBytesPerSecond = configured > 0L ? configured : ADAPTIVE_CAP_BYTES;
            this.bytesPerSecond = this.capBytesPerSecond;
        }

        /** Called after each acknowledged packet. */
        void observeAck(long rttMillis)
        {
            if (rttMillis <= 0L) return;
            this.lastRttMillis = rttMillis;
            this.bytesPerSecond = AdaptivePolicy.rateAfterAck(this.bytesPerSecond, this.capBytesPerSecond, rttMillis);
        }

        /** True when the latest acknowledged packet took too long on the client/network side. */
        boolean isHighLatency()
        {
            return AdaptivePolicy.isHighLatency(this.lastRttMillis);
        }

        String describe()
        {
            return (this.bytesPerSecond / 1024L) + " KiB/s";
        }

        boolean acquire(int bytes, Session session, long token) throws InterruptedException
        {
            long limit = this.bytesPerSecond;
            if (limit <= 0L)
            {
                return session.isCurrent(token);
            }
            long now = System.currentTimeMillis();
            if (this.cycleStartMillis == 0L) this.cycleStartMillis = now;
            this.bytesInCycle += bytes;
            long elapsed = now - this.cycleStartMillis;
            long expected = this.bytesInCycle * 1000L / limit;
            if (elapsed >= expected)
            {
                this.cycleStartMillis = now;
                this.bytesInCycle = 0L;
                return session.isCurrent(token);
            }
            long waitMillis = expected - elapsed;
            long end = now + waitMillis;
            while (System.currentTimeMillis() < end)
            {
                if (!session.isCurrent(token)) return false;
                long remaining = end - System.currentTimeMillis();
                if (remaining <= 0L) break;
                Thread.sleep(Math.min(100L, remaining));
            }
            this.cycleStartMillis = System.currentTimeMillis();
            this.bytesInCycle = 0L;
            return session.isCurrent(token);
        }
    }
}
