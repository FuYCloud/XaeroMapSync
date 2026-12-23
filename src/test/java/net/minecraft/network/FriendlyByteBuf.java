package net.minecraft.network;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Test-only stand-in for Minecraft's FriendlyByteBuf using the exact public methods that
 * MapSyncer's *WireCodec classes call (VarInt-prefixed UTF strings and byte arrays, big-endian
 * primitives). It lets the real MapSyncer client wire codecs run in a plain JVM test.
 */
public final class FriendlyByteBuf
{
    private final ByteArrayOutputStream out;
    private byte[] input;
    private int pos;

    private FriendlyByteBuf()
    {
        this.out = new ByteArrayOutputStream();
    }

    public static FriendlyByteBuf writer()
    {
        return new FriendlyByteBuf();
    }

    public static FriendlyByteBuf reader(byte[] bytes)
    {
        FriendlyByteBuf buf = new FriendlyByteBuf();
        buf.input = bytes == null ? new byte[0] : bytes;
        return buf;
    }

    private void writeRaw(byte[] bytes, int off, int len)
    {
        this.out.write(bytes, off, len);
    }

    public void writeByte(int value)
    {
        this.out.write(value & 0xFF);
    }

    public void writeBoolean(boolean value)
    {
        this.writeByte(value ? 1 : 0);
    }

    public void writeInt(int value)
    {
        this.writeRaw(new byte[] {
            (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value
        }, 0, 4);
    }

    public void writeLong(long value)
    {
        byte[] b = new byte[8];
        for (int i = 0; i < 8; i++) b[i] = (byte) (value >>> (56 - 8 * i));
        this.writeRaw(b, 0, 8);
    }

    public void writeVarInt(int value)
    {
        while ((value & ~0x7F) != 0)
        {
            this.out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        this.out.write(value);
    }

    public void writeUtf(String value)
    {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        this.writeVarInt(bytes.length);
        this.writeRaw(bytes, 0, bytes.length);
    }

    public void writeByteArray(byte[] bytes)
    {
        this.writeVarInt(bytes.length);
        this.writeRaw(bytes, 0, bytes.length);
    }

    public byte[] toByteArray()
    {
        return this.out.toByteArray();
    }

    // ---- read side ----

    private void ensureInput(int count)
    {
        if (this.input == null) throw new IllegalStateException("FriendlyByteBuf was not used as a reader");
        if (count < 0 || this.pos + count > this.input.length) throw new IllegalArgumentException("EOF");
    }

    private int readUnsignedByte()
    {
        this.ensureInput(1);
        return this.input[this.pos++] & 0xFF;
    }

    public int readVarInt()
    {
        int value = 0;
        int shift = 0;
        while (true)
        {
            int b = this.readUnsignedByte();
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
            shift += 7;
            if (shift > 35) throw new IllegalArgumentException("VarInt too big");
        }
    }

    public boolean readBoolean()
    {
        return this.readUnsignedByte() != 0;
    }

    public byte readByte()
    {
        return (byte) this.readUnsignedByte();
    }

    public int readInt()
    {
        this.ensureInput(4);
        int v = ((this.input[this.pos] & 0xFF) << 24) | ((this.input[this.pos + 1] & 0xFF) << 16)
            | ((this.input[this.pos + 2] & 0xFF) << 8) | (this.input[this.pos + 3] & 0xFF);
        this.pos += 4;
        return v;
    }

    public long readLong()
    {
        this.ensureInput(8);
        long v = 0L;
        for (int i = 0; i < 8; i++) v = (v << 8) | (this.input[this.pos + i] & 0xFFL);
        this.pos += 8;
        return v;
    }

    public String readUtf()
    {
        return this.readUtf(32767);
    }

    public String readUtf(int maxLength)
    {
        int len = this.readVarInt();
        if (len < 0 || len > maxLength * 3) throw new IllegalArgumentException("Invalid UTF length " + len + " (max " + maxLength + ")");
        this.ensureInput(len);
        String s = new String(this.input, this.pos, len, StandardCharsets.UTF_8);
        this.pos += len;
        if (s.length() > maxLength) throw new IllegalArgumentException("String too long: " + s.length());
        return s;
    }

    public byte[] readByteArray(int maxLength)
    {
        int len = this.readVarInt();
        if (len < 0 || len > maxLength) throw new IllegalArgumentException("ByteArray length " + len + " exceeds " + maxLength);
        this.ensureInput(len);
        byte[] data = new byte[len];
        System.arraycopy(this.input, this.pos, data, 0, len);
        this.pos += len;
        return data;
    }

    public int readableBytes()
    {
        return this.input == null ? 0 : this.input.length - this.pos;
    }

    public boolean isReadable()
    {
        return this.readableBytes() > 0;
    }
}
