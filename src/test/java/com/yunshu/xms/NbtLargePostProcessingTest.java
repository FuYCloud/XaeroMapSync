package com.yunshu.xms;

import com.mapsyncer.mca.ChunkDataParser;
import com.mapsyncer.mca.McaReader;
import com.mapsyncer.nbt.NbtReader;
import com.mapsyncer.nbt.Tag;
import junit.framework.TestCase;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.DeflaterOutputStream;

/**
 * 回归测试：区块的 PostProcessing 列表在大型预生成/编辑区块中可能超过 100,000 项
 * （实测 r.-16.-16.mca 的 chunk (4,25) 有 106,016 项 Short），但转换器不使用该数据。
 * McaReader 应直接跳过它，而不是导致整区转换失败。
 */
public class NbtLargePostProcessingTest extends TestCase
{
    private static final int BIG_LIST_LENGTH = 106_016;

    public void testPostProcessingOver100kIsSkipped() throws Exception
    {
        byte[] rawNbt = buildChunkNbt(BIG_LIST_LENGTH);

        // 未跳过时，通用列表上限仍然生效（安全限制保留）。
        try (NbtReader plain = new NbtReader(new ByteArrayInputStream(rawNbt)))
        {
            try
            {
                plain.readDocument();
                fail("plain reader should reject a 106016-entry list");
            }
            catch (IOException expected)
            {
                assertTrue(expected.getMessage().contains("List长度超限"));
            }
        }

        Path tmp = Files.createTempDirectory("xms-nbt-big-list");
        try
        {
            Path mca = tmp.resolve("r.0.0.mca");
            Files.write(mca, buildMca(rawNbt));
            try (McaReader reader = McaReader.open(mca.toString()))
            {
                Tag.Compound root = reader.readChunkNbt(0, 0);
                assertNotNull("chunk parsed with oversized PostProcessing", root);
                assertFalse("PostProcessing is skipped", root.contains("PostProcessing"));
                assertEquals("minecraft:full", root.getString("Status"));
                assertEquals(0, root.getInt("yPos"));

                ChunkDataParser.ChunkInfo info = ChunkDataParser.parseChunk(0, 0, root, 384);
                assertNotNull("ChunkDataParser accepts the skipped chunk", info);
                assertEquals("minecraft:full", info.status());
            }
        }
        finally
        {
            deleteTree(tmp);
        }
    }

    private static byte[] buildChunkNbt(int postProcessingLength) throws IOException
    {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(Tag.TAG_COMPOUND);
        out.writeUTF("");
        out.writeByte(Tag.TAG_STRING);
        out.writeUTF("Status");
        out.writeUTF("minecraft:full");
        out.writeByte(Tag.TAG_INT);
        out.writeUTF("yPos");
        out.writeInt(0);
        // 空的 sections 列表，让 ChunkDataParser 识别为 1.18+ 区块格式
        out.writeByte(Tag.TAG_LIST);
        out.writeUTF("sections");
        out.writeByte(Tag.TAG_COMPOUND);
        out.writeInt(0);
        // PostProcessing: List<List<Short>>，其中一个 section 的列表超长
        out.writeByte(Tag.TAG_LIST);
        out.writeUTF("PostProcessing");
        out.writeByte(Tag.TAG_LIST);
        out.writeInt(24);
        for (int section = 0; section < 24; section++)
        {
            out.writeByte(Tag.TAG_SHORT);
            int len = section == 8 ? postProcessingLength : 0;
            out.writeInt(len);
            for (int i = 0; i < len; i++)
            {
                out.writeShort(0);
            }
        }
        out.writeByte(Tag.TAG_END);
        out.flush();
        return bytes.toByteArray();
    }

    private static byte[] buildMca(byte[] rawNbt) throws IOException
    {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DeflaterOutputStream def = new DeflaterOutputStream(compressed))
        {
            def.write(rawNbt);
        }
        byte[] payload = compressed.toByteArray();
        int dataSectorBytes = 5 + payload.length;
        int sectors = (dataSectorBytes + 4095) / 4096;
        byte[] mca = new byte[8192 + sectors * 4096];
        // location entry 0: offset=2 sectors, count=sectors (big-endian 3+1 bytes)
        mca[0] = 0;
        mca[1] = 0;
        mca[2] = 2;
        mca[3] = (byte) sectors;
        int pos = 8192;
        int totalLength = 1 + payload.length;
        mca[pos++] = (byte) (totalLength >>> 24);
        mca[pos++] = (byte) (totalLength >>> 16);
        mca[pos++] = (byte) (totalLength >>> 8);
        mca[pos++] = (byte) totalLength;
        mca[pos++] = 2; // zlib compression
        System.arraycopy(payload, 0, mca, pos, payload.length);
        return mca;
    }

    private static void deleteTree(Path root) throws Exception
    {
        if (root == null || !Files.exists(root)) return;
        try (var stream = Files.walk(root))
        {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try
                {
                    Files.deleteIfExists(p);
                }
                catch (Exception ignored)
                {
                }
            });
        }
    }
}
