package com.yunshu.xms;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MapSyncer wire protocol (v1.0.5) used by the Fabric/Forge/NeoForge client mod to receive
 * Xaero World Map regions from a server.
 *
 * <p>Channel ids are {@code mapsyncer:sync_request}, {@code mapsyncer:sync_response},
 * {@code mapsyncer:sync_progress} and {@code mapsyncer:server_installed}. Payload bytes are
 * FriendlyByteBuf encodings (plus prefix VarInt strings/byte arrays), without the channel id.
 * This mirrors {@code FabricPayloadAdapters} and the *WireCodec classes of
 * MapSyncer-for-XaeroWorldmap (RuoChennn/MapSyncer-for-XaeroWorldmap).</p>
 */
public final class Protocol
{
    private Protocol() {}

    public static final String MOD_ID = "mapsyncer";
    public static final String CH_SYNC_REQUEST = "mapsyncer:sync_request";
    public static final String CH_SYNC_RESPONSE = "mapsyncer:sync_response";
    public static final String CH_SYNC_PROGRESS = "mapsyncer:sync_progress";
    public static final String CH_SERVER_INSTALLED = "mapsyncer:server_installed";

    /** Client capability marker put into the sync request metadata map. */
    public static final String CAPABILITY_KEY = "mapsyncer:region_ack";
    public static final String CAPABILITY_HASH = "v1";
    public static final String ACK_TARGET_DIMENSION = "mapsyncer:region_ack";

    public static final int MAX_PAYLOAD_BYTES = 28_000;
    public static final int MAX_LEGACY_UNSPLIT_BYTES = 1_000_000;
    public static final int MAX_REGION_PARTS = 600;
    public static final int MAX_REGION_BYTES = MAX_REGION_PARTS * MAX_PAYLOAD_BYTES;
    public static final int MAX_META_ENTRIES = 50_000;
    public static final int MAX_PARTS = 512;
    public static final int MAX_ENTRIES_PER_PART = 2048;
    public static final int MAX_META_STRING_LENGTH = 512;
    public static final int MAX_ASSEMBLED_CHARS = 8_000_000;
    public static final int MAX_CHUNKS_PER_PACKET = 16;
    public static final int MAX_RESPONSE_ENTRIES = 16_384;

    public record ClientMeta(long timestampSeconds, String hash) {}

    public record ChunkMapData(int regionX, int regionZ, String dimension, byte[] data,
                               long timestampSeconds, int caveLayer, int partIndex, int totalParts)
    {
        public boolean isSurfaceLayer()
        {
            return this.caveLayer == Integer.MAX_VALUE;
        }

        public boolean hasValidWirePartBounds()
        {
            if (this.data == null || this.data.length == 0 || this.totalParts < 0 || this.totalParts > MAX_REGION_PARTS)
            {
                return false;
            }
            if (this.totalParts <= 1)
            {
                return this.partIndex == 0 && this.data.length <= MAX_LEGACY_UNSPLIT_BYTES;
            }
            return this.partIndex >= 0 && this.partIndex < this.totalParts && this.data.length <= MAX_PAYLOAD_BYTES;
        }

        /** Split an oversized region into at most 28000-byte wire parts (same as MapSyncer's ChunkMapData.split). */
        public static List<ChunkMapData> split(ChunkMapData original)
        {
            int parts = (original.data.length + MAX_PAYLOAD_BYTES - 1) / MAX_PAYLOAD_BYTES;
            if (parts <= 1)
            {
                return List.of(original);
            }
            List<ChunkMapData> out = new ArrayList<>(parts);
            for (int i = 0; i < parts; i++)
            {
                int offset = i * MAX_PAYLOAD_BYTES;
                int len = Math.min(MAX_PAYLOAD_BYTES, original.data.length - offset);
                byte[] part = new byte[len];
                System.arraycopy(original.data, offset, part, 0, len);
                out.add(new ChunkMapData(original.regionX, original.regionZ, original.dimension, part,
                    original.timestampSeconds, original.caveLayer, i, parts));
            }
            return out;
        }
    }

    public record SyncRequest(Map<String, ClientMeta> clientMeta, int partIndex, int totalParts,
                              boolean syncAll, String targetDimension, boolean silent, long requestId)
    {
        public boolean hasValidPartBounds()
        {
            return this.totalParts >= 0 && this.totalParts <= MAX_PARTS && this.partIndex >= 0
                && (this.totalParts <= 1 ? this.partIndex == 0 : this.partIndex < this.totalParts)
                && this.clientMeta.size() <= MAX_ENTRIES_PER_PART;
        }
    }

    public record SyncResponse(int worldId, List<ChunkMapData> chunks, boolean isComplete, String status) {}

    public record SyncProgress(int processed, int total, String status) {}

