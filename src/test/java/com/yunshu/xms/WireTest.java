package com.yunshu.xms;

import junit.framework.TestCase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class WireTest extends TestCase
{
    public void testVarIntEncoding() throws Exception
    {
        assertEquals("[00]", hex(new Wire(4).writeVarInt(0).toByteArray()));
        assertEquals("[7f]", hex(new Wire(4).writeVarInt(127).toByteArray()));
        assertEquals("[80 01]", hex(new Wire(4).writeVarInt(128).toByteArray()));
        assertEquals("[ac 02]", hex(new Wire(4).writeVarInt(300).toByteArray()));
        assertEquals("[ff ff ff ff 0f]", hex(new Wire(4).writeVarInt(-1).toByteArray()));

        for (int value : new int[] { 0, 1, 127, 128, 255, 256, 16384, 123456789, -1, Integer.MIN_VALUE, Integer.MAX_VALUE })
        {
            byte[] bytes = new Wire(4).writeVarInt(value).toByteArray();
            assertEquals(value, new Wire.Reader(bytes).readVarInt());
        }
    }

    public void testUtfEncodingMatchesFriendlyByteBuf() throws Exception
    {
        // "hi" -> length 2 + 'h' 'i'
        assertEquals("[02 68 69]", hex(new Wire(8).writeUtf("hi").toByteArray()));
        // Empty string -> one zero byte (length 0)
        assertEquals("[00]", hex(new Wire(8).writeUtf("").toByteArray()));
        // "mapsyncer" is 9 ASCII chars
        assertTrue(hex(new Wire(16).writeUtf("mapsyncer").toByteArray()).startsWith("[09 6d 61 70 73 79 6e 63 65 72"));
        // Chinese text must be length-prefixed by UTF-8 BYTES, not characters.
        String chinese = "世界地图";
        byte[] utf = chinese.getBytes(StandardCharsets.UTF_8);
        assertEquals(12, utf.length);
        byte[] encoded = new Wire(32).writeUtf(chinese).toByteArray();
        assertEquals(1 + 12, encoded.length);
        assertEquals(12, encoded[0]);
        assertEquals(chinese, new Wire.Reader(encoded).readUtf(100));
    }

    public void testByteArrayEncoding() throws Exception
    {
        byte[] data = { 10, 20, 30, (byte) 0xFF };
        byte[] encoded = new Wire(16).writeByteArray(data).toByteArray();
        assertEquals("[04 0a 14 1e ff]", hex(encoded));
        assertTrue(Arrays.equals(data, new Wire.Reader(encoded).readByteArray(100)));
        // empty array -> single zero length byte
        assertEquals("[00]", hex(new Wire(4).writeByteArray(new byte[0]).toByteArray()));
    }

    public void testPrimitiveRoundTrip() throws Exception
    {
        byte[] bytes = new Wire(64)
            .writeByte(0xAB).writeBoolean(true).writeBoolean(false)
            .writeInt(0x12345678).writeLong(0x0102030405060708L)
            .toByteArray();
        Wire.Reader r = new Wire.Reader(bytes);
        assertEquals(0xAB, r.readByte());
        assertTrue(r.readBoolean());
        assertFalse(r.readBoolean());
        assertEquals(0x12345678, r.readInt());
        assertEquals(0x0102030405060708L, r.readLong());
        assertFalse(r.hasRemaining());
    }

    public void testReaderRejectsTruncatedOrOversizedData() throws Exception
    {
        try
        {
            new Wire.Reader(new byte[] { 0x01 }).readInt();
            fail("expected EOF");
        }
        catch (IOException expected)
        {
        }
        try
        {
            new Wire.Reader(new byte[] { 0x05, 0x41 }).readUtf(10);
            fail("expected EOF");
        }
        catch (IOException expected)
        {
        }
        try
        {
            // byte array claims 10 bytes but limit is 4
            new Wire.Reader(new byte[] { 0x0a }).readByteArray(4);
            fail("expected bounds failure");
        }
        catch (IOException expected)
        {
        }
        try
        {
            // malformed UTF-8 (0xFF is never valid in UTF-8)
            new Wire.Reader(new byte[] { 0x01, (byte) 0xFF }).readUtf(10);
            fail("expected UTF-8 failure");
        }
        catch (IOException expected)
        {
        }
    }

    private static String hex(byte[] bytes)
    {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < bytes.length; i++)
        {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02x", bytes[i] & 0xFF));
        }
        return sb.append(']').toString();
    }
}
