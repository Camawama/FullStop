package net.camacraft.fullstop.gametest;

import com.mojang.logging.LogUtils;
import net.camacraft.fullstop.FullStop;
import net.camacraft.fullstop.common.physics.rules.PointedBlocks;
import net.camacraft.fullstop.server.physics.damage.FullStopDamageSources;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.slf4j.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * A death a damaging block dealt to a body that had just slammed into it carries the slam's speed, as Full Stop's own
 * impact deaths do (2.0.9, {@code server.physics.damage.ImpactDeaths}; only contact damage, {@code #fullstop:impact_speed},
 * since 2.0.10): villagers with 1 health run into a cactus at 9 m/s (under the wall damage threshold, so the cactus
 * kills), and the controls: a drop onto magma, a slow walk into the cactus, and a fast landing followed by a death of
 * another kind ({@code /kill}, burning, a fire, lava, a zombie's blow) or by a cactus's prick. And the
 * pointed blocks' own hit (Supplementaries' spikes met from inside their block) names its speed. Each death's message is
 * read as it is made ({@code LivingDeathEvent}: the combat tracker's message). Opt-in:
 * {@code gradlew runGameTestServer -PshipTests -PtestOnly=ImpactDeathTests}.
 */
@GameTestHolder(FullStop.MODID)
@PrefixGameTestTemplate(false)
public final class ImpactDeathTests {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String FLAT = "flat_48x8x48";
    private static final String BATCH = "fullstop_impact_deaths";
    private static final int TIMEOUT = 400;
    private static final int SPACING = 6;

    /** The death message of each body as it died, by its id. */
    private static final Map<UUID, Component> MESSAGES = new ConcurrentHashMap<>();
    private static boolean listening;

    private ImpactDeathTests() {
    }

    private static synchronized void listen() {
        if (listening) return;
        listening = true;
        MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST, false, LivingDeathEvent.class, event -> {
            if (!event.getEntity().level().isClientSide) {
                MESSAGES.put(event.getEntity().getUUID(), event.getEntity().getCombatTracker().getDeathMessage());
            }
        });
    }

    /**
     * Dropped 4 blocks onto magma (13 m/s): magma's hit kills, and heat names no speed (2.0.10; 2.0.9 said "discovered
     * the floor was lava (going 13.03 m/s)").
     */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aVillagerDroppedOntoMagmaDiesWithoutASpeed(GameTestHelper helper) {
        dies(helper, 0, Blocks.MAGMA_BLOCK, 4.0, Vec3.ZERO, null, (message, speed) -> {
            if (!key(message).equals("death.attack.hotFloor")) return "not magma's message: " + key(message);
            return speed == null ? null : "magma shows a speed: \"" + message.getString() + "\"";
        });
    }

    /** A fast landing followed by a fire's hit ("went up in flames": a fire block, a campfire): no speed. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aFireJustAfterALandingShowsNoSpeed(GameTestHelper helper) {
        dies(helper, 6, Blocks.STONE, 4.0, Vec3.ZERO, v -> v.level().damageSources().inFire(), (message, speed) -> {
            if (!key(message).equals("death.attack.inFire")) return "not the fire's message: " + key(message);
            return speed == null ? null : "a fire shows a speed: \"" + message.getString() + "\"";
        });
    }

    /** A fast landing followed by lava's hit: no speed. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void lavaJustAfterALandingShowsNoSpeed(GameTestHelper helper) {
        dies(helper, 7, Blocks.STONE, 4.0, Vec3.ZERO, v -> v.level().damageSources().lava(), (message, speed) ->
                speed == null ? null : "lava shows a speed: \"" + message.getString() + "\"");
    }

    /** The positive control of the three above: a fast landing followed by a cactus's prick names the speed. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aCactusJustAfterALandingNamesTheSpeed(GameTestHelper helper) {
        dies(helper, 8, Blocks.STONE, 4.0, Vec3.ZERO, v -> v.level().damageSources().cactus(), (message, speed) ->
                speed != null ? null : "no speed in \"" + message.getString() + "\"");
    }

    /** Run into a cactus at 9 m/s (Full Stop's wall damage starts at 10.5): the cactus's prick kills, at that speed. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aVillagerRunIntoACactusDiesAtItsSpeed(GameTestHelper helper) {
        dies(helper, 1, Blocks.CACTUS, 0.0, new Vec3(0.45, 0, 0), null, (message, speed) -> {
            if (speed == null) return "no speed in \"" + message.getString() + "\"";
            if (!key(message).equals("death.attack.cactus")) return "not the cactus's message: " + key(message);
            return speed >= 8.0 && speed <= 10.0 ? null : "the speed shown is " + speed;
        });
    }

    /** The control: walked into the cactus at 2 m/s, the prick's message is its own. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aVillagerWalkingIntoACactusDiesWithoutASpeed(GameTestHelper helper) {
        dies(helper, 2, Blocks.CACTUS, 0.0, new Vec3(0.1, 0, 0), null, (message, speed) ->
                speed == null ? null : "a walk into a cactus shows a speed: \"" + message.getString() + "\"");
    }

    /** A fast landing followed by /kill: "was killed", without a speed (#fullstop:no_impact_speed). */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aKillJustAfterALandingShowsNoSpeed(GameTestHelper helper) {
        dies(helper, 3, Blocks.STONE, 4.0, Vec3.ZERO, v -> v.level().damageSources().genericKill(), (message, speed) ->
                speed == null ? null : "/kill shows a speed: \"" + message.getString() + "\"");
    }

    /** A fast landing followed by burning to death: no speed (a state, not a contact). */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void burningJustAfterALandingShowsNoSpeed(GameTestHelper helper) {
        dies(helper, 4, Blocks.STONE, 4.0, Vec3.ZERO, v -> v.level().damageSources().onFire(), (message, speed) ->
                speed == null ? null : "burning shows a speed: \"" + message.getString() + "\"");
    }

    /** A fast landing followed by a zombie's blow: the zombie's message, no speed (an entity struck it). */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = TIMEOUT)
    public static void aBlowJustAfterALandingShowsNoSpeed(GameTestHelper helper) {
        dies(helper, 5, Blocks.STONE, 4.0, Vec3.ZERO, v -> {
            Zombie zombie = EntityType.ZOMBIE.create(v.level());
            if (zombie == null) throw new IllegalStateException("no zombie");
            zombie.moveTo(v.getX() + 1.5, v.getY(), v.getZ());
            return v.level().damageSources().mobAttack(zombie);
        }, (message, speed) -> speed == null ? null : "a zombie's blow shows a speed: \"" + message.getString() + "\"");
    }

    /** A pointed block's hit from inside its block (Supplementaries' spikes) is Full Stop's own, with its speed. */
    @GameTest(template = FLAT, batch = BATCH, timeoutTicks = 100)
    public static void aPointsOwnHitNamesItsSpeed(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        Mob villager = EntityType.VILLAGER.create(level);
        if (villager == null) throw new IllegalStateException("no villager");
        PointedBlocks.Rule rule = new PointedBlocks.Rule(new ResourceLocation(FullStop.MODID, "test_spikes"), List.of(Blocks.CACTUS),
                List.of(), null, net.minecraft.core.Direction.UP, false, true, Double.NaN, 5.0, 4.0, 0.0,
                ResourceKey.create(Registries.DAMAGE_TYPE, DamageTypes.STALAGMITE.location()));
        DamageSource source = PointedBlocks.source(villager, rule, 24.6, true);
        Component message = source.getLocalizedDeathMessage(villager);
        LOGGER.info("[FullStop gametest] a point's own hit at 24.6 m/s: {} ({})", message.getString(), key(message));
        helper.assertTrue(source instanceof FullStopDamageSources.KineticSource, "the point's hit is not Full Stop's: " + source);
        helper.assertTrue(source.is(DamageTypes.STALAGMITE), "the point's hit lost its own damage type: " + source.type().msgId());
        helper.assertTrue(key(message).equals("death.attack.stalagmite"), "the point's message is " + key(message));
        helper.assertTrue(message.getString().contains("(going 24.60 m/s)"), "no speed in \"" + message.getString() + "\"");
        villager.discard();
        helper.succeed();
    }

    // ------------------------------------------------------------------
    // Rigs
    // ------------------------------------------------------------------

    private interface Judge {
        /** A problem with the death message (its speed, or null when it has none), or null. */
        String judge(Component message, Double speed);
    }

    /**
     * A villager with 1 health in lane {@code laneIndex}: dropped {@code height} blocks onto {@code floor} (the hazard
     * under it), or (height 0) driven along the ground at {@code push} (blocks a tick, set every tick) into a
     * {@code floor} block 3 blocks east. With {@code after}, it is hurt by that source 2 ticks after it lands instead.
     */
    private static void dies(GameTestHelper helper, int laneIndex, Block floor, double height, Vec3 push,
                             Function<LivingEntity, DamageSource> after, Judge judge) {
        listen();
        ServerLevel level = helper.getLevel();
        BlockPos o = FallTableTests.lane(helper, 20 + laneIndex);
        for (BlockPos p : BlockPos.betweenClosed(o.offset(-3, -2, -3), o.offset(8, -1, 3))) {
            level.setBlock(p, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
        }
        for (BlockPos p : BlockPos.betweenClosed(o.offset(-3, 0, -3), o.offset(8, 8, 3))) {
            level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        BlockPos hazard = height > 0 ? o.below() : o.east(3);
        if (height > 0) {
            level.setBlock(hazard, floor.defaultBlockState(), Block.UPDATE_ALL);
        } else {
            level.setBlock(hazard.below(), Blocks.SAND.defaultBlockState(), Block.UPDATE_ALL);
            level.setBlock(hazard, floor.defaultBlockState(), Block.UPDATE_ALL);
        }
        Mob[] body = new Mob[1];
        int[] landedAt = {-1};
        FallTableTests.whenTicking(helper, o)
                .thenExecute(() -> {
                    Mob villager = EntityType.VILLAGER.create(level);
                    if (villager == null) throw new IllegalStateException("no villager");
                    villager.moveTo(o.getX() + 0.5, o.getY() + height, o.getZ() + 0.5, -90.0f, 0.0f);
                    villager.goalSelector.removeAllGoals(g -> true);
                    // a villager walks by its brain, not by goals: without this it could wander off the slow push
                    if (villager instanceof net.minecraft.world.entity.npc.Villager vb) vb.getBrain().removeAllBehaviors();
                    villager.setPersistenceRequired();
                    villager.getAttribute(Attributes.MAX_HEALTH).setBaseValue(20.0);
                    villager.setHealth(after != null ? 20.0f : 1.0f);
                    villager.setCustomName(Component.literal("Impact Test " + laneIndex));
                    level.addFreshEntity(villager);
                    body[0] = villager;
                })
                .thenWaitUntil(() -> {
                    Mob v = body[0];
                    if (MESSAGES.containsKey(v.getUUID())) return;
                    if (height <= 0 && v.isAlive()) v.setDeltaMovement(push.x, v.getDeltaMovement().y, push.z);
                    if (after != null && v.isAlive() && v.onGround()) {
                        if (landedAt[0] < 0) landedAt[0] = v.tickCount;
                        if (v.tickCount - landedAt[0] >= 2) v.hurt(after.apply(v), 1000.0f);
                    }
                    helper.assertTrue(false, "not dead yet");
                })
                .thenExecute(() -> {
                    Component message = MESSAGES.remove(body[0].getUUID());
                    String text = message.getString();
                    Double speed = speedIn(text);
                    LOGGER.info("[FullStop gametest] lane {}: \"{}\" ({}), speed {}", laneIndex, text, key(message), speed);
                    String problem = judge.judge(message, speed);
                    body[0].discard();
                    helper.assertTrue(problem == null, problem);
                })
                .thenSucceed();
    }

    /** The m/s in a message's " (going X m/s)", or null. */
    static Double speedIn(String text) {
        int at = text.lastIndexOf("(going ");
        if (at < 0) return null;
        int end = text.indexOf(" m/s)", at);
        if (end < 0) return null;
        try {
            return Double.parseDouble(text.substring(at + 7, end).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The translation key of a message (its own, before what was appended), or its text. */
    static String key(Component message) {
        return message.getContents() instanceof TranslatableContents t ? t.getKey() : message.getString();
    }

    static String round(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }
}
