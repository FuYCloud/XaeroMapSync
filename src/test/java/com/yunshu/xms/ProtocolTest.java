package com.yunshu.xms;

import junit.framework.TestCase;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ProtocolTest extends TestCase
{
    // ------------------------------------------------------------ manual wire writers
    // These helpers implement FriendlyByteBuf semantics independently of Wire/Protocol so the
    // byte-layout assertions are not circular.

    private static void writeVarInt(ByteArrayOutputStream out, int value)
    {
        while ((value & ~0x7F) != 0)
        {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    private static void writeUtf(ByteArrayOutputStream out, String s)
    {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeByteArray(ByteArrayOutputStream out, byte[] data)
    {
        writeVarInt(out, data.length);
        out.write(data, 0, data.length);
    }

    private static final class Manual
    {
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(this.buffer);

        Manual utf(String s) { writeUtf(this.buffer, s); return this; }
        Manual varInt(int v) { writeVarInt(this.buffer, v); return this; }
        Manual ints(int... v) { try { for (int x : v) this.out.writeInt(x); } catch (IOException e) { throw new RuntimeException(e); } return this; }
        Manual longs(long... v) { try { for (long x : v) this.out.writeLong(x); } catch (IOException e) { throw new RuntimeException(e); } return this; }
        Manual bytes(int... v) { for (int b : v) this.buffer.write(b & 0xFF); return this; }
        Manual byteArray(byte[] data) { writeByteArray(this.buffer, data); return this; }
        byte[] done() { return this.buffer.toByteArray(); }
    }

    // ------------------------------------------------------------ tests

    public void testConstantsMatchMapSyncer() throws Exception
    {
        assertEquals("mapsyncer:sync_request", Protocol.CH_SYNC_REQUEST);
        assertEquals("mapsyncer:sync_response", Protocol.CH_SYNC_RESPONSE);
        assertEquals("mapsyncer:sync_progress", Protocol.CH_SYNC_PROGRESS);
        assertEquals("mapsyncer:server_installed", Protocol.CH_SERVER_INSTALLED);
        assertEquals(28_000, Protocol.MAX_PAYLOAD_BYTES);
        assertEquals(600, Protocol.MAX_REGION_PARTS);
        assertEquals(16, Protocol.MAX_CHUNKS_PER_PACKET);
    }

    public void testServerInstalledLayout() throws Exception
    {
        Protocol.ServerInstalled payload = new Protocol.ServerInstalled("1.0.0", 1_700_000_000L, 1440, 2, 0, "yunshu-server");
        byte[] encoded = Protocol.encodeServerInstalled(payload);

        byte[] expected = new Manual()
            .utf("1.0.0").longs(1_700_000_000L).ints(1440).bytes(2).ints(0).utf("yunshu-server").done();
        assertTrue("server_installed bytes", Arrays.equals(expected, encoded));

        assertEquals(payload, Protocol.decodeServerInstalled(encoded));

        // Empty serverName still writes an empty string.
        Protocol.ServerInstalled noName = new Protocol.ServerInstalled("v", 0L, 0, 0, 0, "");
        assertEquals(noName, Protocol.decodeServerInstalled(Protocol.encodeServerInstalled(noName)));
    }

    public void testSyncProgressLayout() throws Exception
    {
        Protocol.SyncProgress progress = new Protocol.SyncProgress(3, 10, "Sending regions 3/10");
        byte[] encoded = Protocol.encodeSyncProgress(progress);
        byte[] expected = new Manual().ints(3, 10).utf("Sending regions 3/10").done();
        assertTrue("sync_progress bytes", Arrays.equals(expected, encoded));
        assertEquals(progress, Protocol.decodeSyncProgress(encoded));
    }

    public void testSyncResponseLayoutSurfaceAndCaveSplit() throws Exception
    {
        Protocol.ChunkMapData surface = new Protocol.ChunkMapData(1, -2, "null",
            new byte[] { 1, 2, 3 }, 1_700_000_000L, Integer.MAX_VALUE, 0, 0);
        Protocol.ChunkMapData cavePart = new Protocol.ChunkMapData(5, 6, "DIM-1",
            new byte[] { 4, 5 }, 1_700_000_001L, 4, 1, 3);
        Protocol.SyncResponse response = new Protocol.SyncResponse(-1168304171, List.of(surface, cavePart), true, "ok:region_ack:99");

        byte[] encoded = Protocol.encodeSyncResponse(response);

        byte[] expected = new Manual()
            .ints(-1168304171, 2)
            // surface chunk
            .ints(1, -2).utf("null").byteArray(new byte[] { 1, 2, 3 }).longs(1_700_000_000L)
            .bytes(0, 0)
            // cave split chunk
            .ints(5, 6).utf("DIM-1").byteArray(new byte[] { 4, 5 }).longs(1_700_000_001L)
            .bytes(1).ints(4).bytes(1).ints(1, 3)
            // response trailer
            .bytes(1).utf("ok:region_ack:99")
            .done();
        assertTrue("sync_response bytes", Arrays.equals(expected, encoded));

        Protocol.SyncResponse decoded = Protocol.decodeSyncResponse(encoded);
        assertEquals(-1168304171, decoded.worldId());
        assertTrue(decoded.isComplete());
        assertEquals("ok:region_ack:99", decoded.status());
        assertEquals(2, decoded.chunks().size());
        Protocol.ChunkMapData a = decoded.chunks().get(0);
        assertEquals(1, a.regionX());
        assertEquals(-2, a.regionZ());
        assertEquals("null", a.dimension());
        assertTrue(Arrays.equals(new byte[] { 1, 2, 3 }, a.data()));
        assertEquals(Integer.MAX_VALUE, a.caveLayer());
        assertTrue(a.isSurfaceLayer());
        assertEquals(0, a.totalParts());
        Protocol.ChunkMapData b = decoded.chunks().get(1);
        assertEquals("DIM-1", b.dimension());
        assertEquals(4, b.caveLayer());
        assertEquals(1, b.partIndex());
        assertEquals(3, b.totalParts());
    }

    public void testSyncRequestLayoutAndRoundTrip() throws Exception
    {
        Map<String, Protocol.ClientMeta> meta = new LinkedHashMap<>();
        meta.put("null/0_0", new Protocol.ClientMeta(1_700_000_100L, "a1b2c3d4"));
        meta.put("DIM-1/caves/4/0_0", new Protocol.ClientMeta(1_700_000_200L, "00000000"));
        meta.put(Protocol.CAPABILITY_KEY, new Protocol.ClientMeta(0L, "v1"));

        Protocol.SyncRequest request = new Protocol.SyncRequest(meta, 1, 3, false, "DIM-1", true, 4242L);
        byte[] encoded = Protocol.encodeSyncRequest(request);

        byte[] expected = new Manual()
            .ints(3)
            .utf("null/0_0").longs(1_700_000_100L).utf("a1b2c3d4")
            .utf("DIM-1/caves/4/0_0").longs(1_700_000_200L).utf("00000000")
            .utf(Protocol.CAPABILITY_KEY).longs(0L).utf("v1")
            .bytes(1).ints(1, 3)          // split flag + partIndex + totalParts (totalParts > 1)
            .bytes(0).utf("DIM-1")        // syncAll=false + targetDimension
            .bytes(1).longs(4242L)        // silent + requestId
            .done();
        assertTrue("sync_request bytes", Arrays.equals(expected, encoded));

        Protocol.SyncRequest decoded = Protocol.decodeSyncRequest(encoded);
        assertEquals(meta, decoded.clientMeta());
        assertEquals(1, decoded.partIndex());
        assertEquals(3, decoded.totalParts());
        assertFalse(decoded.syncAll());
        assertEquals("DIM-1", decoded.targetDimension());
        assertTrue(decoded.silent());
        assertEquals(4242L, decoded.requestId());
        assertFalse(Protocol.isAcknowledgment(decoded));
    }

    public void testSyncAllRequestWithoutSplitFields() throws Exception
    {
        Map<String, Protocol.ClientMeta> meta = new LinkedHashMap<>();
        meta.put("null/_placeholder_", new Protocol.ClientMeta(0L, "00000000"));
        Protocol.SyncRequest request = new Protocol.SyncRequest(meta, 0, 0, true, "", false, 77L);
        byte[] encoded = Protocol.encodeSyncRequest(request);

        byte[] expected = new Manual()
            .ints(1)
            .utf("null/_placeholder_").longs(0L).utf("00000000")
            .bytes(0)       // not split
            .bytes(1)       // syncAll = true -> no targetDimension
            .bytes(0)       // silent
            .longs(77L)
            .done();
        assertTrue("sync_all request bytes", Arrays.equals(expected, encoded));

        Protocol.SyncRequest decoded = Protocol.decodeSyncRequest(encoded);
        assertTrue(decoded.syncAll());
        assertEquals("", decoded.targetDimension());
        assertEquals(77L, decoded.requestId());
        assertEquals(0, decoded.totalParts());
        assertEquals(1, decoded.clientMeta().size());
    }

    public void testAcknowledgmentRequestDetection() throws Exception
    {
        // This is what SyncFlowControl.acknowledgment(packetId) produces on the client.
        Protocol.SyncRequest ack = new Protocol.SyncRequest(Map.of(), 0, 0, false, Protocol.ACK_TARGET_DIMENSION, true, 123L);
        byte[] encoded = Protocol.encodeSyncRequest(ack);

        byte[] expected = new Manual()
            .ints(0)
            .bytes(0)                                     // not split
            .bytes(0).utf("mapsyncer:region_ack")        // syncAll=false + targetDimension
            .bytes(1).longs(123L)
            .done();
        assertTrue("ack request bytes", Arrays.equals(expected, encoded));

        Protocol.SyncRequest decoded = Protocol.decodeSyncRequest(encoded);
        assertTrue(Protocol.isAcknowledgment(decoded));
        assertEquals(123L, decoded.requestId());
        // A normal request must not be mistaken for an ack.
        assertFalse(Protocol.isAcknowledgment(new Protocol.SyncRequest(Map.of(), 0, 0, true, "", false, 123L)));
        assertFalse(Protocol.isAcknowledgment(new Protocol.SyncRequest(Map.of(), 0, 0, false, "null", true, 123L)));
    }

    public void testAckCapabilityDetection() throws Exception
    {
        Map<String, Protocol.ClientMeta> withCapability = new LinkedHashMap<>();
        withCapability.put(Protocol.CAPABILITY_KEY, new Protocol.ClientMeta(0L, "v1"));
        withCapability.put("null/0_0", new Protocol.ClientMeta(1L, "a1b2c3d4"));
        assertTrue(Protocol.supportsAcknowledgments(withCapability));

        Map<String, Protocol.ClientMeta> stripped = Protocol.copyWithoutCapability(withCapability);
        assertFalse(stripped.containsKey(Protocol.CAPABILITY_KEY));
        assertEquals(1, stripped.size());
        assertTrue(withCapability.containsKey(Protocol.CAPABILITY_KEY));

        assertFalse(Protocol.supportsAcknowledgments(Map.of()));
        assertFalse(Protocol.supportsAcknowledgments(Map.of(Protocol.CAPABILITY_KEY, new Protocol.ClientMeta(1L, "v1"))));
        assertFalse(Protocol.supportsAcknowledgments(Map.of(Protocol.CAPABILITY_KEY, new Protocol.ClientMeta(0L, "v0"))));
    }

    public void testDecodeRejectsMalformedRequests() throws Exception
    {
        // metadata size larger than per-part limit
        byte[] expected = new Manual().ints(2049).done();
        try
        {
            Protocol.decodeSyncRequest(expected);
            fail("bad metadata size accepted");
        }
        catch (IOException expectedError)
        {
        }

        // part index outside totalParts
        byte[] badPart = new Manual().ints(0).bytes(1).ints(2, 2).bytes(1).bytes(0).longs(1L).done();
        try
        {
            Protocol.decodeSyncRequest(badPart);
            fail("bad part bounds accepted");
        }
        catch (IOException expectedError)
        {
        }
    }

    public void testChunkSplitBoundaries() throws Exception
    {
        byte[] small = new byte[Protocol.MAX_PAYLOAD_BYTES];
        for (int i = 0; i < small.length; i++) small[i] = (byte) i;
        Protocol.ChunkMapData wholeSmall = new Protocol.ChunkMapData(1, 2, "null", small, 100L, Integer.MAX_VALUE, 0, 0);
        List<Protocol.ChunkMapData> smallParts = Protocol.ChunkMapData.split(wholeSmall);
        assertEquals(1, smallParts.size());
        assertSame(wholeSmall, smallParts.get(0));
        assertTrue(smallParts.get(0).hasValidWirePartBounds());

        byte[] big = new byte[Protocol.MAX_PAYLOAD_BYTES + 1];
        for (int i = 0; i < big.length; i++) big[i] = (byte) (i * 31);
        Protocol.ChunkMapData wholeBig = new Protocol.ChunkMapData(1, 2, "null", big, 101L, 4, 0, 0);
        List<Protocol.ChunkMapData> parts = Protocol.ChunkMapData.split(wholeBig);
        assertEquals(2, parts.size());
        assertEquals(0, parts.get(0).partIndex());
        assertEquals(2, parts.get(0).totalParts());
        assertEquals(1, parts.get(1).partIndex());
        assertEquals(2, parts.get(1).totalParts());
        assertEquals(Protocol.MAX_PAYLOAD_BYTES, parts.get(0).data().length);
        assertEquals(1, parts.get(1).data().length);
        assertTrue(parts.get(0).hasValidWirePartBounds());
        assertTrue(parts.get(1).hasValidWirePartBounds());
        assertEquals(4, parts.get(0).caveLayer());
        assertEquals(101L, parts.get(0).timestampSeconds());
        assertEquals(1, parts.get(0).regionX());
        assertEquals(2, parts.get(0).regionZ());
        assertEquals("null", parts.get(0).dimension());

        // Reassemble and compare.
        ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
        for (Protocol.ChunkMapData part : parts) reassembled.write(part.data());
        assertTrue(Arrays.equals(big, reassembled.toByteArray()));

        // 600 * 28000 bytes is the maximum accepted region size.
        byte[] max = new byte[Protocol.MAX_REGION_BYTES];
        List<Protocol.ChunkMapData> maxParts = Protocol.ChunkMapData.split(
            new Protocol.ChunkMapData(0, 0, "null", max, 0L, Integer.MAX_VALUE, 0, 0));
        assertEquals(Protocol.MAX_REGION_PARTS, maxParts.size());
        for (int i = 0; i < maxParts.size(); i++)
        {
            assertEquals(i, maxParts.get(i).partIndex());
            assertEquals(Protocol.MAX_REGION_PARTS, maxParts.get(i).totalParts());
            assertEquals(Protocol.MAX_PAYLOAD_BYTES, maxParts.get(i).data().length);
            assertTrue(maxParts.get(i).hasValidWirePartBounds());
        }
    }

    public void testNormaliseClientMetaKey()
    {
        assertEquals("null/0_0", Protocol.normalizeKey("null/0_0"));
        assertEquals("null/0_0", Protocol.normalizeKey("null\\mw$123/0_0"));
        assertEquals("null/caves/4/0_0", Protocol.normalizeKey("null/mw$123/caves/4/0_0"));
        assertEquals("DIM-1/caves/63/1_2", Protocol.normalizeKey("DIM-1\\caves/63/1_2"));
        assertEquals("minecraft$overworld/-1_-2", Protocol.normalizeKey("minecraft$overworld/-1_-2"));
    }
}
