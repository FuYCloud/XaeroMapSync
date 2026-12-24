package com.yunshu.xms;

import com.mapsyncer.mca.ChunkDataParser;
import com.mapsyncer.mca.ChunkSectionParser;
import com.mapsyncer.mca.LightMode;
import com.mapsyncer.mca.RegionConverterStandalone.CaveModeParams;
import com.mapsyncer.mca.convert.model.MapRegionData;
import com.mapsyncer.mca.convert.model.OverlayEntry;
import com.mapsyncer.mca.convert.scan.ChunkColumnScanner;
import com.mapsyncer.nbt.Tag;
import junit.framework.TestCase;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回归测试：waterlogged 的隐形方块（如 light[waterlogged=true]）被跳过时，
 * 不能丢掉它所在 Y 的水层；否则冰上积雪（顶层 y=62/有效高度 62）旁边的
 * 水面会被算成 y=61，衔接出现 1 格错位。
 */
public class WaterloggedInvisibleTest extends TestCase
{
    private static final int WORLD_HEIGHT_RANGE = 384;
    private static final int WORLD_TOP_Y = 384;
    private static final int CHUNK_BOTTOM_Y = 0;

    public void testWaterloggedInvisibleBlockStillContributesWaterTop() throws Exception
    {
        Tag.Compound root = this.buildChunk();
        ChunkDataParser.ChunkInfo chunk = ChunkDataParser.parseChunk(0, 0, root, WORLD_HEIGHT_RANGE);
        assertNotNull("chunk parsed", chunk);

        MapRegionData data = new MapRegionData(CHUNK_BOTTOM_Y, LightMode.SURFACE, CaveModeParams.NONE);
        ChunkColumnScanner.scan(data, chunk, CHUNK_BOTTOM_Y, WORLD_TOP_Y,
            LightMode.SURFACE, CaveModeParams.NONE, true, BukkitBlockLookup.INSTANCE);

        // column (0,0): y=62 light[waterlogged=true]，y=48..61 water，y=47 stone
        assertTrue("water column has map data", data.hasData[0][0]);
        assertEquals("surface block below water is stone", "minecraft:stone", data.blockStates[0][0].name());
        assertEquals("surface height is seabed y=47", 47, data.heightMap[0][0]);
        assertEquals("waterlogged light at y=62 must keep water top at y=62",
            62, data.topBlockY[0][0]);
        List<OverlayEntry> overlays = data.overlays.get(0);
        assertNotNull("water overlays were emitted", overlays);
        boolean hasWaterAt62 = false;
        for (OverlayEntry entry : overlays)
        {
            assertEquals("minecraft:water", entry.blockName());
            if (entry.y == 62)
            {
                hasWaterAt62 = true;
            }
        }
        assertTrue("water overlay must include y=62 from waterlogged light", hasWaterAt62);

        // column (1,0): y=63 snow on y=62 ice, rest same water column.
        // Snow stays the surface block (as native Xaero), raw top y=63; the client
        // short-block height adjustment makes its effective height y=62, matching water top.
        assertTrue("snow column has map data", data.hasData[1][0]);
        assertEquals("snow on ice stays the surface block", "minecraft:snow", data.blockStates[1][0].name());
        assertEquals("snow-covered ice raw top is y=63", 63, data.topBlockY[1][0]);
    }

    private Tag.Compound buildChunk()
    {
        List<Tag> sections = new ArrayList<>();
        sections.add(this.singleSection(2, "minecraft:stone"));
        sections.add(this.sectionWithIceSnow());

        Map<String, Tag> root = new LinkedHashMap<>();
        root.put("DataVersion", new Tag.Int("DataVersion", 5141));
        root.put("Status", new Tag.StringTag("Status", "minecraft:full"));
        root.put("yPos", new Tag.Int("yPos", 0));
        root.put("sections", new Tag.ListTag("sections", Tag.TAG_COMPOUND, sections));
        return new Tag.Compound("", root);
    }

    private Tag.Compound singleSection(int sectionY, String blockName)
    {
        Map<String, Tag> paletteEntry = new LinkedHashMap<>();
        paletteEntry.put("Name", new Tag.StringTag("Name", blockName));
        return this.sectionTag(sectionY, List.of(new Tag.Compound("", paletteEntry)), null, 0);
    }

    private Tag.Compound sectionWithIceSnow()
    {
        // 5-entry palette；区块 block_states 最低 4 bits/entry（SimpleBitStorage 格式）
        // index: 0=air, 1=water, 2=light(w), 3=ice, 4=snow
        List<Tag> palette = new ArrayList<>();
        palette.add(named("minecraft:air", null));
        palette.add(named("minecraft:water", null));
        palette.add(named("minecraft:light", Map.of("level", "0", "waterlogged", "true")));
        palette.add(named("minecraft:ice", null));
        palette.add(named("minecraft:snow", null));

        long[] blockData = new long[256]; // 4 bits * 4096 / 64
        for (int y = 48; y <= 61; y++)
        {
            setEntry(blockData, 4, 1, y, 0, 0); // water column (0,0)
            setEntry(blockData, 4, 1, y, 1, 0); // water column (1,0)
        }
        setEntry(blockData, 4, 2, 62, 0, 0); // light[waterlogged] at y=62
        setEntry(blockData, 4, 3, 62, 1, 0); // ice at y=62
        setEntry(blockData, 4, 4, 63, 1, 0); // snow at y=63
        return this.sectionTag(3, palette, blockData, 4);
    }

    private static Tag.Compound named(String name, Map<String, String> props)
    {
        Map<String, Tag> map = new LinkedHashMap<>();
        map.put("Name", new Tag.StringTag("Name", name));
        if (props != null && !props.isEmpty())
        {
            Map<String, Tag> properties = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : props.entrySet())
            {
                properties.put(e.getKey(), new Tag.StringTag(e.getKey(), e.getValue()));
            }
            map.put("Properties", new Tag.Compound("Properties", properties));
        }
        return new Tag.Compound("", map);
    }

    private static void setEntry(long[] data, int bits, int value, int y, int x, int z)
    {
        int localY = y & 0xF;
        int idx = (localY << 8) | (z << 4) | x;
        int perLong = 64 / bits;
        int longIndex = idx / perLong;
        int bitOffset = (idx % perLong) * bits;
        long mask = (1L << bits) - 1L;
        data[longIndex] = (data[longIndex] & ~(mask << bitOffset)) | ((long) value & mask) << bitOffset;
    }

    private Tag.Compound sectionTag(int sectionY, List<Tag> palette, long[] blockData, int bits)
    {
        Map<String, Tag> blockStates = new LinkedHashMap<>();
        blockStates.put("palette", new Tag.ListTag("palette", Tag.TAG_COMPOUND, palette));
        if (blockData != null)
        {
            blockStates.put("data", new Tag.LongArray("data", blockData));
        }
        List<Tag> biomePalette = List.of(new Tag.StringTag("", "minecraft:plains"));
        Map<String, Tag> biomes = new LinkedHashMap<>();
        biomes.put("palette", new Tag.ListTag("palette", Tag.TAG_STRING, biomePalette));
        Map<String, Tag> section = new LinkedHashMap<>();
        section.put("Y", new Tag.Byte("Y", (byte) sectionY));
        section.put("block_states", new Tag.Compound("block_states", blockStates));
        section.put("biomes", new Tag.Compound("biomes", biomes));
        return new Tag.Compound("", section);
    }
}
