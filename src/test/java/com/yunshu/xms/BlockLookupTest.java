package com.yunshu.xms;

import com.mapsyncer.mca.BlockPropertyLookup;
import junit.framework.TestCase;

import java.util.Map;

/**
 * Verifies the block classification that drives Xaero map quality. These rules follow
 * MapSyncer's reference BlockPropertyResolver; getting them wrong made trees flat-coloured
 * and buildings disappear.
 */
public class BlockLookupTest extends TestCase
{
    private static final BlockPropertyLookup L = BukkitBlockLookup.INSTANCE;

    public void testLeavesAreSurfaceBlocksWithBiomeColour()
    {
        for (String name : new String[] { "oak_leaves", "cherry_leaves", "minecraft:cherry_leaves", "azalea_leaves" })
        {
            assertFalse(name + " must not be transparent", L.isTransparent(name));
            assertFalse(name + " must not be an overlay", L.shouldOverlay(name));
            assertFalse(name + " must not be invisible", L.isInvisible(name));
            assertTrue(name + " has vanilla/biome colour", L.hasVanillaColor(name));
            int flags = L.getFlags(name);
            assertEquals(0, flags & BlockPropertyLookup.FLAG_TRANSPARENT);
            assertEquals(0, flags & BlockPropertyLookup.FLAG_SHOULD_OVERLAY);
            assertEquals(0, flags & BlockPropertyLookup.FLAG_INVISIBLE);
            assertTrue((flags & BlockPropertyLookup.FLAG_HAS_VANILLA_COLOR) != 0);
            assertEquals(name + " light block", 1, L.getLightBlock(name));
        }
    }

    public void testBuildingBlocksArePlainSurfaceBlocks()
    {
        for (String name : new String[] { "oak_planks", "cobblestone", "stone_bricks", "oak_log",
            "oak_stairs", "oak_slab", "oak_door", "oak_fence", "oak_fence_gate", "cobblestone_wall",
            "spruce_trapdoor", "bookshelf", "crafting_table", "glass" })
        {
            if (name.equals("glass")) continue;
            int flags = L.getFlags(name);
            assertEquals(name + " flags", BlockPropertyLookup.FLAG_HAS_VANILLA_COLOR, flags);
            assertFalse(name + " overlay", L.shouldOverlay(name));
            assertFalse(name + " transparent", L.isTransparent(name));
            assertFalse(name + " invisible", L.isInvisible(name));
            assertEquals(name + " light block", 15, L.getLightBlock(name));
        }
    }

    public void testInvisibleBlocks()
    {
        for (String name : new String[] { "air", "cave_air", "void_air", "short_grass", "tall_grass",
            "large_fern", "torch", "wall_torch", "redstone_torch", "redstone_wall_torch",
            "glass", "glass_pane", "barrier", "light", "structure_void" })
        {
            assertTrue(name + " invisible", L.isInvisible(name));
            assertTrue(name + " flags invisible", (L.getFlags(name) & BlockPropertyLookup.FLAG_INVISIBLE) != 0);
        }
        // Flowers are visible surface pixels, not overlays and not invisible (reference default flowers=true).
        for (String name : new String[] { "poppy", "dandelion", "cherry_leaves", "short_grass" })
        {
            if (name.equals("short_grass")) continue;
            assertFalse(name + " invisible", L.isInvisible(name));
            assertFalse(name + " overlay", L.shouldOverlay(name));
        }
        assertFalse(L.isInvisible("poppy"));
        assertFalse(L.shouldOverlay("poppy"));
        // 1.20.1 and earlier call short grass "grass"; 1.20.3+ renamed it to "short_grass".
        assertTrue(L.isInvisible("grass"));
        assertFalse(L.shouldOverlay("grass"));
        // Single fern and saplings are surface blocks in the reference resolver as well.
        assertFalse(L.isInvisible("fern"));
        assertFalse(L.isInvisible("oak_sapling"));
        assertFalse(L.shouldOverlay("oak_sapling"));
    }

    public void testTransparentOverlayBlocks()
    {
        for (String name : new String[] { "glass", "glass_pane", "white_stained_glass",
            "red_stained_glass_pane", "ice", "frosted_ice", "blue_ice", "tinted_glass" })
        {
            assertTrue(name + " transparent", L.isTransparent(name));
            assertTrue(name + " overlay", L.shouldOverlay(name));
            int flags = L.getFlags(name);
            assertTrue((flags & BlockPropertyLookup.FLAG_TRANSPARENT) != 0);
            assertTrue((flags & BlockPropertyLookup.FLAG_SHOULD_OVERLAY) != 0);
        }
        assertEquals(2, L.getLightBlock("ice"));
        assertEquals(2, L.getLightBlock("frosted_ice"));
        // Plain glass is also skipped when scanning; stained glass is an overlay, not invisible.
        assertTrue(L.isInvisible("glass"));
        assertFalse(L.isInvisible("white_stained_glass"));
    }

