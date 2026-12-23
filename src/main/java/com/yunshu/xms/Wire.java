package com.yunshu.xms;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Minimal Minecraft FriendlyByteBuf-compatible byte writer/reader.
 *
 * <p>Primitives are big-endian; strings and byte arrays are length-prefixed with a
 * VarInt exactly like FriendlyByteBuf.writeUtf / writeByteArray.</p>
 */
final class Wire
{
    private final ByteArrayOutputStream out;
    private int size;

    Wire(int initialCapacity)
    {
        this.out = new ByteArrayOutputStream(Math.max(16, initialCapacity));
    }

    private void write(int b)
    {
        this.out.write(b);
    }

    private void writeBytes(byte[] bytes)
    {
        this.out.write(bytes, 0, bytes.length);
    }

    Wire writeByte(int value)
    {
        this.write(value & 0xFF);
        return this;
    }

    Wire writeBoolean(boolean value)
    {
        return this.writeByte(value ? 1 : 0);
    }

    Wire writeInt(int value)
    {
        this.write((value >>> 24) & 0xFF);
        this.write((value >>> 16) & 0xFF);
        this.write((value >>> 8) & 0xFF);
        this.write(value & 0xFF);
        return this;
    }

    Wire writeLong(long value)
    {
        this.write((int) (value >>> 56) & 0xFF);
        this.write((int) (value >>> 48) & 0xFF);
        this.write((int) (value >>> 40) & 0xFF);
        this.write((int) (value >>> 32) & 0xFF);
        this.write((int) (value >>> 24) & 0xFF);
        this.write((int) (value >>> 16) & 0xFF);
        this.write((int) (value >>> 8) & 0xFF);
        this.write((int) value & 0xFF);
        return this;
    }

    Wire writeVarInt(int value)
    {
        while ((value & ~0x7F) != 0)
        {
            this.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        this.write(value);
        return this;
    }

    /** FriendlyByteBuf.writeUtf: VarInt byte length + UTF-8 bytes (max 32767 chars). */
    Wire writeUtf(String value)
    {
        String s = value == null ? "" : value;
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (s.length() > 32767 || bytes.length > 32767 * 3)
        {
            throw new IllegalArgumentException("String too big (was " + s.length() + " characters)");
        }
        this.writeVarInt(bytes.length);
        this.writeBytes(bytes);
        return this;
    }

    /** FriendlyByteBuf.writeByteArray: VarInt length + bytes. */
    Wire writeByteArray(byte[] bytes)
    {
        byte[] data = bytes == null ? new byte[0] : bytes;
        this.writeVarInt(data.length);
        this.writeBytes(data);
        return this;
    }

    byte[] toByteArray()
    {
        return this.out.toByteArray();
    }

    static final class Reader
    {
        private final byte[] buf;
        private int pos;

        Reader(byte[] buf)
        {
            this.buf = buf == null ? new byte[0] : buf;
        }

        int remaining()
        {
            return this.buf.length - this.pos;
        }

        boolean hasRemaining()
        {
            return this.pos < this.buf.length;
        }

        private void need(int count) throws IOException
        {
            if (count < 0 || this.pos + count > this.buf.length)
            {
                throw new EOFException("Unexpected end of payload (need " + count + ", have " + this.remaining() + ")");
            }
        }

        int readByte() throws IOException
        {
            this.need(1);
            return this.buf[this.pos++] & 0xFF;
        }

        boolean readBoolean() throws IOException
        {
            return this.readByte() != 0;
        }

        int readInt() throws IOException
        {
            this.need(4);
            int v = ((this.buf[this.pos] & 0xFF) << 24)
                | ((this.buf[this.pos + 1] & 0xFF) << 16)
                | ((this.buf[this.pos + 2] & 0xFF) << 8)
                | (this.buf[this.pos + 3] & 0xFF);
            this.pos += 4;
            return v;
        }

        long readLong() throws IOException
        {
            this.need(8);
            long v = 0L;
            for (int i = 0; i < 8; i++)
            {
                v = (v << 8) | (this.buf[this.pos + i] & 0xFFL);
            }
            this.pos += 8;
            return v;
        }

        int readVarInt() throws IOException
        {
            int value = 0;
            int shift = 0;
            while (true)
            {
                int b = this.readByte();
                value |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return value;
                shift += 7;
                if (shift > 35)
                {
                    throw new IOException("VarInt too big");
                }
            }
        }

        /** FriendlyByteBuf.readUtf(max): VarInt byte length, valid UTF-8, at most max chars. */
        String readUtf(int maxChars) throws IOException
        {
            int byteLength = this.readVarInt();
            if (byteLength < 0 || byteLength > maxChars * 3)
            {
                throw new IOException("String byte length out of bounds: " + byteLength);
            }
            this.need(byteLength);
            String s;
            try
            {
                s = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(this.buf, this.pos, byteLength))
                    .toString();
            }
            catch (CharacterCodingException e)
            {
                throw new IOException("Invalid UTF-8 in payload", e);
            }
            if (s.length() > maxChars)
            {
                throw new IOException("String too long: " + s.length());
            }
            this.pos += byteLength;
            return s;
        }

        byte[] readByteArray(int maxBytes) throws IOException
        {
            int len = this.readVarInt();
            if (len < 0 || len > maxBytes)
            {
                throw new IOException("Byte array length out of bounds: " + len);
            }
            this.need(len);
            byte[] data = Arrays.copyOfRange(this.buf, this.pos, this.pos + len);
            this.pos += len;
            return data;
        }
    }
}
