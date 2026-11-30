package net.camacraft.fullstop.server.physics.interaction;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.camacraft.camafy.weight.Weights;
import net.camacraft.fullstop.FullStopConfig;
import net.camacraft.fullstop.common.physics.rules.FullStopTags;
import net.camacraft.fullstop.common.physics.rules.ImpactDrops;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * A thrown or dropped item that hits glass hard enough cracks it, and breaks it when the hit (or the cracks it adds to)
 * carries enough energy ({@code thrownItemsBreakGlass}). A block of gold thrown hard at a window breaks it; thrown
 * gently, or an iron block thrown hard, it cracks it; a feather never does anything.
 *
 * <p><b>The hit.</b> Items are no Full Stop bodies (the physics dispatch never lists them: a dead crowd's drops are
 * many). The item's own tick is watched instead ({@code ItemEntityGlassMixin}, its velocity at the head and what its
 * move did at the end): an item that began the tick slower than {@link #MIN_SPEED_BPT}, or whose move was stopped by
 * nothing or slower than that into what stopped it, is left at once (one length test per item a tick). Otherwise the block across the face the move was stopped at
 * is looked up (the item is 0.25 wide: one to four blocks), and a block of {@link FullStopTags#THROWN_ITEM_BREAKABLE}
 * whose collision shape is there is struck. The energy is half the stack's weight (Camafy's, kg) times its speed into
 * the face (m/s) squared; {@code thrownItemGlassBreakJoules} breaks the glass, from {@link #CRACK_FRACTION} of it a hit
 * cracks it.
 *
 * <p><b>Cracks</b> are the vanilla breaking overlay at the glass's position (the same overlay id Full Stop's other
 * cracks use, so a block changed by anything takes its crack with it, {@link KineticBlockInteractions#onBlockChanged}),
 * held for {@code thrownItemGlassCrackSeconds} after the last hit and then fading over twice as long. A hit on a crack
 * still showing adds to what is left of it; reaching the whole break energy breaks the glass. Kept in memory per
 * level only (a fading crack needs no saving) and swept every {@link #SWEEP_TICKS} ticks while any is left.
 *
 * <p><b>Who breaks it:</b> the item's thrower ({@code ItemEntity.getOwner}: Better Toss's charged throw and a plain drop
 * set it). The break is asked the way every Full Stop break is ({@link BlockAlterRules}): a minigame's no-change regions
 * ({@code MatchPolicies.mayAlter}, cracks included), then Forge's break event with the thrower as the breaker, so a
 * claim protects its glass from someone else's throw; an item nobody threw (or whose thrower is gone) needs mob
 * griefing and breaks as Full Stop's fake player. The glass breaks as a fist breaks it: vanilla's sound and particles,
 * no drop without silk touch. The item flies on through with the energy the break left it.
 */
public final class ThrownItemImpacts {
    /** Slower than this into the struck face (blocks a tick: 8 m/s, the speed bodies start breaking blocks at) is nothing. */
    static final double MIN_SPEED_BPT = 0.4;
    private static final double MIN_SPEED_SQR = MIN_SPEED_BPT * MIN_SPEED_BPT;
    /** A hit under this share of the break energy leaves no mark (as a body's: cracks show from 15%). */
    static final double CRACK_FRACTION = 0.15;
    /** A fading crack under this is gone. */
    private static final double GONE_FRACTION = 0.05;
    static final int SWEEP_TICKS = 10;
    /** Vanilla clients drop a breaking overlay that isn't sent again for 400 ticks: a crack held longer is sent again. */
    private static final int RESEND_TICKS = 200;
    /** How far past the struck face the blocks are looked up. */
    private static final double PROBE = 0.02;

    private static final class Crack {
        double fraction;
        long lastHit;
        int stage = -1;
        long sent;
    }

    private static final Map<ResourceKey<Level>, Long2ObjectOpenHashMap<Crack>> CRACKS = new HashMap<>();

    static {
        // a block broken, replaced or moved by anything takes its crack with it
        KineticBlockInteractions.registerCrackOwner((level, pos) -> {
            Long2ObjectOpenHashMap<Crack> cracks = CRACKS.get(level.dimension());
            if (cracks != null && cracks.remove(pos.asLong()) != null && cracks.isEmpty()) CRACKS.remove(level.dimension());
        });
    }

    private ThrownItemImpacts() {
    }

    /** What a hit did: nothing, a crack, or a break. */
    public enum Outcome { NONE, CRACKED, BROKEN }

    /**
     * At the end of an item's tick ({@code ItemEntityGlassMixin}): {@code start} is its velocity as the tick began; its
     * move asked for that, with this tick's gravity on it, and zeroed the axes it was stopped on (vanilla sets a collided
     * axis of the velocity to 0, and the collision flags).
     */
    public static Outcome afterTick(ItemEntity item, @Nullable Vec3 start) {
        if (start == null || start.lengthSqr() < MIN_SPEED_SQR || item.isRemoved()) return Outcome.NONE;
        if (!item.horizontalCollision && !item.verticalCollision) return Outcome.NONE;
        Vec3 before = item.isNoGravity() ? start : start.add(0.0, -0.04, 0.0);
        if (!(item.level() instanceof ServerLevel level)) return Outcome.NONE;
        if (!FullStopConfig.SERVER_SPEC.isLoaded() || !FullStopConfig.SERVER.thrownItemsBreakGlass.get()
                || !FullStopConfig.SERVER.kineticBlockBreaking.get()) {
            return Outcome.NONE;
        }
        // which way the move was stopped, and how fast it was going that way
        Vec3 after = item.getDeltaMovement();
        Direction face = null;
        double into = 0.0;
        if (item.horizontalCollision) {
            if (Math.abs(after.x) < 1.0e-6 && Math.abs(before.x) > into) {
                into = Math.abs(before.x);
                face = before.x > 0 ? Direction.EAST : Direction.WEST;
            }
            if (Math.abs(after.z) < 1.0e-6 && Math.abs(before.z) > into) {
                into = Math.abs(before.z);
                face = before.z > 0 ? Direction.SOUTH : Direction.NORTH;
            }
        }
        if (item.verticalCollision && Math.abs(after.y) < 1.0e-6 && Math.abs(before.y) > into) {
            into = Math.abs(before.y);
            face = before.y > 0 ? Direction.UP : Direction.DOWN;
        }
        if (face == null || into < MIN_SPEED_BPT) return Outcome.NONE;
        BlockPos pos = struck(level, item.getBoundingBox(), face);
        if (pos == null) return Outcome.NONE;
        return strike(level, pos, level.getBlockState(pos), item, before, into * 20.0);
    }

    /** {@link #struck}, for the game tests. */
    @Nullable
    public static BlockPos struckForTest(ServerLevel level, AABB box, Direction face) {
        return struck(level, box, face);
    }

    /**
     * The block of {@link FullStopTags#THROWN_ITEM_BREAKABLE} whose collision shape lies just past {@code box}'s side
     * {@code face}, or null.
     */
    @Nullable
    static BlockPos struck(ServerLevel level, AABB box, Direction face) {
        AABB probe = switch (face) {
            case EAST -> new AABB(box.maxX, box.minY, box.minZ, box.maxX + PROBE, box.maxY, box.maxZ);
            case WEST -> new AABB(box.minX - PROBE, box.minY, box.minZ, box.minX, box.maxY, box.maxZ);
            case SOUTH -> new AABB(box.minX, box.minY, box.maxZ, box.maxX, box.maxY, box.maxZ + PROBE);
            case NORTH -> new AABB(box.minX, box.minY, box.minZ - PROBE, box.maxX, box.maxY, box.minZ);
            case UP -> new AABB(box.minX, box.maxY, box.minZ, box.maxX, box.maxY + PROBE, box.maxZ);
            case DOWN -> new AABB(box.minX, box.minY - PROBE, box.minZ, box.maxX, box.minY, box.maxZ);
        };
        // the block under the middle of the item's face first (an item straddling two blocks of a pane strikes the one
        // it is mostly against), then any other the face touches
        Vec3 middle = probe.getCenter();
        BlockPos first = BlockPos.containing(middle);
        if (breakableAt(level, first, probe)) return first;
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        int x0 = Mth.floor(probe.minX), x1 = Mth.floor(probe.maxX), y0 = Mth.floor(probe.minY), y1 = Mth.floor(probe.maxY);
        int z0 = Mth.floor(probe.minZ), z1 = Mth.floor(probe.maxZ);
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    at.set(x, y, z);
                    if (!at.equals(first) && breakableAt(level, at, probe)) return at.immutable();
                }
            }
        }
        return null;
    }

    /** Whether the block at {@code at} is of the tag and its collision shape reaches into {@code probe}. */
    private static boolean breakableAt(ServerLevel level, BlockPos at, AABB probe) {
        if (!level.isLoaded(at)) return false;
        BlockState state = level.getBlockState(at);
        if (!state.is(FullStopTags.THROWN_ITEM_BREAKABLE)) return false;
        VoxelShape shape = state.getCollisionShape(level, at);
        if (shape.isEmpty()) return false;
        for (AABB part : shape.toAabbs()) {
            if (part.move(at.getX(), at.getY(), at.getZ()).intersects(probe)) return true;
        }
        return false;
    }

    /**
     * {@code item} strikes the glass {@code state} at {@code pos} at {@code intoMps} (m/s into its face) after asking to
     * move {@code movement}: cracks it, breaks it or does nothing.
     */
    public static Outcome strike(ServerLevel level, BlockPos pos, BlockState state, ItemEntity item, Vec3 movement, double intoMps) {
        double kg = Weights.stackMassKg(item.getItem());
        if (!(kg > 0.0)) return Outcome.NONE;
        double joules = 0.5 * kg * intoMps * intoMps;
        double breakJoules = FullStopConfig.SERVER.thrownItemGlassBreakJoules.get();
        double share = joules / breakJoules;
        if (share < CRACK_FRACTION) return Outcome.NONE;

        Entity thrower = item.getOwner();
        Entity cause = thrower != null ? thrower : item;
        if (!BlockAlterRules.mayGrief(level, cause)) return Outcome.NONE;
        if (!BlockAlterRules.mayAlter(level, pos, cause)) return Outcome.NONE;

        long now = level.getGameTime();
        Long2ObjectOpenHashMap<Crack> cracks = CRACKS.get(level.dimension());
        Crack crack = cracks != null ? cracks.get(pos.asLong()) : null;
        double prior = crack != null ? fractionAt(crack, now) : 0.0;
        double total = prior + share;

        if (total >= 1.0) {
            if (!BlockAlterRules.breakEventAllows(level, pos, state, cause)) return Outcome.NONE;
            if (!level.destroyBlock(pos, ImpactDrops.drops(state, true), cause)) return Outcome.NONE;
            forget(level, pos);
            // on through the hole with what the break left: the share of the hit the crack didn't need
            double left = Math.max(0.0, 1.0 - (1.0 - prior) / share);
            item.setDeltaMovement(movement.scale(Math.sqrt(left)));
            item.hasImpulse = true;
            return Outcome.BROKEN;
        }

        if (crack == null) {
            crack = new Crack();
            CRACKS.computeIfAbsent(level.dimension(), d -> new Long2ObjectOpenHashMap<>()).put(pos.asLong(), crack);
        }
        crack.fraction = total;
        crack.lastHit = now;
        show(level, pos, crack, now);
        level.playSound(null, pos, state.getSoundType().getHitSound(), SoundSource.BLOCKS, 1.0f,
                0.8f + level.random.nextFloat() * 0.3f);
        return Outcome.CRACKED;
    }

    /** What is left of a crack at {@code now}: whole while it holds, then fading to nothing over twice as long. */
    private static double fractionAt(Crack crack, long now) {
        long hold = FullStopConfig.SERVER.thrownItemGlassCrackSeconds.get() * 20L;
        long age = now - crack.lastHit;
        if (age <= hold) return crack.fraction;
        long fade = hold * 2L;
        if (fade <= 0) return 0.0;
        return crack.fraction * Math.max(0.0, 1.0 - (double) (age - hold) / fade);
    }

    /** The crack's share of the break energy now at {@code pos} (0 when none), for tests and the debug view. */
    public static double crackAt(ServerLevel level, BlockPos pos) {
        Long2ObjectOpenHashMap<Crack> cracks = CRACKS.get(level.dimension());
        Crack crack = cracks != null ? cracks.get(pos.asLong()) : null;
        return crack != null ? fractionAt(crack, level.getGameTime()) : 0.0;
    }

    private static void show(ServerLevel level, BlockPos pos, Crack crack, long now) {
        double fraction = fractionAt(crack, now);
        int stage = Mth.clamp((int) (fraction * 10.0), 0, 9);
        if (stage == crack.stage && now - crack.sent < RESEND_TICKS) return;
        crack.stage = stage;
        crack.sent = now;
        level.destroyBlockProgress(KineticBlockInteractions.crackOverlayId(pos), pos, stage);
        KineticBlockInteractions.noteCrack(level, pos, false);
    }

    private static void forget(ServerLevel level, BlockPos pos) {
        Long2ObjectOpenHashMap<Crack> cracks = CRACKS.get(level.dimension());
        if (cracks == null) return;
        if (cracks.remove(pos.asLong()) != null) level.destroyBlockProgress(KineticBlockInteractions.crackOverlayId(pos), pos, -1);
        if (cracks.isEmpty()) CRACKS.remove(level.dimension());
    }

    /** Every level tick: nothing while no crack is left; else every {@link #SWEEP_TICKS} ticks, the cracks fade. */
    public static void tick(ServerLevel level) {
        if (CRACKS.isEmpty()) return;
        long now = level.getGameTime();
        if (now % SWEEP_TICKS != 0) return;
        Long2ObjectOpenHashMap<Crack> cracks = CRACKS.get(level.dimension());
        if (cracks == null) return;
        Iterator<Long2ObjectMap.Entry<Crack>> it = cracks.long2ObjectEntrySet().iterator();
        while (it.hasNext()) {
            Long2ObjectMap.Entry<Crack> entry = it.next();
            BlockPos pos = BlockPos.of(entry.getLongKey());
            Crack crack = entry.getValue();
            if (fractionAt(crack, now) < GONE_FRACTION) {
                it.remove();
                level.destroyBlockProgress(KineticBlockInteractions.crackOverlayId(pos), pos, -1);
                continue;
            }
            show(level, pos, crack, now);
        }
        if (cracks.isEmpty()) CRACKS.remove(level.dimension());
    }
}
