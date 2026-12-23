package com.yunshu.xms;

import com.mapsyncer.mca.DimensionTypeInfo;
import com.mapsyncer.mca.LightMode;
import com.mapsyncer.mca.RegionConverterStandalone;
import com.mapsyncer.mca.RegionConverterStandalone.CaveModeParams;
import com.mapsyncer.mca.RegionConverterStandalone.ConvertedRegion;
import com.mapsyncer.server.XaeroWriter;
import com.mapsyncer.util.HashUtils;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts vanilla region files (.mca) into Xaero World Map region zips and keeps them in
 * a cache directory that the sync service can serve.
 *
 * <p>The conversion itself is the pure-Java MCA to Xaero converter from MapSyncer
 * (libs/core: com.mapsyncer.mca, XaeroWriter). This class supplies the Paper/Bukkit side:
 * world discovery, region file scanning, a priority conversion queue, adaptive pacing and
 * progress reporting.</p>
 *
 * <p>All conversions go through a shared queue served by a fixed pool of daemon worker threads.
 * {@link AdaptiveThrottle} limits how many workers may be active at once and inserts a rest delay
 * between conversions when the server TPS drops / MSPT rises. Conversion requests can come from
 * the background generation run ({@link #generateAsync}) or on demand from a client sync
 * ({@link #ensureConverted}); duplicate requests for the same region share one conversion.</p>
 */
public final class MapCacheService
{
    private static final Pattern MCA_NAME = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    private static final Pattern ZIP_NAME = Pattern.compile("(-?\\d+)_(-?\\d+)\\.zip");
    private static final Pattern CAVES_PATH = Pattern.compile("caves/(-?\\d+)/.*");
    private static final int CONVERSION_WORKERS = 8;

    public record CacheDim(String xaeroDir, String worldName, String dimensionId, Path regionDir,
                           Path cacheDir, DimensionTypeInfo typeInfo)
    {
        public Path zipFor(int regionX, int regionZ)
        {
            return this.cacheDir.resolve(regionX + "_" + regionZ + ".zip");
        }
    }

    public record CacheRegion(String key, String xaeroDir, int regionX, int regionZ, int caveLayer,
                              Path zip, long timestampSeconds)
    {
        public boolean isSurfaceLayer()
        {
            return this.caveLayer == Integer.MAX_VALUE;
        }
    }

    public enum ConversionOutcome { SUCCESS, SKIPPED, EMPTY, FAILED }

    public record ConversionResult(ConversionOutcome outcome, Path zip, long timestampSeconds, String error)
    {
        public boolean hasZip()
        {
            return this.zip != null && (this.outcome == ConversionOutcome.SUCCESS || this.outcome == ConversionOutcome.SKIPPED);
        }
    }

    /**
     * A region file that exists on disk, with its cache state. {@code sourceTimestampSeconds} is
     * the source .mca last-modified time: it is the timestamp sent to clients (like MapSyncer's
     * own server), not the cache zip creation time, so server data never overrides a newer map
     * the client rendered while walking around.
     */
    public record RegionEntry(int regionX, int regionZ, Path mca, Path zip, boolean cacheFresh,
                              boolean emptyKnown, long sourceTimestampSeconds) {}

    private record Job(CacheDim dim, int regionX, int regionZ) {}

    private static final class ConversionTask implements Comparable<ConversionTask>
    {
        final CacheDim dim;
        final int regionX;
        final int regionZ;
        final Path mca;
        final Path zip;
        final boolean force;
        final int priority;
        final long seq;
        final String key;
        final CompletableFuture<ConversionResult> future = new CompletableFuture<>();

        ConversionTask(CacheDim dim, int regionX, int regionZ, boolean force, int priority, long seq)
        {
            this.dim = dim;
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.mca = dim.regionDir().resolve("r." + regionX + "." + regionZ + ".mca");
            this.zip = dim.zipFor(regionX, regionZ);
            this.force = force;
            this.priority = priority;
            this.seq = seq;
            this.key = dim.xaeroDir() + "|" + regionX + "_" + regionZ;
        }

        @Override
        public int compareTo(ConversionTask other)
        {
            int cmp = Integer.compare(this.priority, other.priority);
            if (cmp != 0) return cmp;
            return Long.compare(this.seq, other.seq);
        }
    }

    private final XmsPlugin plugin;
    private final AdaptiveThrottle throttle;
    private final BlockingQueue<ConversionTask> conversionQueue = new PriorityBlockingQueue<>();
    private final Map<String, ConversionTask> pendingConversions = new ConcurrentHashMap<>();
    /** Region files already found to contain no map data, keyed by dimension+coords, valued by mca mtime. */
    private final Map<String, Long> emptyRegions = new ConcurrentHashMap<>();
    private record CachedHash(long mtimeMillis, long sizeBytes, String hash) {}
    private final Map<String, CachedHash> hashCache = new ConcurrentHashMap<>();
    /** CRC32 hashes of region zips produced by the old (1.2.0 and earlier) buggy converter. */
    private final Set<String> legacyClientHashes = ConcurrentHashMap.newKeySet();
    /**
     * Region keys ({@code xaeroDir/rx_rz}) that the old converter converted and synced at least once.
     * Clients may hold a version of these regions whose hash is no longer in the legacy hash list
     * (for example because Xaero re-saved the region after merging local chunks, or because an
     * earlier server cache version was received). Those regions are force-refreshed once, so the
     * corrected conversion replaces the old polluted map even when the client timestamp is newer.
     */
    private final Set<String> legacyRegions = ConcurrentHashMap.newKeySet();
    private final List<Thread> conversionWorkers = new ArrayList<>();
    private final AtomicLong taskSequence = new AtomicLong();

    private volatile Config config;
    private volatile Path cacheRoot;
    private final Map<String, CacheDim> dims = new ConcurrentHashMap<>();
    private volatile boolean shutdown;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger total = new AtomicInteger();
    private final AtomicInteger done = new AtomicInteger();
    private final AtomicInteger converted = new AtomicInteger();
    private final AtomicInteger upToDate = new AtomicInteger();
    private final AtomicInteger empty = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    private volatile long startedAt;
    private volatile long finishedAt;
    private volatile String lastSummary = "no generation run yet";

    private volatile long lastGenerationTimestampSeconds = 0L;

    public MapCacheService(XmsPlugin plugin)
    {
        this.plugin = plugin;
        this.config = plugin.xmsConfig();
        this.cacheRoot = this.config.cacheDir;
        this.loadLegacyHashes();
        this.throttle = new AdaptiveThrottle(plugin);
        this.reload();
        this.startWorkers();
    }

    public Config config()
    {
        return this.config;
    }

    public AdaptiveThrottle throttle()
    {
        return this.throttle;
    }

    /**
     * Loads the hashes of old buggy-server zips (from legacy-client-hashes.txt and any preserved
     * server_map_cache_legacy* folders). Clients still reporting one of those hashes are sent the
     * corrected region even when their timestamp is newer, which repairs maps that were
     * overwritten by the old converter. Client-rendered maps that were never produced by this
     * plugin are not affected and stay protected by the timestamp rule.
     */
    private void loadLegacyHashes()
    {
        Path dataDir = this.plugin.getDataFolder().toPath();
        Path file = dataDir.resolve("legacy-client-hashes.txt");
        Path regionsFile = dataDir.resolve("legacy-regions.txt");
        if (Files.isRegularFile(file))
        {
            try
            {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8))
                {
                    String value = line.trim();
                    if (HashUtils.isValidHash(value)) this.legacyClientHashes.add(value);
                }
            }
            catch (IOException e)
            {
                this.plugin.getLogger().warning("Unable to read legacy-client-hashes.txt: " + e.getMessage());
            }
        }
        if (Files.isRegularFile(regionsFile))
        {
            try
            {
                for (String line : Files.readAllLines(regionsFile, StandardCharsets.UTF_8))
                {
                    String value = line.trim();
                    if (!value.isEmpty()) this.legacyRegions.add(value);
                }
            }
            catch (IOException e)
            {
                this.plugin.getLogger().warning("Unable to read legacy-regions.txt: " + e.getMessage());
            }
        }
        if (Files.isDirectory(dataDir))
        {
            try (var dirs = Files.list(dataDir))
            {
                dirs.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("server_map_cache_legacy"))
                    .forEach(dir -> {
                        try (var stream = Files.walk(dir))
                        {
                            stream.filter(Files::isRegularFile)
                                .filter(p -> p.getFileName().toString().endsWith(".zip"))
                                .forEach(zip -> {
                                    String hash = HashUtils.computeFileHash(zip);
                                    if (HashUtils.isValidHash(hash)) this.legacyClientHashes.add(hash);
                                    try
                                    {
                                        String relative = dir.relativize(zip).toString().replace('\\', '/');
                                        if (relative.endsWith(".zip"))
                                        {
                                            this.legacyRegions.add(relative.substring(0, relative.length() - 4));
                                        }
                                    }
                                    catch (IllegalArgumentException ignored)
                                    {
                                    }
                                });
                        }
                        catch (IOException ignored)
                        {
                        }
                    });
            }
            catch (IOException ignored)
            {
            }
        }
        if (!this.legacyClientHashes.isEmpty())
        {
            try
            {
                Files.write(file, this.legacyClientHashes, StandardCharsets.UTF_8);
            }
            catch (IOException e)
            {
                this.plugin.getLogger().warning("Unable to write legacy-client-hashes.txt: " + e.getMessage());
            }
            this.plugin.getLogger().info("Tracking " + this.legacyClientHashes.size()
                + " legacy client hash(es) so maps from the old converter can be repaired.");
        }
        if (!this.legacyRegions.isEmpty())
        {
            try
            {
                Files.write(regionsFile, this.legacyRegions, StandardCharsets.UTF_8);
            }
            catch (IOException e)
            {
                this.plugin.getLogger().warning("Unable to write legacy-regions.txt: " + e.getMessage());
            }
            this.plugin.getLogger().info("Tracking " + this.legacyRegions.size()
                + " legacy region(s) for coordinate-based repair.");
        }
    }

    /** True when this hash was produced by the old 1.2.0-and-earlier converter. */
    public boolean isLegacyClientHash(String hash)
    {
        return hash != null && this.legacyClientHashes.contains(hash);
    }

    /** True when the old converter had converted this region at least once. */
    public boolean isLegacyRegion(String xaeroDir, int regionX, int regionZ)
    {
        return xaeroDir != null && this.legacyRegions.contains(xaeroDir + "/" + regionX + "_" + regionZ);
    }

    /** Number of region conversions queued or running right now. */
    public int pendingConversions()
    {
        return this.pendingConversions.size();
    }

    private static String regionKey(CacheDim dim, int regionX, int regionZ)
    {
        return dim.xaeroDir() + "|" + regionX + "_" + regionZ;
    }

    private static long mcaMtime(Path mca)
    {
        try
        {
            return Files.getLastModifiedTime(mca).toMillis();
        }
        catch (IOException e)
        {
            return -1L;
        }
    }

    /**
     * CRC32 cache for region zips. Sync compares every cached region against the client's
     * metadata on periodic syncs, so re-hashing unchanged files would be wasted disk I/O.
     */
    public String cachedHash(Path zip)
    {
        if (zip == null) return HashUtils.computeFileHash(null);
        try
        {
            if (!Files.isRegularFile(zip)) return HashUtils.computeFileHash(zip);
            long mtime = Files.getLastModifiedTime(zip).toMillis();
            long size = Files.size(zip);
            String pathKey = zip.toAbsolutePath().toString();
            CachedHash cached = this.hashCache.get(pathKey);
            if (cached != null && cached.mtimeMillis == mtime && cached.sizeBytes == size)
            {
                return cached.hash;
            }
            String hash = HashUtils.computeFileHash(zip);
            if (HashUtils.isValidHash(hash))
            {
                this.hashCache.put(pathKey, new CachedHash(mtime, size, hash));
            }
            return hash;
        }
        catch (IOException e)
        {
            return HashUtils.computeFileHash(zip);
        }
    }

    private void startWorkers()
    {
        for (int i = 0; i < CONVERSION_WORKERS; i++)
        {
            Thread worker = new Thread(this::workerLoop, "xms-convert-worker-" + (i + 1));
            worker.setDaemon(true);
            worker.start();
            this.conversionWorkers.add(worker);
        }
    }

    /** Stops conversion workers and cancels queued conversions (called on plugin disable). */
    public void shutdown()
    {
        this.shutdown = true;
        for (Thread worker : this.conversionWorkers) worker.interrupt();
        this.conversionWorkers.clear();
        ConversionTask task;
        while ((task = this.conversionQueue.poll()) != null)
        {
            this.pendingConversions.remove(task.key, task);
            task.future.cancel(false);
        }
    }

    /** Re-reads config and rediscovers configured worlds. */
    public synchronized void reload()
    {
        Config cfg = this.plugin.xmsConfig();
        this.config = cfg;
        this.cacheRoot = cfg.cacheDir;
        this.throttle.configure(cfg.adaptiveThrottle, cfg.maxConcurrentConversions);
        this.dims.clear();

        for (World world : Bukkit.getWorlds())
        {
            if (!cfg.acceptsWorld(world.getName())) continue;
            Path regionDir = Dims.regionDir(world);
            if (regionDir == null)
            {
                this.plugin.getLogger().warning("No region directory found for world '" + world.getName()
                    + "' (" + world.getKey() + "); it will not be served.");
                continue;
            }
            String xaeroDir = Dims.xaeroDir(world);
            if (!Dims.safeXaeroFolder(xaeroDir))
            {
                this.plugin.getLogger().warning("Skipping world '" + world.getName() + "': unsafe Xaero folder name " + xaeroDir);
                continue;
            }
            CacheDim previous = this.dims.putIfAbsent(xaeroDir, new CacheDim(
                xaeroDir, world.getName(), Dims.serverDimensionId(world), regionDir,
                this.cacheRoot.resolve(xaeroDir), Dims.typeInfo(world)));
            if (previous != null)
            {
                this.plugin.getLogger().fine("World '" + world.getName() + "' maps to the same Xaero dimension as '"
                    + previous.worldName() + "' (" + xaeroDir + "), keeping the first one.");
            }
        }
        this.refreshGenerationTimestamp();
    }

    public Path cacheRoot()
    {
        return this.cacheRoot;
    }

    public Collection<CacheDim> dimensions()
    {
        return this.dims.values();
    }

    public CacheDim dim(String xaeroDir)
    {
        return this.dims.get(xaeroDir);
    }

    /** Top-level dimension folders that currently exist in the cache (used for syncAll). */
    public List<String> cachedDimensions()
    {
        List<String> result = new ArrayList<>();
        Path root = this.cacheRoot;
        if (root != null && Files.isDirectory(root))
        {
            try (var stream = Files.list(root))
            {
                stream.filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(Dims::safeXaeroFolder)
                    .sorted()
                    .forEach(result::add);
            }
            catch (IOException e)
            {
                this.plugin.getLogger().warning("Unable to list cache directory " + root + ": " + e.getMessage());
            }
        }
        return result;
    }

    public boolean isCachedDimension(String xaeroDir)
    {
        if (xaeroDir == null || !Dims.safeXaeroFolder(xaeroDir)) return false;
        Path directory = this.cacheRoot.resolve(xaeroDir);
        return Files.isDirectory(directory);
    }

    public int worldId()
    {
        return Dims.readWorldId(this.config.worldId);
    }

    /** Lists all region zips currently in the cache for a dimension (no disk reads beyond directory listing). */
    public List<CacheRegion> regions(String xaeroDir)
    {
        List<CacheRegion> result = new ArrayList<>();
        if (xaeroDir == null || !Dims.safeXaeroFolder(xaeroDir)) return result;
        Path dimDir = this.cacheRoot.resolve(xaeroDir).normalize();
        if (!dimDir.startsWith(this.cacheRoot.normalize()) || !Files.isDirectory(dimDir)) return result;
        try (var stream = Files.walk(dimDir))
        {
            stream.filter(Files::isRegularFile)
                .filter(p -> p.getFileName().toString().endsWith(".zip"))
                .forEach(zip -> {
                    Path relative = dimDir.relativize(zip);
                    String rel = relative.toString().replace('\\', '/');
                    if (!rel.endsWith(".zip")) return;
                    String noExt = rel.substring(0, rel.length() - 4);
                    int caveLayer = Integer.MAX_VALUE;
                    Matcher caves = CAVES_PATH.matcher(noExt);
                    if (caves.matches()) caveLayer = Integer.parseInt(caves.group(1));
                    String fileName = zip.getFileName().toString();
                    Matcher name = ZIP_NAME.matcher(fileName);
                    if (!name.matches()) return;
                    int rx;
                    int rz;
                    try
                    {
                        rx = Integer.parseInt(name.group(1));
                        rz = Integer.parseInt(name.group(2));
                    }
                    catch (NumberFormatException e)
                    {
                        return;
                    }
                    long ts;
                    try
                    {
                        ts = Files.getLastModifiedTime(zip).toMillis() / 1000L;
                    }
                    catch (IOException e)
                    {
                        return;
                    }
                    CacheDim dimForTs = this.dims.get(xaeroDir);
                    if (dimForTs != null)
                    {
                        Path mca = dimForTs.regionDir().resolve("r." + rx + "." + rz + ".mca");
                        try
                        {
                            if (Files.isRegularFile(mca))
                            {
                                // Protocol timestamp is the source region file time, not the cache zip time.
                                ts = Files.getLastModifiedTime(mca).toMillis() / 1000L;
                            }
                        }
                        catch (IOException ignored)
                        {
                        }
                    }
                    String key = xaeroDir + "/" + noExt;
                    result.add(new CacheRegion(key, xaeroDir, rx, rz, caveLayer, zip, ts));
                });
        }
        catch (IOException e)
        {
            this.plugin.getLogger().warning("Unable to scan cache for " + xaeroDir + ": " + e.getMessage());
        }
        return result;
    }

    /**
     * Scans the world region directory of a dimension and returns every region file with its cache
     * freshness (zip exists and is not older than the .mca). Used by on-demand sync conversion.
     */
    public List<RegionEntry> regionEntries(CacheDim dim)
    {
        List<RegionEntry> result = new ArrayList<>();
        if (dim == null) return result;
        Path regionDir = dim.regionDir();
        if (regionDir == null || !Files.isDirectory(regionDir)) return result;
        try (var stream = Files.list(regionDir))
        {
            stream.filter(Files::isRegularFile).forEach(mca -> {
                Matcher matcher = MCA_NAME.matcher(mca.getFileName().toString());
                if (!matcher.matches()) return;
                int rx;
                int rz;
                try
                {
                    rx = Integer.parseInt(matcher.group(1));
                    rz = Integer.parseInt(matcher.group(2));
                }
                catch (NumberFormatException e)
                {
                    return;
                }
                Path zip = dim.zipFor(rx, rz);
                long mtime = -1L;
                try
                {
                    mtime = Files.getLastModifiedTime(mca).toMillis();
                }
                catch (IOException ignored)
                {
                }
                boolean fresh = false;
                try
                {
                    fresh = mtime >= 0L && Files.isRegularFile(zip)
                        && Files.getLastModifiedTime(zip).toMillis() >= mtime;
                }
                catch (IOException ignored)
                {
                }
                boolean emptyKnown = !fresh && mtime > 0L
                    && Long.valueOf(mtime).equals(this.emptyRegions.get(regionKey(dim, rx, rz)));
                long sourceTs = mtime > 0L ? mtime / 1000L : 0L;
                result.add(new RegionEntry(rx, rz, mca, zip, fresh, emptyKnown, sourceTs));
            });
        }
        catch (IOException e)
        {
            this.plugin.getLogger().warning("Unable to scan region files in " + regionDir + ": " + e.getMessage());
        }
        return result;
    }

    /**
     * Queues (or joins) a conversion of one region. Lower {@code priority} values run first
     * (on-demand sync passes the distance to the player's region). Duplicate requests while the
     * same region is queued/running return the existing future.
     */
    public CompletableFuture<ConversionResult> ensureConverted(CacheDim dim, int regionX, int regionZ,
                                                               boolean force, int priority)
    {
        if (dim == null || this.shutdown)
        {
            return CompletableFuture.completedFuture(
                new ConversionResult(ConversionOutcome.FAILED, null, 0L, "conversion queue is stopped"));
        }
        ConversionTask task = new ConversionTask(dim, regionX, regionZ, force, priority, this.taskSequence.incrementAndGet());
        ConversionTask existing = this.pendingConversions.putIfAbsent(task.key, task);
        if (existing != null) return existing.future;
        this.conversionQueue.add(task);
        return task.future;
    }

    private void workerLoop()
    {
        while (!this.shutdown)
        {
            ConversionTask task;
            try
            {
                task = this.conversionQueue.take();
            }
            catch (InterruptedException e)
            {
                if (this.shutdown) return;
                Thread.currentThread().interrupt();
                return;
            }
            if (task.future.isDone() || this.shutdown)
            {
                this.pendingConversions.remove(task.key, task);
                continue;
            }
            try
            {
                this.throttle.acquire();
            }
            catch (InterruptedException e)
            {
                if (this.shutdown)
                {
                    this.pendingConversions.remove(task.key, task);
                    task.future.cancel(false);
                    return;
                }
                this.conversionQueue.add(task);
                continue;
            }
            try
            {
                ConversionResult result = this.doConvert(task);
                task.future.complete(result);
            }
            catch (Throwable t)
            {
                task.future.complete(new ConversionResult(ConversionOutcome.FAILED, null, 0L, t.toString()));
            }
            finally
            {
                this.throttle.release();
                this.pendingConversions.remove(task.key, task);
            }
            if (this.shutdown) continue;
            long delay = this.throttle.pacingDelayMillis();
            if (delay > 0L)
            {
                try
                {
                    Thread.sleep(delay);
                }
                catch (InterruptedException e)
                {
                    // Shutdown or reload: re-check the loop condition and continue.
                }
            }
        }
    }

    private ConversionResult doConvert(ConversionTask task)
    {
        CacheDim dim = task.dim;
        long mcaMtime = mcaMtime(task.mca);
        long sourceTs = mcaMtime > 0L ? mcaMtime / 1000L : 0L;
        String key = regionKey(dim, task.regionX, task.regionZ);
        try
        {
            if (!Files.isRegularFile(task.mca))
            {
                return new ConversionResult(ConversionOutcome.FAILED, null, 0L, "region file missing: " + task.mca);
            }
            if (!task.force)
            {
                if (Files.isRegularFile(task.zip)
                    && Files.getLastModifiedTime(task.zip).toMillis() >= Files.getLastModifiedTime(task.mca).toMillis())
                {
                    this.emptyRegions.remove(key);
                    return new ConversionResult(ConversionOutcome.SKIPPED, task.zip, sourceTs, null);
                }
            }
            ConvertedRegion region = RegionConverterStandalone.convertRegion(
                task.mca, task.regionX, task.regionZ, dim.typeInfo(),
                LightMode.SURFACE, CaveModeParams.NONE, BukkitBlockLookup.INSTANCE);
            if (region == null)
            {
                return new ConversionResult(ConversionOutcome.FAILED, null, 0L, "converter returned null");
            }
            if (region.xaeroData().length == 0)
            {
                if (mcaMtime > 0L) this.emptyRegions.put(key, mcaMtime);
                return new ConversionResult(ConversionOutcome.EMPTY, null, 0L, null);
            }
            XaeroWriter.RegionWriteResult written = XaeroWriter.writeRegionFile(dim.cacheDir(), region);
            this.emptyRegions.remove(key);
            long ts = 0L;
            try
            {
                ts = Files.getLastModifiedTime(written.path()).toMillis() / 1000L;
            }
            catch (IOException ignored)
            {
            }
            if (ts > 0L)
            {
                this.lastGenerationTimestampSeconds = Math.max(this.lastGenerationTimestampSeconds, ts);
            }
            return new ConversionResult(ConversionOutcome.SUCCESS, written.path(),
                sourceTs > 0L ? sourceTs : ts, null);
        }
        catch (Throwable t)
        {
            this.plugin.getLogger().warning("Failed to convert " + task.mca + ": " + t);
            this.plugin.getLogger().log(java.util.logging.Level.FINE, "Conversion failure details for " + task.mca, t);
            return new ConversionResult(ConversionOutcome.FAILED, null, 0L, t.toString());
        }
    }

    public long lastGenerationTimestamp()
    {
        return this.lastGenerationTimestampSeconds;
    }

    public void refreshGenerationTimestamp()
    {
        long latest = 0L;
        Path root = this.cacheRoot;
        if (root != null && Files.isDirectory(root))
        {
            try (var stream = Files.walk(root))
            {
                List<Path> zips = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".zip")).toList();
                for (Path zip : zips)
                {
                    try
                    {
                        latest = Math.max(latest, Files.getLastModifiedTime(zip).toMillis() / 1000L);
                    }
                    catch (IOException ignored)
                    {
                    }
                }
            }
            catch (IOException ignored)
            {
            }
        }
        this.lastGenerationTimestampSeconds = latest;
    }

    public boolean isRunning()
    {
        return this.running.get();
    }

    public String progressLine()
    {
        if (!this.running.get())
        {
            return this.lastSummary;
        }
        long elapsed = Math.max(0L, (System.currentTimeMillis() - this.startedAt) / 1000L);
        return "converting " + this.done.get() + "/" + this.total.get() + " regions ("
            + this.converted.get() + " converted, " + this.empty.get() + " empty, "
            + this.failed.get() + " failed, " + elapsed + "s)";
    }

    public int cacheZipCount()
    {
        int count = 0;
        for (String dim : this.cachedDimensions()) count += this.regions(dim).size();
        return count;
    }

    private static boolean matchesTarget(CacheDim dim, String target)
    {
        if (target == null || target.equalsIgnoreCase("all") || target.equals("*")) return true;
        return dim.worldName().equalsIgnoreCase(target) || dim.xaeroDir().equalsIgnoreCase(target)
            || dim.dimensionId().equalsIgnoreCase(target);
    }

    /**
     * Starts an asynchronous generation run over every configured region in range.
     *
     * @param target "all" / "*" for every configured world, or a world name to convert just that world
     * @param force  reconvert even when the cache zip is newer than the region file
     * @param reply  optional callback (run on the server thread) receiving a one-line summary
     * @return false when a run is already active
     */
    public boolean generateAsync(String target, boolean force, Consumer<String> reply)
    {
        if (!this.running.compareAndSet(false, true))
        {
            return false;
        }

        List<Job> jobs = new ArrayList<>();
        int scanned = 0;
        int radius = this.config.maxRegionRadius;
        for (CacheDim dim : this.dims.values())
        {
            if (!matchesTarget(dim, target)) continue;
            for (RegionEntry entry : this.regionEntries(dim))
            {
                if (radius > 0 && (Math.abs(entry.regionX()) > radius || Math.abs(entry.regionZ()) > radius)) continue;
                scanned++;
                if (!force && (entry.cacheFresh() || entry.emptyKnown())) continue;
                jobs.add(new Job(dim, entry.regionX(), entry.regionZ()));
            }
        }

        this.total.set(jobs.size());
        this.done.set(0);
        this.converted.set(0);
        this.upToDate.set(0);
        this.empty.set(0);
        this.failed.set(0);
        this.startedAt = System.currentTimeMillis();
        this.finishedAt = 0L;

        if (jobs.isEmpty())
        {
            this.running.set(false);
            String message = "Nothing to convert (" + scanned + " region files scanned, cache is up to date).";
            this.lastSummary = message;
            this.refreshGenerationTimestamp();
            if (reply != null)
            {
                Bukkit.getScheduler().runTask(this.plugin, () -> reply.accept(message));
            }
            return true;
        }

        List<CompletableFuture<ConversionResult>> futures = new ArrayList<>(jobs.size());
        for (Job job : jobs)
        {
            CompletableFuture<ConversionResult> future =
                this.ensureConverted(job.dim, job.regionX, job.regionZ, force, 0);
            futures.add(future.whenComplete((result, error) -> {
                this.done.incrementAndGet();
                if (error != null || result == null)
                {
                    this.failed.incrementAndGet();
                    return;
                }
                switch (result.outcome())
                {
                    case SUCCESS: this.converted.incrementAndGet(); break;
                    case SKIPPED: this.upToDate.incrementAndGet(); break;
                    case EMPTY: this.empty.incrementAndGet(); break;
                    default: this.failed.incrementAndGet(); break;
                }
            }));
        }

        Thread orchestrator = new Thread(() -> {
            try
            {
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            }
            catch (Exception ignored)
            {
            }
            this.finishGeneration(jobs.size(), reply);
        }, "xms-convert");
        orchestrator.setDaemon(true);
        orchestrator.start();
        return true;
    }

    private void finishGeneration(int queued, Consumer<String> reply)
    {
        this.refreshGenerationTimestamp();
        this.finishedAt = System.currentTimeMillis();
        long seconds = Math.max(0L, (this.finishedAt - this.startedAt) / 1000L);
        String summary = "Generation finished: " + this.converted.get() + " converted, " + this.empty.get()
            + " empty, " + this.failed.get() + " failed, " + queued
            + " queued, " + seconds + "s. Cache: " + this.cacheZipCount() + " regions, last generation timestamp "
            + this.lastGenerationTimestampSeconds + "s.";
        this.lastSummary = summary;
        this.plugin.getLogger().info(summary);
        this.running.set(false);

        if (reply != null)
        {
            Bukkit.getScheduler().runTask(this.plugin, () -> reply.accept(summary));
        }
    }
}
