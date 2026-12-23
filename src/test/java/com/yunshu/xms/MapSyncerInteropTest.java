package com.yunshu.xms;

import com.mapsyncer.network.payload.ChunkMapData;
import com.mapsyncer.network.payload.ClientMeta;
import com.mapsyncer.network.payload.ServerInstalledPayload;
import com.mapsyncer.network.payload.SyncFlowControl;
import com.mapsyncer.network.payload.SyncProgressPayload;
import com.mapsyncer.network.payload.SyncRequestPayload;
import com.mapsyncer.network.payload.SyncResponsePayload;
import com.mapsyncer.network.payload.ServerInstalledWireCodec;
import com.mapsyncer.network.payload.SyncRequestWireCodec;
import com.mapsyncer.network.payload.SyncResponseWireCodec;
import com.mapsyncer.platform.UpdateMode;
import junit.framework.TestCase;
import net.minecraft.network.FriendlyByteBuf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Byte-level interoperability tests against the real MapSyncer v1.0.5 client wire codecs.
 *
 * <p>The copied/com.unused client classes in src/test/java come straight from
 * MapSyncer-for-XaeroWorldmap (network payloads + *WireCodec); only the Minecraft
 * FriendlyByteBuf type is replaced by a small JVM stand-in. If MapSyncer's own readers can
 * decode every payload this plugin produces (and its writers produce what our decoder expects),
 * the custom payload format matches the 26.4 Fabric client.</p>
 */
public class MapSyncerInteropTest extends TestCase
{
    // ---- helpers mirroring FabricPayloadAdapters.read* (mc-26.4) ----

    private static Protocol.ServerInstalled readServerInstalledWithClientCodec(byte[] bytes)
    {
        FriendlyByteBuf buf = FriendlyByteBuf.reader(bytes);
        ServerInstalledPayload p = ServerInstalledWireCodec.read(buf);
        assertEquals("all bytes consumed", 0, buf.readableBytes());
        return new Protocol.ServerInstalled(p.version(), p.lastGenerationTimestamp(), p.autoSyncIntervalMinutes(),
            p.updateMode().ordinal(), p.incrementalUpdateIntervalTicks(), p.serverName());
    }

    private static Protocol.SyncProgress readProgressWithClientCodec(byte[] bytes)
    {
        // FabricPayloadAdapters.readSyncProgress: readInt, readInt, readUtf
        FriendlyByteBuf buf = FriendlyByteBuf.reader(bytes);
        Protocol.SyncProgress p = new Protocol.SyncProgress(buf.readInt(), buf.readInt(), buf.readUtf());
        assertEquals("all bytes consumed", 0, buf.readableBytes());
        return p;
    }

    private static Protocol.SyncResponse readResponseWithClientCodec(byte[] bytes)
    {
        // FabricPayloadAdapters.readSyncResponse (mapsyncer 1.0.5-fabric-26.4)
        FriendlyByteBuf buf = FriendlyByteBuf.reader(bytes);
        int worldId = buf.readInt();
        int size = SyncResponseWireCodec.readChunkCount(buf);
        List<ChunkMapData> chunks = new ArrayList<>();
        for (int i = 0; i < size; i++)
        {
            chunks.add(SyncResponseWireCodec.readChunk(buf));
        }
        boolean complete = buf.readBoolean();
        String status = buf.readUtf();
        assertEquals("all bytes consumed", 0, buf.readableBytes());
        List<Protocol.ChunkMapData> ours = new ArrayList<>();
        for (ChunkMapData c : chunks)
        {
            ours.add(new Protocol.ChunkMapData(c.regionX, c.regionZ, c.dimension, c.data,
                c.timestampSeconds, c.caveLayer, c.partIndex, c.totalParts));
        }
        return new Protocol.SyncResponse(worldId, ours, complete, status);
    }

    // ---- server -> client payloads we produce ----

