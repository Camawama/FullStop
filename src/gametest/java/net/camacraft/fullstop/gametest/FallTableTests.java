package net.camacraft.fullstop.gametest;

import com.mojang.logging.LogUtils;
import net.camacraft.fullstop.FullStop;
import net.camacraft.fullstop.FullStopConfig;
import net.camacraft.fullstop.server.physics.damage.KineticDamageCalculator;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestSequence;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * The landing table (2.0.9, {@code fallCurve} VANILLA): falls of up to 3 blocks never hurt, damage starts at about the
 * speed of a 3.5 to 4-block fall, and longer falls cost about what vanilla's {@code ceil(distance - 3)} does. Two
 * tables: a player's, worked out with {@link KineticDamageCalculator#fallExceedance} from the speed a player lands at
 * (the speed of its landing tick, which its client reports; a mob's is measured a tick earlier), and villagers really
 * dropped onto stone pads from each height, with the linear curve of 2.0.8 beside them. Then what changes a landing:
 * Jump Boost, Feather Falling, Slow Falling, water, hay and a bed. Opt-in with the rest:
 * {@code gradlew runGameTestServer -PshipTests -PtestOnly=FallTableTests}.
 */
@GameTestHolder(FullStop.MODID)
@PrefixGameTestTemplate(false)
public final class FallTableTests {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String FLAT = "flat_48x8x48";
    private static final String BATCH = "fullstop_fall_table";
    /** Tests that set the curve back to LINEAR have a batch of their own: a batch's tests run at once. */
    private static final String BATCH_LINEAR = "fullstop_fall_table_linear";
    private static final int TIMEOUT = 900;
    private static final float HEALTH = 1000.0f;
    private static final int SPACING = 5;
    /** Stone's hardness 1.5 bills 0.5 + 1.5 / 4 = 0.875 of a landing, times Full Stop's 1.07. */
    private static final double STONE = (0.5 + 1.5 / 4.0) * 1.07;

    private static final double[] HEIGHTS = {2, 3, 3.5, 4, 4.5, 5, 6, 8, 10, 12, 20};

    private FallTableTests() {
    }

    // ------------------------------------------------------------------
    // A player's table, from the curve
    // ------------------------------------------------------------------

    /**
     * A player lands at the speed of the tick it hits the ground with (its client reports the velocity it moves with):
     * 13.03 m/s from 3 blocks, 14.34 from 3.5 and 4, 16.88 from 5. Onto stone, before armour: 0 up to 3 blocks and a
     * jump off a 2-block ledge (3.25 blocks, 12.98 m/s), then 1 (the floor), about 2, 3, 5, 7 and 16.
     */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = 100)
    public static void aPlayersFallTableOntoStone(GameTestHelper helper) {
        StringBuilder table = new StringBuilder();
        List<String> problems = new ArrayList<>();
        double floor = FullStopConfig.SERVER.minimumFallDamage.get();
        for (double h : new double[]{2, 2.5, 3, 3.25, 3.5, 4, 5, 6, 8, 10, 12, 20}) {
            boolean jump = h == 3.25;
            double v = jump ? jumpLandingMps(2.0) : landingMps(h);
            double points = KineticDamageCalculator.fallExceedance(v, 0.0) * STONE;
            double billed = points <= 0 ? 0.0 : Math.max(points, floor);
            double linear = Math.max(v - FullStopConfig.SERVER.velocityDamageThresholdVertical.get(), 0.0) * STONE;
            double linearBilled = linear <= 0 ? 0.0 : Math.max(linear, FullStopConfig.SERVER.minimumSolidImpactDamage.get());
            int vanilla = Math.max(0, (int) Math.ceil(h - 3.0));
            table.append(String.format(Locale.ROOT, "%n  %5.2f blocks%s: lands at %5.2f m/s, billed %5.2f (2.0.8: %5.2f, vanilla %d)",
                    h, jump ? " (jump off 2)" : "", v, billed, linearBilled, vanilla));
            if (h <= 3.25 && billed > 0) problems.add(String.format(Locale.ROOT, "a %.2f-block fall costs %.2f", h, billed));
            if (h >= 3.5 && h <= 4 && billed < 1.0) problems.add(String.format(Locale.ROOT, "a %.2f-block fall costs nothing", h));
            if (h >= 5 && Math.abs(billed - vanilla) > 1.5) {
                problems.add(String.format(Locale.ROOT, "a %.0f-block fall costs %.2f, vanilla %d", h, billed, vanilla));
            }
        }
        LOGGER.info("[FullStop gametest] a player's landings onto stone:{}", table);
        helper.assertTrue(problems.isEmpty(), String.join("; ", problems));
        helper.succeed();
    }

    /** The speed (m/s) a body walking off a ledge {@code h} blocks high hits the ground with: its landing tick's. */
    static double landingMps(double h) {
        double v = 0.0, d = 0.0;
        while (true) {
            v = (v + 0.08) * 0.98;
            if (d + v >= h) return v * 20.0;
            d += v;
        }
    }

    /** The same for a body that jumps (0.42 blocks a tick up) off a ledge {@code h} blocks high. */
    static double jumpLandingMps(double h) {
        double v = -0.42, y = 0.0;
        while (true) {
            if (v > 0 && y + v >= h) return v * 20.0;
            y += v;
            v = (v + 0.08) * 0.98;
        }
    }

    // ------------------------------------------------------------------
    // Villagers dropped
    // ------------------------------------------------------------------

    /**
     * Villagers dropped from each height onto stone. A mob is measured a tick before its landing tick, a little slower
     * than a player: nothing up to 4 blocks, damage from 4.5, about 1.5 to 2.5 under vanilla's past it.
     */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void villagersDroppedOntoStone(GameTestHelper helper) {
        dropAll(helper, 0, HEIGHTS, Blocks.STONE, m -> {
        }, (h, lost) -> {
            int vanilla = Math.max(0, (int) Math.ceil(h - 3.0));
            if (h <= 4.0) return lost == 0.0 ? null : String.format(Locale.ROOT, "a %.1f-block fall cost %.2f", h, lost);
            if (lost < 1.0) return String.format(Locale.ROOT, "a %.1f-block fall cost nothing", h);
            if (lost > vanilla + 0.5) return String.format(Locale.ROOT, "a %.1f-block fall cost %.2f, more than vanilla's %d", h, lost, vanilla);
            if (lost < vanilla - 3.5) return String.format(Locale.ROOT, "a %.1f-block fall cost only %.2f (vanilla %d)", h, lost, vanilla);
            return null;
        }, "onto stone");
    }

    /** The same on the linear curve of 2.0.8, for the record: a 4-block fall costs the solid floor's 2. */
    @GameTest(template = FLAT, batch = BATCH_LINEAR, timeoutTicks = TIMEOUT)
    public static void villagersDroppedOntoStoneOnTheLinearCurve(GameTestHelper helper) {
        FullStopConfig.SERVER.fallCurve.set(FullStopConfig.FallCurve.LINEAR);
        dropAll(helper, 1, HEIGHTS, Blocks.STONE, m -> {
        }, (h, lost) -> {
            FullStopConfig.SERVER.fallCurve.set(FullStopConfig.FallCurve.VANILLA);
            if (h == 4.0 && lost < 2.0) return "the linear curve no longer bills a 4-block fall the floor's 2: " + lost;
            return null;
        }, "onto stone, linear curve");
    }

    /** Jump Boost II takes two blocks off a fall, as in vanilla: 5 blocks cost nothing, 6 at most the floor. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void jumpBoostRaisesTheSafeHeight(GameTestHelper helper) {
        dropAll(helper, 2, new double[]{5, 6, 8}, Blocks.STONE,
                m -> m.addEffect(new MobEffectInstance(MobEffects.JUMP, 2400, 1, false, false)),
                (h, lost) -> {
                    if (h == 5 && lost > 0) return "Jump Boost II, 5 blocks: " + lost;
                    if (h == 6 && lost > 1.0) return "Jump Boost II, 6 blocks: " + lost;
                    if (h == 8 && (lost <= 0 || lost > 3.0)) return "Jump Boost II, 8 blocks: " + lost;
                    return null;
                }, "onto stone, Jump Boost II");
    }

    /** Feather Falling IV boots take most of a 10 and a 20-block landing. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void featherFallingTakesMostOfALanding(GameTestHelper helper) {
        dropAll(helper, 3, new double[]{10, 20}, Blocks.STONE, m -> {
            ItemStack boots = new ItemStack(Items.IRON_BOOTS);
            boots.enchant(Enchantments.FALL_PROTECTION, 4);
            m.setItemSlot(EquipmentSlot.FEET, boots);
        }, (h, lost) -> {
            if (h == 10 && lost > 2.0) return "Feather Falling IV, 10 blocks: " + lost;
            if (h == 20 && (lost > 4.0)) return "Feather Falling IV, 20 blocks: " + lost;
            return null;
        }, "onto stone, Feather Falling IV");
    }

    /** Slow Falling: no landing hurts. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void slowFallingNeverHurts(GameTestHelper helper) {
        dropAll(helper, 4, new double[]{10, 20}, Blocks.STONE,
                m -> m.addEffect(new MobEffectInstance(MobEffects.SLOW_FALLING, 2400, 0, false, false)),
                (h, lost) -> lost > 0 ? "Slow Falling, " + h + " blocks: " + lost : null, "onto stone, Slow Falling");
    }

    /** Water three deep, a hay bale, a bed: 20 blocks into water and onto a bed cost nothing, onto hay well under a third. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void waterHayAndBedSoftenALanding(GameTestHelper helper) {
        softLandings(helper, 5, false);
    }

    /** The same on the linear curve of 2.0.8 (its own batch: it sets the curve), for comparison. */
    @GameTest(template = FLAT, batch = BATCH_LINEAR + "_soft", timeoutTicks = TIMEOUT)
    public static void waterHayAndBedOnTheLinearCurve(GameTestHelper helper) {
        FullStopConfig.SERVER.fallCurve.set(FullStopConfig.FallCurve.LINEAR);
        softLandings(helper, 6, true);
    }

    private static void softLandings(GameTestHelper helper, int laneIndex, boolean linear) {
        ServerLevel level = helper.getLevel();
        BlockPos o = lane(helper, laneIndex);
        String[] names = {"stone", "water", "hay", "bed"};
        double[] lost = new double[names.length];
        LivingEntity[] bodies = new LivingEntity[names.length];
        clear(level, o, names.length);
        for (int i = 0; i < names.length; i++) {
            BlockPos pad = o.offset(i * SPACING, 0, 0);
            for (BlockPos p : BlockPos.betweenClosed(pad.offset(-1, -1, -1), pad.offset(1, -1, 1))) {
                level.setBlock(p, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
            }
            switch (names[i]) {
                case "water" -> {
                    for (BlockPos p : BlockPos.betweenClosed(pad.offset(-1, -3, -1), pad.offset(1, -1, 1))) {
                        level.setBlock(p, Blocks.WATER.defaultBlockState(), Block.UPDATE_ALL);
                    }
                }
                case "hay" -> level.setBlock(pad.below(), Blocks.HAY_BLOCK.defaultBlockState(), Block.UPDATE_ALL);
                case "bed" -> {
                    BlockState foot = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.PART, BedPart.FOOT);
                    level.setBlock(pad.below(), foot, Block.UPDATE_ALL);
                    level.setBlock(pad.below().relative(foot.getValue(BedBlock.FACING)), foot.setValue(BedBlock.PART, BedPart.HEAD), Block.UPDATE_ALL);
                }
                default -> {
                }
            }
        }
        whenTicking(helper, o)
                .thenExecute(() -> {
                    for (int i = 0; i < names.length; i++) {
                        bodies[i] = villager(level, Vec3.atBottomCenterOf(o.offset(i * SPACING, 20, 0)), m -> {
                        });
                    }
                })
                .thenExecuteAfter(120, () -> {
                    StringBuilder table = new StringBuilder();
                    for (int i = 0; i < names.length; i++) {
                        lost[i] = HEALTH - bodies[i].getHealth();
                        table.append(String.format(Locale.ROOT, " %s %.2f", names[i], lost[i]));
                        bodies[i].discard();
                    }
                    if (linear) FullStopConfig.SERVER.fallCurve.set(FullStopConfig.FallCurve.VANILLA);
                    LOGGER.info("[FullStop gametest] villagers dropped 20 blocks ({} curve; the water 3 deep over stone):{}",
                            linear ? "linear" : "vanilla", table);
                    if (linear) return;
                    helper.assertTrue(lost[0] >= 10.0, "the 20-block control onto stone cost only " + lost[0]);
                    helper.assertTrue(lost[2] > 0.0 && lost[2] < lost[0] / 2.0, "20 blocks onto hay cost " + lost[2] + " (stone " + lost[0] + ")");
                    helper.assertTrue(lost[3] == 0.0, "20 blocks onto a bed cost " + lost[3]);
                })
                .thenSucceed();
    }

    // ------------------------------------------------------------------
    // Rigs
    // ------------------------------------------------------------------

    private interface Judge {
        /** A problem with the landing from {@code h} blocks that cost {@code lost}, or null. */
        String judge(double h, double lost);
    }

    /** Villagers dropped from each of {@code heights} onto pads of {@code floor} side by side; each landing judged. */
    private static void dropAll(GameTestHelper helper, int laneIndex, double[] heights, Block floor, Consumer<Mob> setup,
                                Judge judge, String what) {
        ServerLevel level = helper.getLevel();
        BlockPos o = lane(helper, laneIndex);
        clear(level, o, heights.length);
        for (int i = 0; i < heights.length; i++) {
            BlockPos pad = o.offset(i * SPACING, 0, 0);
            for (BlockPos p : BlockPos.betweenClosed(pad.offset(-1, -1, -1), pad.offset(1, -1, 1))) {
                level.setBlock(p, floor.defaultBlockState(), Block.UPDATE_ALL);
            }
        }
        LivingEntity[] bodies = new LivingEntity[heights.length];
        whenTicking(helper, o)
                .thenExecute(() -> {
                    for (int i = 0; i < heights.length; i++) {
                        bodies[i] = villager(level, new Vec3(o.getX() + i * SPACING + 0.5, o.getY() + heights[i], o.getZ() + 0.5), setup);
                    }
                })
                .thenWaitUntil(() -> {
                    for (LivingEntity body : bodies) {
                        helper.assertTrue(body.onGround() && body.getDeltaMovement().y > -0.1, "still falling");
                    }
                })
                .thenExecuteAfter(30, () -> {
                    String curve = FullStopConfig.SERVER.fallCurve.get().name();
                    StringBuilder table = new StringBuilder();
                    List<String> problems = new ArrayList<>();
                    for (int i = 0; i < heights.length; i++) {
                        double lost = HEALTH - bodies[i].getHealth();
                        table.append(String.format(Locale.ROOT, "%n  %4.1f blocks: %5.2f (vanilla %d)", heights[i], lost,
                                Math.max(0, (int) Math.ceil(heights[i] - 3.0))));
                        String problem = judge.judge(heights[i], lost);
                        if (problem != null) problems.add(problem);
                        bodies[i].discard();
                    }
                    LOGGER.info("[FullStop gametest] villagers dropped {} (curve {}):{}", what, curve, table);
                    helper.assertTrue(problems.isEmpty(), String.join("; ", problems));
                })
                .thenSucceed();
    }

    private static void clear(ServerLevel level, BlockPos o, int pads) {
        for (BlockPos p : BlockPos.betweenClosed(o.offset(-3, -4, -3), o.offset(pads * SPACING + 2, -2, 3))) {
            level.setBlock(p, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
        }
        for (BlockPos p : BlockPos.betweenClosed(o.offset(-3, -1, -3), o.offset(pads * SPACING + 2, 24, 3))) {
            level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
    }

    private static LivingEntity villager(ServerLevel level, Vec3 at, Consumer<Mob> setup) {
        Mob mob = EntityType.VILLAGER.create(level);
        if (mob == null) throw new IllegalStateException("no villager");
        mob.moveTo(at.x, at.y, at.z, -90.0f, 0.0f);
        mob.goalSelector.removeAllGoals(g -> true);
        mob.setPersistenceRequired();
        mob.getAttribute(Attributes.MAX_HEALTH).setBaseValue(HEALTH);
        mob.setHealth(HEALTH);
        setup.accept(mob);
        level.addFreshEntity(mob);
        return mob;
    }

    /** A lane of its own for each rig, clear of the other suites' lanes (theirs: 4096 + 3072 + n * 256, n up to 310). */
    static BlockPos lane(GameTestHelper helper, int lane) {
        ServerLevel level = helper.getLevel();
        BlockPos plot = helper.absolutePos(BlockPos.ZERO);
        int groundTop = level.getMinBuildHeight() + 4;
        BlockPos o = new BlockPos(plot.getX() + 8, groundTop, plot.getZ() + 4096 + 3072 + (400 + lane) * 256);
        for (int cx = (o.getX() - 16) >> 4; cx <= (o.getX() + 72) >> 4; cx++) {
            for (int cz = (o.getZ() - 16) >> 4; cz <= (o.getZ() + 16) >> 4; cz++) {
                level.setChunkForced(cx, cz, true);
                level.getChunk(cx, cz);
            }
        }
        return o;
    }

    static GameTestSequence whenTicking(GameTestHelper helper, BlockPos o) {
        return helper.startSequence().thenWaitUntil(() -> helper.assertTrue(
                helper.getLevel().isPositionEntityTicking(o.above(10)) && helper.getLevel().isPositionEntityTicking(o.above(40))
                        && helper.getLevel().isPositionEntityTicking(o.offset(60, 10, 0)),
                "the lane doesn't tick entities yet"));
    }
}
