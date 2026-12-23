package com.yunshu.xms;

import com.mapsyncer.mca.ChunkSectionParser;
import com.mapsyncer.nbt.Tag;
import junit.framework.TestCase;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 生物群系位图格式回归测试：
 * - 26.4+ section 的 biomes 是 16x16x16 方块级（4096 项，索引 (y<<4|z)<<4|x）；
 * - 旧版（1.20.x/1.21.x）是 4x4x4 quart（64 项，索引 (y>>2)<<4|(z>>2)<<2|(x>>2)）。
 */
public class BiomeResolutionTest extends TestCase
{
    public void testBlockResolutionBiomesUseBlockIndex()
    {
        int bits = 2; // 3-entry palette
        int[] values = new int[4096];
        for (int y = 0; y < 16; y++)
        {
            for (int z = 0; z < 16; z++)
            {
                for (int x = 0; x < 16; x++)
                {
                    int index = (y << 4 | z) << 4 | x;
                    values[index] = (x * 7 + y * 3 + z * 5) % 3;
                }
            }
        }
        ChunkSectionParser.SectionData section = parseBiomesSection(
            List.of("minecraft:plains", "minecraft:deep_ocean", "minecraft:river"),
            encode(values, bits));

        assertTrue("26.4 block-resolution biomes detected", section.biomeBlockResolution());
        assertEquals(4096 * bits / 64, section.biomeData().length);

        for (int y = 0; y < 16; y++)
        {
            for (int z = 0; z < 16; z++)
            {
                for (int x = 0; x < 16; x++)
                {
                    int expected = values[(y << 4 | z) << 4 | x];
                    assertEquals("biome at (" + x + "," + y + "," + z + ")",
                        paletteName(expected),
                        ChunkSectionParser.getBiomeAt(section, x, y, z, false));
                }
            }
        }
    }

    public void testLegacyQuartBiomesStillUseQuartIndex()
    {
        int bits = 2; // 3-entry palette
        int[] values = new int[64];
        for (int i = 0; i < 64; i++)
        {
            values[i] = i % 3;
        }
        ChunkSectionParser.SectionData section = parseBiomesSection(
            List.of("minecraft:plains", "minecraft:deep_ocean", "minecraft:river"),
            encode(values, bits));

        assertFalse("legacy 4x4x4 quart biomes not misdetected", section.biomeBlockResolution());
        assertEquals(64 * bits / 64, section.biomeData().length);

        for (int y = 0; y < 16; y++)
        {
            for (int z = 0; z < 16; z++)
            {
                for (int x = 0; x < 16; x++)
                {
                    int voxelIndex = ((y >> 2) << 4) | ((z >> 2) << 2) | (x >> 2);
                    assertEquals("quart biome at (" + x + "," + y + "," + z + ")",
                        paletteName(values[voxelIndex]),
                        ChunkSectionParser.getBiomeAt(section, x, y, z, false));
                }
            }
        }
    }

    private static String paletteName(int index)
    {
        return switch (index)
        {
            case 0 -> "minecraft:plains";
            case 1 -> "minecraft:deep_ocean";
            case 2 -> "minecraft:river";
            default -> throw new IllegalArgumentException("index " + index);
        };
    }

    private static ChunkSectionParser.SectionData parseBiomesSection(List<String> paletteNames, long[] data)
    {
        List<Tag> palette = paletteNames.stream()
            .map(name -> (Tag) new Tag.StringTag("", name))
            .toList();
        Map<String, Tag> biomes = new LinkedHashMap<>();
        biomes.put("palette", new Tag.ListTag("palette", Tag.TAG_STRING, palette));
        biomes.put("data", new Tag.LongArray("data", data));
        Map<String, Tag> section = new LinkedHashMap<>();
        section.put("Y", new Tag.Byte("Y", (byte) 3));
        section.put("biomes", new Tag.Compound("biomes", biomes));
        return ChunkSectionParser.parseSection(new Tag.Compound("", section));
    }

    /** SimpleBitStorage 打包：元素不跨 long（与 readBitsFast 对应）。 */
    private static long[] encode(int[] values, int bits)
    {
        int perLong = 64 / bits;
        long[] data = new long[(values.length + perLong - 1) / perLong];
        long mask = (1L << bits) - 1L;
        for (int i = 0; i < values.length; i++)
        {
            int longIndex = i / perLong;
            int bitOffset = (i % perLong) * bits;
            data[longIndex] = (data[longIndex] & ~(mask << bitOffset))
                | (((long) values[i] & mask) << bitOffset);
        }
        return data;
    }
}
