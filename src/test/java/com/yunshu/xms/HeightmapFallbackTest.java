package com.yunshu.xms;

import com.mapsyncer.mca.ChunkDataParser;
import com.mapsyncer.mca.ChunkSectionParser;
import com.mapsyncer.mca.LightMode;
import com.mapsyncer.mca.RegionConverterStandalone.CaveModeParams;
import com.mapsyncer.mca.convert.scan.ChunkColumnScanner;
import com.mapsyncer.mca.convert.model.MapRegionData;
import com.mapsyncer.mca.convert.model.OverlayEntry;
import com.mapsyncer.nbt.Tag;
import junit.framework.TestCase;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回归测试：NBT Heightmaps.WORLD_SURFACE 过期（低于实际方块顶部）时，
 * 转换器仍必须按 section 实际方块确定表面和顶层，不能把水下的湖底当作地表。
 *
 * <p>复现场景：WorldEdit 填湖只改了 block_states，没有重算 Heightmaps；
 * 湖底 stone 位于 y=48..63，水位于 y=64..79，但 WORLD_SURFACE 仍记录旧的湖底高度 64。</p>
 */
public class HeightmapFallbackTest extends TestCase
{
    private static final int WORLD_HEIGHT_RANGE = 384;
    private static final int WORLD_TOP_Y = 384;
    private static final int CHUNK_BOTTOM_Y = 0;

    public void testStaleNbtHeightmapIsIgnoredAndWaterSurfaceIsScanned() throws Exception
    {
        Tag.Compound root = this.buildChunkWithStaleHeightmaps();

        ChunkDataParser.ChunkInfo chunk = ChunkDataParser.parseChunk(0, 0, root, WORLD_HEIGHT_RANGE);
        assertNotNull("chunk parsed", chunk);
        assertEquals("chunk status kept", "minecraft:full", chunk.status());

        // 旧的 WORLD_SURFACE 记录湖底高度 64（stone y=63 + 1），新逻辑必须忽略它，
        // 按实际 section 得到水顶 y=79 之上的第一格空气 y=80。
        assertEquals("stale WORLD_SURFACE must be ignored", 80, chunk.heightmap()[0][0]);
        assertEquals("stale heightmap ignored for every column", 80, chunk.heightmap()[15][15]);
        assertTrue("scan start must be above water top",
            ChunkDataParser.getHeightmapStartY(chunk, 0, 0, WORLD_TOP_Y) > 79);

        MapRegionData data = new MapRegionData(CHUNK_BOTTOM_Y, LightMode.SURFACE, CaveModeParams.NONE);
        ChunkColumnScanner.scan(data, chunk, CHUNK_BOTTOM_Y, WORLD_TOP_Y,
            LightMode.SURFACE, CaveModeParams.NONE, true, BukkitBlockLookup.INSTANCE);

        assertTrue("column has map data", data.hasData[0][0]);
        assertEquals("surface block below water is stone", "minecraft:stone", data.blockStates[0][0].name());
        assertEquals("surface height is lakebed y=63", 63, data.heightMap[0][0]);
        assertEquals("top overlay height is water top y=79", 79, data.topBlockY[0][0]);

        List<OverlayEntry> overlays = data.overlays.get(0);
        assertNotNull("water overlays were emitted", overlays);
        assertFalse("water overlays not empty", overlays.isEmpty());
        boolean hasTopWater = false;
        for (OverlayEntry entry : overlays)
        {
            assertEquals("minecraft:water", entry.blockName());
            if (entry.y == 79) hasTopWater = true;
        }
        assertTrue("water overlay reaches y=79 (water top)", hasTopWater);
    }

    public void testStaleHeightmapNoLongerCutsOffWaterColumn() throws Exception
    {
        // 同样的方块，但 NBT 里完全不写 Heightmaps；也要得到相同结果。
        Tag.Compound root = this.buildChunkWithStaleHeightmaps();
        Tag.Compound withoutHeightmaps = new Tag.Compound("", this.without(root, "Heightmaps"));
        ChunkDataParser.ChunkInfo chunk = ChunkDataParser.parseChunk(0, 0, withoutHeightmaps, WORLD_HEIGHT_RANGE);
        assertNotNull(chunk);
        assertEquals(80, chunk.heightmap()[0][0]);
        assertEquals(80, chunk.heightmap()[15][15]);
    }

    private Tag.Compound buildChunkWithStaleHeightmaps()
    {
        List<Tag> sections = new ArrayList<>();
        sections.add(this.section(3, "minecraft:stone"));
        sections.add(this.section(4, "minecraft:water"));

        long[] staleWorldSurface = encodeConstantHeightmap(64, WORLD_HEIGHT_RANGE);
        long[] staleMotionBlocking = encodeConstantHeightmap(64, WORLD_HEIGHT_RANGE);
        Map<String, Tag> heightmaps = new LinkedHashMap<>();
        heightmaps.put("WORLD_SURFACE", new Tag.LongArray("WORLD_SURFACE", staleWorldSurface));
        heightmaps.put("MOTION_BLOCKING_NO_LEAVES", new Tag.LongArray("MOTION_BLOCKING_NO_LEAVES", staleMotionBlocking));

        Map<String, Tag> root = new LinkedHashMap<>();
        root.put("DataVersion", new Tag.Int("DataVersion", 4189));
        root.put("Status", new Tag.StringTag("Status", "minecraft:full"));
        root.put("yPos", new Tag.Int("yPos", 0));
        root.put("sections", new Tag.ListTag("sections", Tag.TAG_COMPOUND, sections));
        root.put("Heightmaps", new Tag.Compound("Heightmaps", heightmaps));
        return new Tag.Compound("", root);
    }

    private Tag.Compound section(int sectionY, String singleBlockName)
    {
        Map<String, Tag> paletteEntry = new LinkedHashMap<>();
        paletteEntry.put("Name", new Tag.StringTag("Name", singleBlockName));
        List<Tag> palette = List.of(new Tag.Compound("", paletteEntry));
        Map<String, Tag> blockStates = new LinkedHashMap<>();
        blockStates.put("palette", new Tag.ListTag("palette", Tag.TAG_COMPOUND, palette));

        List<Tag> biomePalette = List.of(new Tag.StringTag("", "minecraft:plains"));
        Map<String, Tag> biomes = new LinkedHashMap<>();
        biomes.put("palette", new Tag.ListTag("palette", Tag.TAG_STRING, biomePalette));

        Map<String, Tag> section = new LinkedHashMap<>();
        section.put("Y", new Tag.Byte("Y", (byte) sectionY));
        section.put("block_states", new Tag.Compound("block_states", blockStates));
        section.put("biomes", new Tag.Compound("biomes", biomes));
        return new Tag.Compound("", section);
    }

    private static long[] encodeConstantHeightmap(int height, int worldHeightRange)
    {
        int bits = 32 - Integer.numberOfLeadingZeros(worldHeightRange - 1); // 384 -> 9
        int perLong = 64 / bits;
        long[] data = new long[(256 + perLong - 1) / perLong];
        long mask = (1L << bits) - 1L;
        for (int i = 0; i < 256; i++)
        {
            int longIndex = i / perLong;
            int bitOffset = (i % perLong) * bits;
            data[longIndex] = (data[longIndex] & ~(mask << bitOffset)) | (((long) height & mask) << bitOffset);
        }
        return data;
    }

    private Map<String, Tag> without(Tag.Compound compound, String key)
    {
        Map<String, Tag> copy = new LinkedHashMap<>(compound.children());
        copy.remove(key);
        return copy;
    }
}
