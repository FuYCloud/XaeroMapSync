package com.yunshu.xms;

import com.mapsyncer.mca.BlockPropertyLookup;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Name-based implementation of the conversion core's block property lookup.
 *
 * <p>It mirrors MapSyncer's reference {@code BlockPropertyResolver} (mc-26) as closely as
 * possible without touching server internals:</p>
 * <ul>
 *   <li>only water and transparent blocks (glass, stained glass, ice, tinted glass, fluids) are
 *       overlays; leaves, flowers, plants, stairs, slabs, doors, fences etc. are normal surface
 *       blocks (the old rules wrongly marked leaves transparent and every non-occluding block
 *       as overlay, which flattened trees and buildings into solid colours);</li>
 *   <li>short/tall grass, torches and plain glass/glass panes are invisible and skipped while
 *       scanning;</li>
 *   <li>leaves have lightBlock 1 and are biome tinted; water is the only translucent fluid;
 *       lava is a transparent overlay with lightBlock 15;</li>
 *   <li>all other blocks (including unknown/modded ones) are treated as opaque surface blocks,
 *       which is the correct default for map rendering.</li>
 * </ul>
 */
public final class BukkitBlockLookup implements BlockPropertyLookup
{
    public static final BukkitBlockLookup INSTANCE = new BukkitBlockLookup();

    /** Blocks skipped during the top-down scan (reference: RenderShape.INVISIBLE + torches + short grass + plain glass + non-flower double plants). */
    private static final Set<String> INVISIBLE = Set.of(
        "air", "cave_air", "void_air", "barrier", "light", "structure_void", "moving_piston",
        "short_grass", "grass", "tall_grass", "large_fern", "tall_seagrass",
        "glass", "glass_pane"
    );

    /** Half-transparent / translucent blocks rendered as overlays (reference: HalfTransparentBlock + stained glass panes + fluids).
     *  packed_ice is an opaque surface block in Xaero 1.47.5 (verified against native client regions). */
    private static final Set<String> TRANSPARENT = Set.of(
        "glass", "glass_pane", "tinted_glass",
        "ice", "frosted_ice", "blue_ice"
    );

    private static final Set<String> WATER_NAMES = Set.of("water", "flowing_water");
    private static final Set<String> LAVA_NAMES = Set.of("lava", "flowing_lava");
    /** Water-inheriting surface plants. tall_seagrass is skipped as invisible (native Xaero ground truth). */
    private static final Set<String> AQUATIC = Set.of("seagrass", "kelp", "kelp_plant");

    /** Blocks with full light emission (>= 15) in vanilla; reference checks getLightEmission() >= 15. */
    private static final Set<String> GLOWING = Set.of(
        "glowstone", "sea_lantern", "shroomlight", "jack_o_lantern", "beacon",
        "lava", "flowing_lava", "fire", "soul_fire", "campfire", "soul_campfire",
        "lantern", "ochre_froglight", "verdant_froglight", "pearlescent_froglight",
        "conduit", "end_gateway"
    );

    /** Light-blocking values that differ from the opaque default of 15. */
    private static final Set<String> LIGHT_BLOCK_0 = Set.of(
        "air", "cave_air", "void_air", "barrier", "light", "structure_void", "moving_piston",
        "glass", "glass_pane", "snow", "tripwire",
        "short_grass", "grass", "tall_grass", "large_fern", "tall_seagrass",
        "fern", "dead_bush", "vine", "glow_lichen", "hanging_roots", "seagrass", "kelp", "kelp_plant",
        "poppy", "dandelion", "blue_orchid", "allium", "azure_bluet", "red_tulip", "orange_tulip",
        "white_tulip", "pink_tulip", "oxeye_daisy", "cornflower", "lily_of_the_valley",
        "wither_rose", "sunflower", "lilac", "rose_bush", "peony", "torchflower", "pitcher_plant",
        "brown_mushroom", "red_mushroom", "crimson_fungus", "warped_fungus",
        "sweet_berry_bush", "bamboo_sapling", "crimson_roots", "warped_roots", "nether_sprouts",
        "wheat", "carrots", "potatoes", "beetroots", "nether_wart", "melon_stem", "pumpkin_stem",
        "attached_melon_stem", "attached_pumpkin_stem", "pink_petals", "wildflowers", "leaf_litter",
        "moss_carpet", "pale_moss_carpet"
    );

    private record Props(boolean invisible, boolean water, boolean lava, boolean transparent,
                         boolean overlay, boolean waterInheriting, boolean glowing,
                         boolean vanillaColor, int lightBlock) {}

    private final ConcurrentHashMap<String, Props> cache = new ConcurrentHashMap<>();

    private BukkitBlockLookup() {}

