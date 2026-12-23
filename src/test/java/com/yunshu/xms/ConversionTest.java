package com.yunshu.xms;

import com.mapsyncer.mca.BlockPropertyLookup;
import com.mapsyncer.mca.DimensionTypeInfo;
import com.mapsyncer.mca.LightMode;
import com.mapsyncer.mca.RegionConverterStandalone;
import com.mapsyncer.mca.RegionConverterStandalone.CaveModeParams;
import com.mapsyncer.mca.RegionConverterStandalone.ConvertedRegion;
import com.mapsyncer.server.XaeroWriter;
import com.mapsyncer.util.HashUtils;
import junit.framework.TestCase;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class ConversionTest extends TestCase
{
    /** Minimal name-based lookup; the real plugin uses BukkitBlockLookup. */
    private static final BlockPropertyLookup LOOKUP = new BlockPropertyLookup()
    {
        private String bare(String name)
        {
            if (name == null) return "air";
            return name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
        }

        private boolean invisible(String b)
        {
            return b.equals("air") || b.equals("cave_air") || b.equals("void_air") || b.equals("light")
                || b.equals("barrier") || b.equals("structure_void");
        }

        private boolean water(String b)
        {
            return b.equals("water") || b.equals("flowing_water");
        }

        private boolean overlay(String b)
        {
            return b.equals("short_grass") || b.equals("tall_grass") || b.equals("fern") || b.equals("torch")
                || b.equals("wall_torch") || b.endsWith("_tulip") || b.equals("dandelion") || b.equals("poppy");
        }

        @Override public int getFlags(String blockName)
        {
            String b = this.bare(blockName);
            if (this.invisible(b)) return FLAG_INVISIBLE;
            if (this.water(b)) return FLAG_WATER | FLAG_TRANSPARENT;
            if (this.overlay(b)) return FLAG_SHOULD_OVERLAY | FLAG_HAS_VANILLA_COLOR;
            if (b.equals("grass_block")) return FLAG_HAS_VANILLA_COLOR;
            return 0;
        }
        @Override public boolean isWater(String n) { return this.water(this.bare(n)); }
        @Override public boolean isTransparent(String n) { String b = this.bare(n); return this.water(b) || this.invisible(b); }
        @Override public boolean isInvisible(String n) { return this.invisible(this.bare(n)); }
        @Override public boolean shouldOverlay(String n) { return this.overlay(this.bare(n)); }
        @Override public boolean hasVanillaColor(String n) { String b = this.bare(n); return b.equals("grass_block") || this.overlay(b); }
        @Override public boolean isGrassBlock(String n) { return this.bare(n).equals("grass_block"); }
        @Override public boolean isGlowing(String n) { return false; }
        @Override public boolean isTranslucentFluid(String n) { return this.water(this.bare(n)); }
        @Override public boolean isWaterloggedSurface(String n, Map<String, String> p) { return p != null && "true".equals(p.get("waterlogged")); }
        @Override public boolean isWaterInheriting(String n) { return false; }
        @Override public int getLightBlock(String n)
        {
            String b = this.bare(n);
            if (this.invisible(b)) return 0;
            if (this.water(b)) return 1;
            if (this.overlay(b)) return 0;
            return 15;
        }
    };

    public void testConvertReal264RegionToXaeroZip() throws Exception
    {
        byte[] mca = readResource("/r.0.0.mca");
        assertTrue("test region file present", mca.length > 1000);
        Path tmp = Files.createTempDirectory("xms-conv-test");
        try
        {
            Path mcaPath = tmp.resolve("r.0.0.mca");
            Files.write(mcaPath, mca);

            // Use the real plugin lookup (pure name rules) so the test covers the actual classify path.
            ConvertedRegion result = RegionConverterStandalone.convertRegion(
                mcaPath, 0, 0, DimensionTypeInfo.overworld(), LightMode.SURFACE, CaveModeParams.NONE, BukkitBlockLookup.INSTANCE);

            assertNotNull("converter returned a region", result);
            assertEquals(0, result.regionX());
            assertEquals(0, result.regionZ());
            byte[] data = result.xaeroData();
            assertTrue("xaero payload is not empty", data.length > 0);
            assertEquals("xaero payload marker", (byte) 0xFF, data[0]);
            int version = ((data[1] & 0xFF) << 24) | ((data[2] & 0xFF) << 16) | ((data[3] & 0xFF) << 8) | (data[4] & 0xFF);
            assertEquals("xaero format version", (RegionConverterStandalone.MAJOR_VERSION << 16) | RegionConverterStandalone.MINOR_VERSION, version);

            Path outDir = tmp.resolve("cache").resolve("null");
            XaeroWriter.RegionWriteResult written = XaeroWriter.writeRegionFile(outDir, result);
            Path zip = outDir.resolve("0_0.zip");
            assertTrue("region zip written", Files.isRegularFile(zip));
            assertEquals(zip, written.path());
            assertTrue("written hash is 8 hex chars", written.crc32Hash().matches("[0-9a-f]{8}"));
            assertEquals("hash matches re-read of file", HashUtils.computeFileHash(zip), written.crc32Hash());
            assertTrue("zip passes MapSyncer validation", HashUtils.isValidRegionZip(zip));

            byte[] entry;
            try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zip)))
            {
                ZipEntry zipEntry = zis.getNextEntry();
                assertNotNull(zipEntry);
                assertEquals("region.xaero", zipEntry.getName());
                entry = zis.readAllBytes();
            }
            assertTrue("zip entry equals converter output", Arrays.equals(data, entry));
            // A second write must replace the file without leaving temp files behind.
            XaeroWriter.writeRegionFile(outDir, result);
            try (var listing = Files.list(outDir))
            {
                assertEquals(1L, listing.count());
            }
        }
        finally
        {
            deleteTree(tmp);
        }
    }

    public void testEmptyRegionFileIsHandled() throws Exception
    {
        Path tmp = Files.createTempDirectory("xms-conv-empty");
        try
        {
            Path mcaPath = tmp.resolve("r.-1.-1.mca");
            Files.write(mcaPath, new byte[0]);
            ConvertedRegion result;
            try
            {
                result = RegionConverterStandalone.convertRegion(
                    mcaPath, -1, -1, DimensionTypeInfo.overworld(), LightMode.SURFACE, CaveModeParams.NONE, BukkitBlockLookup.INSTANCE);
            }
            catch (RuntimeException expected)
            {
                result = null;
            }
            assertTrue("empty mca is skipped or returns no data", result == null || result.xaeroData().length == 0);
        }
        finally
        {
            deleteTree(tmp);
        }
    }

    private static byte[] readResource(String name) throws Exception
    {
        try (InputStream in = ConversionTest.class.getResourceAsStream(name))
        {
            assertNotNull("resource " + name, in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) out.write(buffer, 0, read);
            return out.toByteArray();
        }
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