    public void testPackedIceIsSurface() {
        // Native Xaero 1.47.5 keeps packed_ice as the top surface block (verified against
        // client-generated region files), unlike the other ice variants.
        assertFalse(L.isTransparent("packed_ice"));
        assertFalse(L.shouldOverlay("packed_ice"));
        assertFalse(L.isInvisible("packed_ice"));
        assertEquals(BlockPropertyLookup.FLAG_HAS_VANILLA_COLOR, L.getFlags("packed_ice"));
    }

    public void testWaterAndLavaFlags()
    {
        assertEquals(BlockPropertyLookup.FLAG_WATER | BlockPropertyLookup.FLAG_TRANSPARENT
                | BlockPropertyLookup.FLAG_SHOULD_OVERLAY | BlockPropertyLookup.FLAG_HAS_VANILLA_COLOR
                | BlockPropertyLookup.FLAG_TRANSLUCENT_FLUID,
            L.getFlags("water"));
        assertEquals(1, L.getLightBlock("water"));
        assertTrue(L.isTranslucentFluid("water"));
        assertTrue(L.isWater("water"));

        int lavaFlags = L.getFlags("lava");
        assertTrue((lavaFlags & BlockPropertyLookup.FLAG_TRANSPARENT) != 0);
        assertTrue((lavaFlags & BlockPropertyLookup.FLAG_SHOULD_OVERLAY) != 0);
        assertEquals("lava is not a translucent (water) fluid", 0,
            lavaFlags & BlockPropertyLookup.FLAG_TRANSLUCENT_FLUID);
        assertEquals(0, lavaFlags & BlockPropertyLookup.FLAG_WATER);
        assertEquals(15, L.getLightBlock("lava"));
        assertFalse(L.isTranslucentFluid("lava"));
    }

    public void testSnowLayerIsSurface()
    {
        assertFalse(L.isTransparent("snow"));
        assertFalse(L.shouldOverlay("snow"));
        assertFalse(L.isInvisible("snow"));
        assertEquals(0, L.getLightBlock("snow"));
        assertTrue(L.hasVanillaColor("snow"));
    }

    public void testAquaticPlantsAndWaterlogged()
    {
        for (String name : new String[] { "seagrass", "kelp", "kelp_plant" })
        {
            assertTrue(name + " water inheriting",
                (L.getFlags(name) & BlockPropertyLookup.FLAG_WATER_INHERITING) != 0);
            assertTrue(L.isWaterInheriting(name));
        }
        assertTrue(L.isWaterloggedSurface("oak_stairs", Map.of("waterlogged", "true")));
        assertFalse(L.isWaterloggedSurface("oak_stairs", Map.of("waterlogged", "false")));
        assertFalse(L.isWaterloggedSurface("water", Map.of("waterlogged", "true")));
        // Native Xaero skips tall_seagrass as invisible (DoublePlantBlock, non-flower).
        assertTrue(L.isInvisible("tall_seagrass"));
        assertFalse(L.isWaterInheriting("tall_seagrass"));
    }

    public void testGrassBlockAndGrassPath()
    {
        assertTrue(L.isGrassBlock("grass_block"));
        assertTrue(L.isGrassBlock("minecraft:grass_block"));
        assertFalse(L.isGrassBlock("dirt_path"));
        assertTrue(L.hasVanillaColor("grass_block"));
        assertTrue(L.hasVanillaColor("dirt_path"));
        assertEquals(BlockPropertyLookup.FLAG_HAS_VANILLA_COLOR, L.getFlags("grass_block"));
    }

    public void testModdedAndUnknownBlocksDefaultToOpaqueSurface()
    {
        for (String name : new String[] { "modid:custom_machine", "create:andesite_casing", "unknown_block" })
        {
            assertEquals(name + " flags", BlockPropertyLookup.FLAG_HAS_VANILLA_COLOR, L.getFlags(name));
            assertFalse(L.shouldOverlay(name));
            assertFalse(L.isTransparent(name));
            assertFalse(L.isInvisible(name));
            assertEquals(15, L.getLightBlock(name));
        }
    }
}