    public void testServerInstalledIsReadByClientCodec() throws Exception
    {
        Protocol.ServerInstalled ours = new Protocol.ServerInstalled("1.0.0", 1_797_942_725L, 1440, 2, 0, "TestServer");
        Protocol.ServerInstalled read = readServerInstalledWithClientCodec(Protocol.encodeServerInstalled(ours));
        assertEquals(ours, read);

        // Reverse direction: MapSyncer's writer bytes are what our decoder must understand (for tests/tools).
        FriendlyByteBuf buf = FriendlyByteBuf.writer();
        ServerInstalledWireCodec.write(buf, new ServerInstalledPayload("1.0.0", 1_797_942_725L, 1440,
            UpdateMode.SCHEDULED, 0, "TestServer"));
        assertEquals(ours, Protocol.decodeServerInstalled(buf.toByteArray()));
    }

    public void testSyncProgressIsReadByClientCodec() throws Exception
    {
        Protocol.SyncProgress ours = new Protocol.SyncProgress(7, 42, "Sending regions 7/42");
        assertEquals(ours, readProgressWithClientCodec(Protocol.encodeSyncProgress(ours)));

        FriendlyByteBuf buf = FriendlyByteBuf.writer();
        SyncProgressPayload payload = new SyncProgressPayload(7, 42, "Sending regions 7/42");
        buf.writeInt(payload.processed());
        buf.writeInt(payload.total());
        buf.writeUtf(payload.status());
        assertEquals(ours, Protocol.decodeSyncProgress(buf.toByteArray()));
    }

    public void testSyncResponseIsReadByClientCodec()
    {
        byte[] partData = new byte[Protocol.MAX_PAYLOAD_BYTES];
        for (int i = 0; i < partData.length; i++) partData[i] = (byte) (i * 7);
        List<Protocol.ChunkMapData> chunks = List.of(
            new Protocol.ChunkMapData(1, -2, "null", new byte[] { 1, 2, 3 }, 1_700_000_000L, Integer.MAX_VALUE, 0, 0),
            new Protocol.ChunkMapData(5, 6, "DIM-1", partData, 1_700_000_001L, 4, 0, 2),
            new Protocol.ChunkMapData(5, 6, "DIM-1", new byte[] { 9 }, 1_700_000_001L, 4, 1, 2));
        Protocol.SyncResponse ours = new Protocol.SyncResponse(-1168304171, chunks, false, Protocol.responseStatus(987654321L));

        Protocol.SyncResponse read = readResponseWithClientCodec(Protocol.encodeSyncResponse(ours));
        assertEquals(ours.worldId(), read.worldId());
        assertEquals(ours.isComplete(), read.isComplete());
        assertEquals(ours.status(), read.status());
        assertEquals(ours.chunks().size(), read.chunks().size());
        for (int i = 0; i < chunks.size(); i++)
        {
            Protocol.ChunkMapData a = ours.chunks().get(i);
            Protocol.ChunkMapData b = read.chunks().get(i);
            assertEquals(a.regionX(), b.regionX());
            assertEquals(a.regionZ(), b.regionZ());
            assertEquals(a.dimension(), b.dimension());
            assertTrue(Arrays.equals(a.data(), b.data()));
            assertEquals(a.timestampSeconds(), b.timestampSeconds());
            assertEquals(a.caveLayer(), b.caveLayer());
            assertEquals(a.partIndex(), b.partIndex());
            assertEquals(a.totalParts(), b.totalParts());
            assertTrue(b.hasValidWirePartBounds());
        }
    }

    // ---- client -> server payloads our decoder must accept ----

    public void testClientSyncRequestIsDecodedByPlugin() throws Exception
    {
        Map<String, ClientMeta> meta = new LinkedHashMap<>();
        meta.put("null/0_0", new ClientMeta(1_700_000_100L, "a1b2c3d4"));
        meta.put("DIM-1/caves/4/0_0", new ClientMeta(1_700_000_200L, "00000000"));
        SyncRequestPayload theirs = new SyncRequestPayload(meta, 1, 3, false, "DIM-1", true, 4242L);

        FriendlyByteBuf buf = FriendlyByteBuf.writer();
        SyncRequestWireCodec.write(buf, theirs);
        byte[] bytes = buf.toByteArray();

        Protocol.SyncRequest ours = Protocol.decodeSyncRequest(bytes);
        assertEquals(2, ours.clientMeta().size());
        assertEquals(1_700_000_100L, ours.clientMeta().get("null/0_0").timestampSeconds());
        assertEquals("a1b2c3d4", ours.clientMeta().get("null/0_0").hash());
        assertEquals(1_700_000_200L, ours.clientMeta().get("DIM-1/caves/4/0_0").timestampSeconds());
        assertEquals(1, ours.partIndex());
        assertEquals(3, ours.totalParts());
        assertFalse(ours.syncAll());
        assertEquals("DIM-1", ours.targetDimension());
        assertTrue(ours.silent());
        assertEquals(4242L, ours.requestId());

        // And our encoder is read by MapSyncer's codec (used by tests / tools; the real server
        // only needs the decoder, but this proves both directions use the same layout).
        byte[] ourBytes = Protocol.encodeSyncRequest(ours);
        SyncRequestPayload back = SyncRequestWireCodec.read(FriendlyByteBuf.reader(ourBytes));
        assertEquals(1, back.partIndex());
        assertEquals(3, back.totalParts());
        assertFalse(back.syncAll());
        assertEquals("DIM-1", back.targetDimension());
        assertTrue(back.silent());
        assertEquals(4242L, back.requestId());
        assertEquals(theirs.clientMeta().size(), back.clientMeta().size());
    }