    public record ServerInstalled(String version, long lastGenerationTimestamp, int autoSyncIntervalMinutes,
                                  int updateMode, int incrementalUpdateIntervalTicks, String serverName) {}

    // ------------------------------------------------------------------ encode

    public static byte[] encodeServerInstalled(ServerInstalled payload)
    {
        Wire w = new Wire(96);
        w.writeUtf(payload.version());
        w.writeLong(payload.lastGenerationTimestamp());
        w.writeInt(payload.autoSyncIntervalMinutes());
        w.writeByte(payload.updateMode() & 0xFF);
        w.writeInt(payload.incrementalUpdateIntervalTicks());
        w.writeUtf(payload.serverName() == null ? "" : payload.serverName());
        return w.toByteArray();
    }

    public static byte[] encodeSyncProgress(SyncProgress payload)
    {
        Wire w = new Wire(48);
        w.writeInt(payload.processed());
        w.writeInt(payload.total());
        w.writeUtf(payload.status() == null ? "" : payload.status());
        return w.toByteArray();
    }

    public static byte[] encodeSyncResponse(SyncResponse payload)
    {
        int bytes = 24;
        for (ChunkMapData c : payload.chunks()) bytes += 64 + (c.data() == null ? 0 : c.data().length);
        Wire w = new Wire(bytes);
        w.writeInt(payload.worldId());
        w.writeInt(payload.chunks().size());
        for (ChunkMapData chunk : payload.chunks())
        {
            writeChunk(w, chunk);
        }
        w.writeBoolean(payload.isComplete());
        w.writeUtf(payload.status() == null ? "" : payload.status());
        return w.toByteArray();
    }

    private static void writeChunk(Wire w, ChunkMapData c)
    {
        w.writeInt(c.regionX());
        w.writeInt(c.regionZ());
        w.writeUtf(c.dimension());
        w.writeByteArray(c.data());
        w.writeLong(c.timestampSeconds());

        boolean hasCaveLayer = c.caveLayer() != Integer.MAX_VALUE;
        w.writeBoolean(hasCaveLayer);
        if (hasCaveLayer) w.writeInt(c.caveLayer());

        boolean split = c.totalParts() > 1;
        w.writeBoolean(split);
        if (split)
        {
            w.writeInt(c.partIndex());
            w.writeInt(c.totalParts());
        }
    }

    /** Client-side SyncRequestPayload.write (SyncRequestWireCodec). Used by tests. */
    public static byte[] encodeSyncRequest(SyncRequest payload)
    {
        Wire w = new Wire(256);
        w.writeInt(payload.clientMeta().size());
        for (Map.Entry<String, ClientMeta> entry : payload.clientMeta().entrySet())
        {
            w.writeUtf(entry.getKey());
            w.writeLong(entry.getValue().timestampSeconds());
            w.writeUtf(entry.getValue().hash());
        }
        w.writeBoolean(payload.totalParts() > 1);
        if (payload.totalParts() > 1)
        {
            w.writeInt(payload.partIndex());
            w.writeInt(payload.totalParts());
        }
        w.writeBoolean(payload.syncAll());
        if (!payload.syncAll())
        {
            w.writeUtf(payload.targetDimension());
        }
        w.writeBoolean(payload.silent());
        w.writeLong(payload.requestId());
        return w.toByteArray();
    }

    // ------------------------------------------------------------------ decode

    /** Parse a SyncRequestPayload sent by the client (SyncRequestWireCodec.read). */
    public static SyncRequest decodeSyncRequest(byte[] data) throws IOException
    {
        Wire.Reader r = new Wire.Reader(data);
        int size = r.readInt();
        if (size < 0 || size > MAX_ENTRIES_PER_PART)
        {
            throw new IOException("Invalid sync metadata size: " + size);
        }
        Map<String, ClientMeta> meta = new LinkedHashMap<>();
        for (int i = 0; i < size; i++)
        {
            String path = r.readUtf(MAX_META_STRING_LENGTH);
            long timestampSeconds = r.readLong();
            String hash = r.readUtf(64);
            meta.put(path, new ClientMeta(timestampSeconds, hash));
        }

        int partIndex = 0;
        int totalParts = 0;
        if (r.hasRemaining())
        {
            boolean isSplit = r.readBoolean();
            if (isSplit)
            {
                partIndex = r.readInt();
                totalParts = r.readInt();
            }
        }

        boolean syncAll = false;
        String targetDimension = "";
        if (r.hasRemaining())
        {
            syncAll = r.readBoolean();
            if (!syncAll && r.hasRemaining())
            {
                targetDimension = r.readUtf(MAX_META_STRING_LENGTH);
            }
        }
        else if (meta.isEmpty())
        {
            syncAll = true;
        }

        boolean silent = r.hasRemaining() && r.readBoolean();
        long requestId = r.remaining() >= Long.BYTES ? r.readLong() : 0L;

        SyncRequest result = new SyncRequest(Collections.unmodifiableMap(meta), partIndex, totalParts,
            syncAll, targetDimension, silent, requestId);
        if (!result.hasValidPartBounds())
        {
            throw new IOException("Invalid sync request part bounds");
        }
        return result;
    }