    /** Registry path without the namespace (handles both "minecraft:stone" and "stone"). */
    static String bare(String blockName)
    {
        if (blockName == null) return "air";
        int colon = blockName.indexOf(':');
        String path = colon >= 0 ? blockName.substring(colon + 1) : blockName;
        return path.isEmpty() ? "air" : path;
    }

    private static boolean isLeaves(String b)
    {
        return b.endsWith("_leaves");
    }

    private static boolean isTorch(String b)
    {
        return b.contains("torch") || b.endsWith("_torch");
    }

    private static boolean isStainedGlass(String b)
    {
        return b.endsWith("_stained_glass") || b.endsWith("_stained_glass_pane");
    }

    private static boolean isIce(String b)
    {
        return b.equals("ice") || b.equals("frosted_ice") || b.equals("blue_ice");
    }

    private Props props(String blockName)
    {
        return this.cache.computeIfAbsent(blockName == null ? "minecraft:air" : blockName, raw -> {
            String b = bare(raw);

            boolean water = WATER_NAMES.contains(b);
            boolean lava = LAVA_NAMES.contains(b);
            boolean invisible = INVISIBLE.contains(b) || isTorch(b);
            boolean aquatic = AQUATIC.contains(b);

            // Reference: transparent = air / HalfTransparentBlock (glass, stained glass, ice, tinted glass,
            // stained glass pane) / fluids; leaves and snow layers are explicitly NOT transparent.
            boolean transparent = water || lava || TRANSPARENT.contains(b) || isStainedGlass(b)
                || b.equals("glass") || b.equals("glass_pane") || isIce(b);

            // Reference: shouldOverlay() = isWater || isTransparent. Nothing else is an overlay.
            boolean overlay = water || transparent;

            // Reference: lightEmission >= 15; lava is the only fluid that glows.
            boolean glowing = !invisible && GLOWING.contains(b);

            // Reference: hasVanillaColor = !isAir && !isInvisible && hasMapColor; treat every
            // non-air non-invisible block as having a map colour (modded blocks included).
            boolean vanillaColor = !invisible && !b.equals("air") && !b.equals("cave_air") && !b.equals("void_air");

            int lightBlock;
            if (water)
            {
                lightBlock = 1;
            }
            else if (lava)
            {
                lightBlock = 15;
            }
            else if (isIce(b))
            {
                lightBlock = 2;
            }
            else if (isLeaves(b))
            {
                lightBlock = 1;
            }
            else if (LIGHT_BLOCK_0.contains(b))
            {
                lightBlock = 0;
            }
            else
            {
                lightBlock = 15;
            }

            return new Props(invisible, water, lava, transparent, overlay, aquatic, glowing,
                vanillaColor, lightBlock);
        });
    }

    @Override
    public int getFlags(String blockName)
    {
        Props p = this.props(blockName);
        int flags = 0;
        if (p.water) flags |= FLAG_WATER;
        if (p.transparent) flags |= FLAG_TRANSPARENT;
        if (p.invisible) flags |= FLAG_INVISIBLE;
        if (p.overlay) flags |= FLAG_SHOULD_OVERLAY;
        if (p.vanillaColor) flags |= FLAG_HAS_VANILLA_COLOR;
        if (p.glowing) flags |= FLAG_GLOWING;
        if (p.water) flags |= FLAG_TRANSLUCENT_FLUID; // reference isTranslucentFluid() == isWater
        if (p.waterInheriting) flags |= FLAG_WATER_INHERITING;
        return flags;
    }

    @Override
    public boolean isWater(String blockName)
    {
        return this.props(blockName).water;
    }

    @Override
    public boolean isTransparent(String blockName)
    {
        return this.props(blockName).transparent;
    }

    @Override
    public boolean isInvisible(String blockName)
    {
        return this.props(blockName).invisible;
    }

    @Override
    public boolean shouldOverlay(String blockName)
    {
        return this.props(blockName).overlay;
    }

    @Override
    public boolean hasVanillaColor(String blockName)
    {
        return this.props(blockName).vanillaColor;
    }

    @Override
    public boolean isGrassBlock(String blockName)
    {
        return bare(blockName).equals("grass_block");
    }

    @Override
    public boolean isGlowing(String blockName)
    {
        return this.props(blockName).glowing;
    }

    @Override
    public boolean isTranslucentFluid(String blockName)
    {
        return this.props(blockName).water;
    }

    @Override
    public boolean isWaterloggedSurface(String blockName, Map<String, String> properties)
    {
        String b = bare(blockName);
        if (WATER_NAMES.contains(b) || INVISIBLE.contains(b)) return false;
        return properties != null && "true".equalsIgnoreCase(properties.get("waterlogged"));
    }

    @Override
    public boolean isWaterInheriting(String blockName)
    {
        return this.props(blockName).waterInheriting;
    }

    @Override
    public int getLightBlock(String blockName)
    {
        return this.props(blockName).lightBlock;
    }
}