    public void testClientFlowControlAcknowledgmentIsRecognised() throws Exception
    {
        SyncRequestPayload ack = SyncFlowControl.acknowledgment(555L);
        FriendlyByteBuf buf = FriendlyByteBuf.writer();
        SyncRequestWireCodec.write(buf, ack);

        Protocol.SyncRequest ours = Protocol.decodeSyncRequest(buf.toByteArray());
        assertTrue("acknowledgment predicate", Protocol.isAcknowledgment(ours));
        assertEquals(555L, ours.requestId());
        assertEquals(Protocol.ACK_TARGET_DIMENSION, ours.targetDimension());
    }

    public void testClientFlowControlCapabilityAndSplitRequest() throws Exception
    {
        Map<String, ClientMeta> meta = new HashMap<>();
        meta.put("null/0_0", new ClientMeta(100L, "a1b2c3d4"));
        meta.put("null/0_1", new ClientMeta(101L, "b2c3d4e5"));
        SyncRequestPayload[] parts = SyncFlowControl.splitRequest(meta, true, "", false);
        assertEquals(1, parts.length);

        FriendlyByteBuf buf = FriendlyByteBuf.writer();
        SyncRequestWireCodec.write(buf, parts[0]);
        Protocol.SyncRequest ours = Protocol.decodeSyncRequest(buf.toByteArray());

        assertTrue(ours.syncAll());
        assertTrue("client advertises region_ack", Protocol.supportsAcknowledgments(ours.clientMeta()));
        assertEquals(new Protocol.ClientMeta(0L, "v1"), ours.clientMeta().get(Protocol.CAPABILITY_KEY));
        Map<String, Protocol.ClientMeta> clean = Protocol.copyWithoutCapability(ours.clientMeta());
        assertFalse(clean.containsKey(Protocol.CAPABILITY_KEY));
        assertEquals(2, clean.size());
        assertEquals("a1b2c3d4", clean.get("null/0_0").hash());
    }

    public void testChunkSplittingMatchesClientMod()
    {
        byte[] data = new byte[Protocol.MAX_PAYLOAD_BYTES + 1];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 13);
        ChunkMapData theirs = new ChunkMapData(3, -4, "DIM-1", data, 123L, 4);
        ChunkMapData[] split = ChunkMapData.split(theirs);

        List<Protocol.ChunkMapData> ours = Protocol.ChunkMapData.split(
            new Protocol.ChunkMapData(3, -4, "DIM-1", data, 123L, 4, 0, 0));

        assertEquals(split.length, ours.size());
        assertEquals(2, ours.size());
        for (int i = 0; i < ours.size(); i++)
        {
            Protocol.ChunkMapData a = ours.get(i);
            ChunkMapData b = split[i];
            assertEquals(b.regionX, a.regionX());
            assertEquals(b.regionZ, a.regionZ());
            assertEquals(b.dimension, a.dimension());
            assertTrue(Arrays.equals(b.data, a.data()));
            assertEquals(b.timestampSeconds, a.timestampSeconds());
            assertEquals(b.caveLayer, a.caveLayer());
            assertEquals(b.partIndex, a.partIndex());
            assertEquals(b.totalParts, a.totalParts());
            assertTrue(a.hasValidWirePartBounds());
        }
    }
}