    public static SyncResponse decodeSyncResponse(byte[] data) throws IOException
    {
        Wire.Reader r = new Wire.Reader(data);
        int worldId = r.readInt();
        int count = r.readInt();
        if (count < 0 || count > MAX_RESPONSE_ENTRIES)
        {
            throw new IOException("Invalid region response entry count: " + count);
        }
        List<ChunkMapData> chunks = new ArrayList<>(count);
        for (int i = 0; i < count; i++)
        {
            int regionX = r.readInt();
            int regionZ = r.readInt();
            String dimension = r.readUtf(MAX_META_STRING_LENGTH);
            byte[] bytes = r.readByteArray(MAX_LEGACY_UNSPLIT_BYTES);
            long timestamp = r.readLong();
            int caveLayer = r.hasRemaining() && r.readBoolean() ? r.readInt() : Integer.MAX_VALUE;
            boolean split = r.hasRemaining() && r.readBoolean();
            int partIndex = split ? r.readInt() : 0;
            int totalParts = split ? r.readInt() : 0;
            ChunkMapData chunk = new ChunkMapData(regionX, regionZ, dimension, bytes, timestamp, caveLayer, partIndex, totalParts);
            if ((split && totalParts < 2) || !chunk.hasValidWirePartBounds())
            {
                throw new IOException("Invalid region response fragment");
            }
            chunks.add(chunk);
        }
        boolean isComplete = r.readBoolean();
        String status = r.readUtf(32_767);
        return new SyncResponse(worldId, Collections.unmodifiableList(chunks), isComplete, status);
    }

    public static SyncProgress decodeSyncProgress(byte[] data) throws IOException
    {
        Wire.Reader r = new Wire.Reader(data);
        return new SyncProgress(r.readInt(), r.readInt(), r.readUtf(32_767));
    }

    public static ServerInstalled decodeServerInstalled(byte[] data) throws IOException
    {
        Wire.Reader r = new Wire.Reader(data);
        String version = r.readUtf(32_767);
        long lastGeneration = r.readLong();
        int intervalMinutes = r.readInt();
        int updateMode = r.readByte();
        int intervalTicks = r.readInt();
        String serverName = r.hasRemaining() ? r.readUtf(32_767) : "";
        return new ServerInstalled(version, lastGeneration, intervalMinutes, updateMode, intervalTicks, serverName);
    }

    // ------------------------------------------------------------------ helpers

    public static boolean supportsAcknowledgments(Map<String, ClientMeta> meta)
    {
        ClientMeta capability = meta.get(CAPABILITY_KEY);
        return capability != null && capability.timestampSeconds() == 0L && CAPABILITY_HASH.equals(capability.hash());
    }

    /** Same predicate as SyncFlowControl.isAcknowledgment. */
    public static boolean isAcknowledgment(SyncRequest request)
    {
        return !request.syncAll() && request.silent() && request.totalParts() == 0
            && request.clientMeta().isEmpty() && ACK_TARGET_DIMENSION.equals(request.targetDimension())
            && request.requestId() > 0;
    }

    public static String responseStatus(long packetId)
    {
        return "ok:region_ack:" + packetId;
    }

    public static Map<String, ClientMeta> copyWithoutCapability(Map<String, ClientMeta> meta)
    {
        Map<String, ClientMeta> copy = new HashMap<>(meta);
        copy.remove(CAPABILITY_KEY);
        return copy;
    }

    /** Strips an optional mw$ folder segment and normalises separators in client metadata keys. */
    public static Map<String, ClientMeta> normalizeMeta(Map<String, ClientMeta> meta)
    {
        Map<String, ClientMeta> normalized = new HashMap<>();
        for (Map.Entry<String, ClientMeta> entry : meta.entrySet())
        {
            normalized.put(normalizeKey(entry.getKey()), entry.getValue());
        }
        return normalized;
    }

    /** {@code null/mw$123/0_0} -> {@code null/0_0}; {@code null/caves/4/0_0} stays unchanged. */
    public static String normalizeKey(String key)
    {
        if (key == null) return "";
        String value = key.replace('\\', '/');
        String[] parts = value.split("/");
        if (parts.length >= 3 && parts[1].startsWith("mw$"))
        {
            StringBuilder sb = new StringBuilder(parts[0]);
            for (int i = 2; i < parts.length; i++)
            {
                sb.append('/').append(parts[i]);
            }
            return sb.toString();
        }
        return value;
    }
}
