package net.camacraft.fullstop.gametest;

import com.mojang.logging.LogUtils;
import net.camacraft.camafy.weight.Weights;
import net.camacraft.fullstop.FullStop;
import net.camacraft.fullstop.FullStopConfig;
import net.camacraft.fullstop.server.physics.interaction.ThrownItemImpacts;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.slf4j.Logger;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thrown items crack and break glass (2.0.9, {@code server.physics.interaction.ThrownItemImpacts}): an item flung at a
 * glass block 1.4 blocks away, its energy half its stack's weight (Camafy's: a block of gold 19.3 kg from Valkyrien
 * Skies' masses) times its speed into the glass squared against {@code thrownItemGlassBreakJoules} (5000 J). A gold
 * block at 26 m/s (a full Better Toss throw) breaks the glass and drops no glass; at 17 m/s it cracks it, and a second
 * such throw breaks it; an iron block at 26 m/s cracks it; a feather and stone are untouched; a pane breaks like a
 * block; a break a protection refuses leaves the glass standing (a crack may show, as a body's does); the switch off leaves it alone; a crack
 * fades. Opt-in: {@code gradlew runGameTestServer -PshipTests -PtestOnly=ThrownGlassTests}.
 */
@GameTestHolder(FullStop.MODID)
@PrefixGameTestTemplate(false)
public final class ThrownGlassTests {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String FLAT = "flat_48x8x48";
    private static final String BATCH = "fullstop_thrown_glass";
    private static final String BATCH_OFF = "fullstop_thrown_glass_off";
    private static final String BATCH_FADE = "fullstop_thrown_glass_fade";
    private static final int TIMEOUT = 300;

    /** Positions whose break events the refusal test cancels. */
    private static final Set<BlockPos> REFUSED = ConcurrentHashMap.newKeySet();
    private static boolean listening;

    private ThrownGlassTests() {
    }

    private static synchronized void listen() {
        if (listening) return;
        listening = true;
        MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.NORMAL, false, BlockEvent.BreakEvent.class, event -> {
            if (REFUSED.contains(event.getPos())) event.setCanceled(true);
        });
    }

    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aGoldBlockThrownHardBreaksGlassAndDropsNone(GameTestHelper helper) {
        double kg = Weights.stackMassKg(new ItemStack(Items.GOLD_BLOCK));
        helper.assertTrue(kg > 10.0, "a block of gold weighs only " + kg + " kg here: Valkyrien Skies' masses are missing");
        throwAt(helper, 0, Blocks.GLASS, Items.GOLD_BLOCK, 1.3, (level, glass) -> {
            helper.assertTrue(level.getBlockState(glass).isAir(), "the glass stands: " + level.getBlockState(glass));
            int drops = 0;
            for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, new AABB(glass).inflate(4))) {
                if (item.getItem().is(Items.GLASS)) drops += item.getItem().getCount();
            }
            helper.assertTrue(drops == 0, drops + " glass dropped (none without silk touch)");
        });
    }

    /** The strike itself, without a flight: what a gold block at 26 and 17 m/s does to glass. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aStrikeAtGlass(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos o = rig(helper, 10, Blocks.GLASS);
        FallTableTests.whenTicking(helper, o)
                .thenExecute(() -> {
                    BlockPos hard = o.east(2).above(), gentle = o.east(2).above(2);
                    ItemEntity gold = new ItemEntity(level, o.getX() + 1.8, o.getY() + 1.1, o.getZ() + 0.5, new ItemStack(Items.GOLD_BLOCK));
                    ThrownItemImpacts.Outcome a = ThrownItemImpacts.strike(level, hard, level.getBlockState(hard), gold,
                            new net.minecraft.world.phys.Vec3(1.3, 0, 0), 26.0);
                    ThrownItemImpacts.Outcome b = ThrownItemImpacts.strike(level, gentle, level.getBlockState(gentle), gold,
                            new net.minecraft.world.phys.Vec3(0.85, 0, 0), 17.0);
                    BlockPos found = ThrownItemImpacts.struckForTest(level, new AABB(o.getX() + 1.75, o.getY() + 0.1, o.getZ() + 0.375,
                            o.getX() + 2.0 - 1.0e-7, o.getY() + 0.35, o.getZ() + 0.625), net.minecraft.core.Direction.EAST);
                    LOGGER.info("[FullStop gametest] strikes: 26 m/s {}, 17 m/s {} (crack {}), the block found past an item's east face: {}",
                            a, b, String.format(Locale.ROOT, "%.2f", ThrownItemImpacts.crackAt(level, gentle)), found);
                    helper.assertTrue(a == ThrownItemImpacts.Outcome.BROKEN, "26 m/s: " + a);
                    helper.assertTrue(b == ThrownItemImpacts.Outcome.CRACKED, "17 m/s: " + b);
                    helper.assertTrue(o.east(2).equals(found), "the block past the face: " + found);
                })
                .thenSucceed();
    }

    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aGoldBlockThrownGentlyCracksGlass(GameTestHelper helper) {
        throwAt(helper, 1, Blocks.GLASS, Items.GOLD_BLOCK, 0.85, (level, glass) -> {
            double crack = ThrownItemImpacts.crackAt(level, glass);
            helper.assertTrue(level.getBlockState(glass).is(Blocks.GLASS), "the glass broke at 17 m/s");
            helper.assertTrue(crack > 0.4 && crack < 0.7, "the crack is " + crack + " of a break");
        });
    }

    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void twoGentleThrowsBreakGlass(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos o = rig(helper, 2, Blocks.GLASS);
        BlockPos glass = o.east(2).above();
        ItemEntity[] first = new ItemEntity[1];
        double[] after = new double[1];
        FallTableTests.whenTicking(helper, o)
                .thenExecute(() -> first[0] = fling(level, o, Items.GOLD_BLOCK, 0.85))
                .thenExecuteAfter(12, () -> {
                    after[0] = ThrownItemImpacts.crackAt(level, glass);
                    first[0].discard();
                    fling(level, o, Items.GOLD_BLOCK, 0.85);
                })
                .thenExecuteAfter(12, () -> {
                    LOGGER.info("[FullStop gametest] two gold blocks at 17 m/s: crack {} after the first, glass {} after the second",
                            String.format(Locale.ROOT, "%.2f", after[0]), level.getBlockState(glass));
                    helper.assertTrue(after[0] > 0.4, "the first throw cracked only " + after[0]);
                    helper.assertTrue(level.getBlockState(glass).isAir(), "the second throw didn't break the cracked glass");
                })
                .thenSucceed();
    }

    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void anIronBlockThrownHardCracksGlass(GameTestHelper helper) {
        throwAt(helper, 3, Blocks.GLASS, Items.IRON_BLOCK, 1.3, (level, glass) -> {
            double crack = ThrownItemImpacts.crackAt(level, glass);
            helper.assertTrue(level.getBlockState(glass).is(Blocks.GLASS), "an iron block broke the glass");
            helper.assertTrue(crack > 0.3, "an iron block at 26 m/s cracked only " + crack);
        });
    }

    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aFeatherNeverCracksGlass(GameTestHelper helper) {
        throwAt(helper, 4, Blocks.GLASS, Items.FEATHER, 1.3, (level, glass) -> {
            helper.assertTrue(level.getBlockState(glass).is(Blocks.GLASS), "a feather broke the glass");
            helper.assertTrue(ThrownItemImpacts.crackAt(level, glass) == 0.0, "a feather cracked the glass");
        });
    }

    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aGoldBlockBreaksAPane(GameTestHelper helper) {
        throwAt(helper, 5, Blocks.GLASS_PANE, Items.GOLD_BLOCK, 1.3, (level, glass) ->
                helper.assertTrue(level.getBlockState(glass).isAir(), "the pane stands: " + level.getBlockState(glass)));
    }

    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void stoneIsNotGlass(GameTestHelper helper) {
        throwAt(helper, 6, Blocks.STONE, Items.GOLD_BLOCK, 1.3, (level, glass) ->
                helper.assertTrue(level.getBlockState(glass).is(Blocks.STONE), "a gold block broke stone"));
    }

    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aRefusedBreakLeavesTheGlassStanding(GameTestHelper helper) {
        listen();
        BlockPos column = rig(helper, 7, Blocks.GLASS).east(2);
        for (int y = 0; y < 3; y++) REFUSED.add(column.above(y));
        throwAt(helper, 7, Blocks.GLASS, Items.GOLD_BLOCK, 1.3, (level, at) -> {
            for (int y = 0; y < 3; y++) {
                REFUSED.remove(column.above(y));
                helper.assertTrue(level.getBlockState(column.above(y)).is(Blocks.GLASS), "a break the protection refused happened at " + y);
            }
        });
    }

    @GameTest(template = FLAT, batch = BATCH_OFF, timeoutTicks = TIMEOUT)
    public static void withTheSwitchOffGlassIsLeftAlone(GameTestHelper helper) {
        FullStopConfig.SERVER.thrownItemsBreakGlass.set(false);
        throwAt(helper, 8, Blocks.GLASS, Items.GOLD_BLOCK, 1.3, (level, glass) -> {
            FullStopConfig.SERVER.thrownItemsBreakGlass.set(true);
            helper.assertTrue(level.getBlockState(glass).is(Blocks.GLASS), "the switch is off and the glass broke");
        });
    }

    @GameTest(template = FLAT, batch = BATCH_FADE, timeoutTicks = TIMEOUT)
    public static void aCrackFades(GameTestHelper helper) {
        FullStopConfig.SERVER.thrownItemGlassCrackSeconds.set(1);
        ServerLevel level = helper.getLevel();
        BlockPos o = rig(helper, 9, Blocks.GLASS);
        BlockPos glass = o.east(2).above();
        double[] crack = new double[3];
        FallTableTests.whenTicking(helper, o)
                .thenExecute(() -> fling(level, o, Items.GOLD_BLOCK, 0.85))
                .thenExecuteAfter(12, () -> crack[0] = ThrownItemImpacts.crackAt(level, glass))
                .thenExecuteAfter(30, () -> crack[1] = ThrownItemImpacts.crackAt(level, glass))
                .thenExecuteAfter(40, () -> {
                    crack[2] = ThrownItemImpacts.crackAt(level, glass);
                    FullStopConfig.SERVER.thrownItemGlassCrackSeconds.set(5);
                    LOGGER.info("[FullStop gametest] a crack held 1 s: {} at 12 ticks, {} at 42, {} at 82",
                            String.format(Locale.ROOT, "%.2f", crack[0]), String.format(Locale.ROOT, "%.2f", crack[1]),
                            String.format(Locale.ROOT, "%.2f", crack[2]));
                    helper.assertTrue(crack[0] > 0.4, "no crack to fade: " + crack[0]);
                    helper.assertTrue(crack[1] < crack[0] && crack[1] > 0.0, "the crack didn't fade gradually: " + crack[1]);
                    helper.assertTrue(crack[2] == 0.0, "the crack is still there: " + crack[2]);
                })
                .thenSucceed();
    }

    // ------------------------------------------------------------------
    // Rigs
    // ------------------------------------------------------------------

    private interface Check {
        void accept(ServerLevel level, BlockPos glass);
    }

    /** A stone floor, a column of {@code target} three high 2 blocks east of the throw. */
    private static BlockPos rig(GameTestHelper helper, int laneIndex, Block target) {
        ServerLevel level = helper.getLevel();
        BlockPos o = FallTableTests.lane(helper, 40 + laneIndex);
        for (BlockPos p : BlockPos.betweenClosed(o.offset(-3, -2, -3), o.offset(10, -1, 3))) {
            level.setBlock(p, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
        }
        for (BlockPos p : BlockPos.betweenClosed(o.offset(-3, 0, -3), o.offset(10, 6, 3))) {
            level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        for (int y = 0; y < 3; y++) level.setBlock(o.east(2).above(y), target.defaultBlockState(), Block.UPDATE_ALL);
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, new AABB(o).inflate(8))) item.discard();
        return o;
    }

    /** One {@code item} thrown east at {@code speed} blocks a tick from the middle of the lane, a block up. */
    private static ItemEntity fling(ServerLevel level, BlockPos o, Item item, double speed) {
        ItemEntity thrown = new ItemEntity(level, o.getX() + 0.5, o.getY() + 1.1, o.getZ() + 0.5, new ItemStack(item));
        thrown.setDeltaMovement(speed, 0.0, 0.0);
        thrown.setPickUpDelay(40);
        level.addFreshEntity(thrown);
        return thrown;
    }

    private static void throwAt(GameTestHelper helper, int laneIndex, Block target, Item item, double speed, Check check) {
        ServerLevel level = helper.getLevel();
        BlockPos o = rig(helper, laneIndex, target);
        BlockPos glass = o.east(2).above();
        ItemEntity[] thrown = new ItemEntity[1];
        StringBuilder path = new StringBuilder();
        net.minecraft.world.phys.Vec3[] last = new net.minecraft.world.phys.Vec3[1];
        boolean[] hit = new boolean[1];
        boolean[] missed = new boolean[1];
        FallTableTests.whenTicking(helper, o)
                .thenExecute(() -> {
                    thrown[0] = fling(level, o, item, speed);
                    last[0] = thrown[0].getDeltaMovement();
                })
                .thenExecuteFor(12, () -> {
                    ItemEntity e = thrown[0];
                    path.append(String.format(Locale.ROOT, " [x %.3f y %.3f dx %.3f h %s v %s %s]", e.getX() - o.getX(), e.getY() - o.getY(),
                            e.getDeltaMovement().x, e.horizontalCollision, e.verticalCollision, e.isRemoved() ? "removed" : ""));
                    // the move's own judgement missed it: the same judgement asked here, to tell the two apart
                    if (!hit[0] && e.horizontalCollision) {
                        hit[0] = true;
                        if (level.getBlockState(glass).is(target) && ThrownItemImpacts.crackAt(level, glass) == 0.0
                                && target != Blocks.STONE && item != Items.FEATHER && !REFUSED.contains(glass)
                                && FullStopConfig.SERVER.thrownItemsBreakGlass.get()) {
                            path.append(" MISSED BY THE MOVE; asked again: ").append(ThrownItemImpacts.afterTick(e, last[0]));
                            missed[0] = true;
                        }
                    }
                    last[0] = e.getDeltaMovement();
                })
                .thenExecute(() -> {
                    LOGGER.info("[FullStop gametest] flight of {} at {}:{}", net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(item), speed, path);
                    LOGGER.info("[FullStop gametest] {} ({} kg) thrown at {} m/s at {}: {} after, crack {}",
                            net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(item),
                            String.format(Locale.ROOT, "%.2f", Weights.stackMassKg(new ItemStack(item))),
                            String.format(Locale.ROOT, "%.1f", speed * 20.0),
                            net.minecraftforge.registries.ForgeRegistries.BLOCKS.getKey(target), level.getBlockState(glass),
                            String.format(Locale.ROOT, "%.2f", ThrownItemImpacts.crackAt(level, glass)));
                    helper.assertTrue(!missed[0], "the item's own move didn't judge its hit:" + path);
                    check.accept(level, glass);
                })
                .thenSucceed();
    }
}
