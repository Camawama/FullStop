package net.camacraft.fullstop.server.physics.interaction;

import net.camacraft.camafy.compat.gravity.Gravity;
import net.camacraft.camafy.compat.gravity.GravityFrame;
import net.camacraft.camafy.physics.FastRaycast;
import net.camacraft.fullstop.FullStopConfig;
import net.camacraft.fullstop.common.capability.FullStopCapability;
import net.camacraft.fullstop.common.compat.ShipCompat;
import net.camacraft.fullstop.common.mixin.ButtonBlockAccessor;
import net.camacraft.fullstop.common.physics.rules.FullStopTags;
import net.camacraft.fullstop.common.physics.rules.ImpactDrops;
import net.camacraft.fullstop.common.util.EntityStackUtils;
import net.camacraft.fullstop.server.physics.ship.ShipEntityHits;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.HoneyBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.PointedDripstoneBlock;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WeatheringCopper;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.common.ToolActions;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.jetbrains.annotations.Nullable;

/**
 * Blocks reacting to high-speed impacts: door-likes fling open, note blocks play,
 * buttons/bells trigger, fragile blocks shatter, hard impacts crack or break blocks.
 *
 * Interactions are an explicit ALLOWLIST. Never call BlockState.use() generically
 * here — that made bumping into levers/chests/item frames activate them.
 */
public class KineticBlockInteractions {

    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();

    private static final double HARDNESS_BREAK_THRESHOLD_MULTIPLIER = 1.0;
    private static final double GRASS_PATH_THRESHOLD = 0.5;
    private static final double MIN_VELOCITY_REQUIRED = 0.4;    // blocks/tick (8 m/s) to break blocks
    private static final double MIN_INTERACTION_VELOCITY = 0.15; // blocks/tick (3 m/s) to trigger interactions
    private static final double ENERGY_DAMPING_FACTOR = 0.8;

    /** Minimum speed (m/s) for a collision to shove a door/gate/trapdoor open. Sprinting is ~5.6. */
    private static final double DOOR_OPEN_MIN_SPEED_MPS = 5.0;
    /** Crashing through blocks grazes the entity: damage per broken block per m/s above this speed. */
    private static final double GRAZE_MIN_SPEED_MPS = 8.0;
    private static final double GRAZE_DAMAGE_FACTOR = 0.08;

    /**
     * Outcome of an impact pass. {@code smashDamage} is kinetic damage earned by
     * crashing through blocks (graze cuts plus any speed actually lost breaking
     * them) — the regular stopping-force damage never sees a break-through,
     * because the entity keeps moving instead of physically colliding.
     */
    public record ImpactResult(boolean brokeBlock, double smashDamage) {
        public static final ImpactResult NONE = new ImpactResult(false, 0);
    }

    private static final int LEVEL_EVENT_WAX_OFF = 3004;
    private static final int PARTICLES_DESTROY_BLOCK = 2001;

    /** A crack overlay's location, dimension included — clearing must target the level it was sent in. */
    private record CrackEntry(ResourceKey<Level> dimension, BlockPos pos) {}

    /**
     * Last block-crack overlay sent per entity id, so stale cracks can be cleared.
     * Evicted via {@link #onEntityLeave} — without that, entities that die or
     * unload mid-crack leaked entries forever (and id reuse could clear another
     * entity's overlay).
     */
    private static final Map<Integer, CrackEntry> LAST_CRACK = new HashMap<>();

    /**
     * Every position FullStop shows a crack on, by dimension, with the game time its overlay runs out on the clients
     * (a kept crack: never). A block that is broken, replaced or moved takes its cracks with it ({@link #onBlockChanged}):
     * the sweep only compared the block TYPE every two seconds, so a cracked block broken and set back in the same place
     * was cracked again (the record), and any crack overlay stayed drawn on whatever stood there for up to twenty seconds.
     */
    private static final Map<ResourceKey<Level>, it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap> CRACKED = new HashMap<>();
    /** A client drops a destruction overlay nobody refreshed for this long (LevelRenderer.tick). */
    private static final int OVERLAY_TICKS = 400;

    /** Something else that keeps crack state at positions (Create's grinding damage): told when a cracked block changes. */
    public interface CrackOwner {
        void forget(ServerLevel level, BlockPos pos);
    }

    private static final List<CrackOwner> CRACK_OWNERS = new java.util.concurrent.CopyOnWriteArrayList<>();

    public static void registerCrackOwner(CrackOwner owner) {
        CRACK_OWNERS.add(owner);
    }

    /** Remembers that {@code pos} shows a crack ({@code kept}: one that stays; else an overlay that fades by itself). */
    public static void noteCrack(ServerLevel level, BlockPos pos, boolean kept) {
        synchronized (CRACKED) {
            CRACKED.computeIfAbsent(level.dimension(), d -> new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap())
                    .put(pos.asLong(), kept ? Long.MAX_VALUE : level.getGameTime() + OVERLAY_TICKS);
        }
    }

    /**
     * The block at {@code pos} changed to another block (broken, replaced, pushed by a piston, blown up, on a ship or in
     * the world): every crack FullStop keeps or shows there goes, on the server and on the clients. Called for every
     * block change of a server level ({@code ServerLevelCrackClearMixin}); a position without a crack costs one lookup.
     */
    public static void onBlockChanged(ServerLevel level, BlockPos pos, BlockState before, BlockState after) {
        if (before.getBlock() == after.getBlock()) return;
        long key = pos.asLong();
        synchronized (CRACKED) {
            if (CRACKED.isEmpty()) return;
            it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap cracked = CRACKED.get(level.dimension());
            if (cracked == null || !cracked.containsKey(key)) return;
            boolean live = cracked.remove(key) >= level.getGameTime();
            if (cracked.isEmpty()) CRACKED.remove(level.dimension());
            if (!live) return; // an overlay that had faded already
        }
        BlockPos at = pos.immutable();
        CrackData data = CrackData.get(level);
        if (data.cracks.remove(at) != null) data.setDirty();
        level.destroyBlockProgress(crackOverlayId(at), at, -1);
        Iterator<Map.Entry<Integer, CrackEntry>> entries = LAST_CRACK.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<Integer, CrackEntry> entry = entries.next();
            if (entry.getValue().dimension() == level.dimension() && entry.getValue().pos().equals(at)) {
                level.destroyBlockProgress(entry.getKey(), at, -1);
                entries.remove();
            }
        }
        for (CrackOwner owner : CRACK_OWNERS) owner.forget(level, at);
    }

    /**
     * What a crater pass did (see {@link #craterPass}): how many blocks and layers it broke, the
     * footprint it worked from (blocks), the impact energy it left and the graze damage it earned.
     * Kept per entity id for the impact accounting's dedup and for the game tests.
     */
    public record Crater(long tick, int blocks, int layers, int footprint, double energyLeft, double smashDamage) {}

    private static final Map<Integer, Crater> CRATERS = new HashMap<>();
    /** One physical impact is detected on several consecutive ticks; a crater is dug once per impact. */
    private static final int CRATER_DEDUP_TICKS = 8;
    /**
     * A body narrower than this (its own width, blocks) digs no crater: its collision rays' hits
     * already cover its whole footprint. Players, pigs and cows are narrower; a giant, a ravager, a
     * horse or a resized body is wider.
     */
    private static final double CRATER_MIN_WIDTH = 1.0;
    /** A hit more than this far off head-on (cos 60 degrees) digs no crater: a graze along a wall is no landing. */
    private static final double CRATER_MIN_APPROACH = 0.5;

    /**
     * Game time until which a note block may not re-trigger. A single impact is
     * detected on several consecutive ticks (contact tick + the late stopping
     * tick + grace), and each detection used to attack() the note block again —
     * one bump played the note three or four times.
     */
    private static final Map<CrackEntry, Long> NOTE_BLOCK_COOLDOWN = new HashMap<>();
    private static final int NOTE_BLOCK_COOLDOWN_TICKS = 12;

    /**
     * Persistent impact damage for blocks tagged fullstop:crackable (the ice
     * family): each sub-break hit adds a fraction of the block's integrity and
     * shows as the vanilla mining-crack overlay ON THE BLOCK, independent of
     * which entity hit it. Accumulated damage lowers the energy needed to
     * finish the block, so pristine ice is tough but cracked ice shatters from
     * the next good hit. By default cracks are permanent; the crackHealSeconds
     * config can make them heal (and the overlay fade) after a quiet period.
     */
    private record AccumulatedCrack(float fraction, long lastHitTime, Block block) {}
    private static final int CRACK_SWEEP_INTERVAL_TICKS = 40;

    /**
     * One physical impact is DETECTED on several consecutive ticks (the contact
     * tick plus the stale pre-impact window that exists so fast hits aren't
     * missed). The damage pipeline dedups that via its cooldown top-up; the
     * crack accumulator needed its own: an anchoring projectile's final tick
     * measures its full travel speed, so every re-detection re-billed the FULL
     * crack fraction — one grappling-hook throw cracked ice ~3× and could
     * break through on the echo. Hits on a block within this window of its
     * last recorded hit are the same impact and are ignored.
     */
    private static final int CRACK_IMPACT_DEDUP_TICKS = 8;

    /** Configured heal time in ticks; 0 = cracks never heal (the default). */
    private static long crackHealTicks() {
        return FullStopConfig.SERVER.crackHealSeconds.get() * 20L;
    }

    /** Whether a stored crack is still valid (fresh enough under the heal config, or healing disabled). */
    private static boolean crackStillValid(AccumulatedCrack crack, long now) {
        long healTicks = crackHealTicks();
        return healTicks <= 0 || now - crack.lastHitTime() <= healTicks;
    }

    /**
     * Crack storage, persisted WITH the level (SavedData). The original
     * in-RAM static map could outlive or predecease the world across a relog
     * (statics survive a same-JVM world change; the map did not survive a game
     * restart) — either way the overlay visuals and the functional crack state
     * drifted apart: blocks LOOKED cracked after a relog but accumulated from
     * scratch when hit. One saved source of truth keeps them in lockstep, and
     * the sweep restores the overlays after loading.
     */
    public static class CrackData extends SavedData {
        private static final String NAME = "fullstop_cracks";

        final Map<BlockPos, AccumulatedCrack> cracks = new HashMap<>();

        static CrackData get(ServerLevel level) {
            return level.getDataStorage().computeIfAbsent(CrackData::load, CrackData::new, NAME);
        }

        static CrackData load(CompoundTag tag) {
            CrackData data = new CrackData();
            ListTag list = tag.getList("cracks", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size(); i++) {
                CompoundTag entry = list.getCompound(i);
                ResourceLocation blockId = ResourceLocation.tryParse(entry.getString("block"));
                Block block = blockId != null ? ForgeRegistries.BLOCKS.getValue(blockId) : null;
                if (block == null || block == Blocks.AIR) continue; // block removed from the game
                data.cracks.put(new BlockPos(entry.getInt("x"), entry.getInt("y"), entry.getInt("z")),
                        new AccumulatedCrack(entry.getFloat("fraction"), entry.getLong("lastHit"), block));
            }
            return data;
        }

        @Override
        public CompoundTag save(CompoundTag tag) {
            ListTag list = new ListTag();
            for (Map.Entry<BlockPos, AccumulatedCrack> crack : cracks.entrySet()) {
                ResourceLocation blockId = ForgeRegistries.BLOCKS.getKey(crack.getValue().block());
                if (blockId == null) continue;
                CompoundTag entry = new CompoundTag();
                entry.putInt("x", crack.getKey().getX());
                entry.putInt("y", crack.getKey().getY());
                entry.putInt("z", crack.getKey().getZ());
                entry.putFloat("fraction", crack.getValue().fraction());
                entry.putLong("lastHit", crack.getValue().lastHitTime());
                entry.putString("block", blockId.toString());
                list.add(entry);
            }
            tag.put("cracks", list);
            return tag;
        }
    }

    /**
     * Stable NEGATIVE overlay id per position. destroyBlockProgress overlays are
     * keyed by breaker id; entity ids are positive, so a negative synthetic id
     * can never fight a real breaker's overlay — and unlike an entity id, it
     * keeps the crack alive when the entity that made it leaves.
     */
    private static int crackOverlayId(BlockPos pos) {
        return -(Math.abs(pos.hashCode() % 0x3FFFFF00) + 1);
    }

    /**
     * Level-tick sweep: refreshes living crack overlays (vanilla clients purge
     * destruction progress not updated for ~400 ticks) and heals expired or
     * invalidated ones (block broken/replaced by other means).
     */
    public static void tickCracks(ServerLevel level) {
        long now = level.getGameTime();
        if (now % CRACK_SWEEP_INTERVAL_TICKS != 0) return;

        CrackData data = CrackData.get(level);
        if (data.cracks.isEmpty()) return;

        Iterator<Map.Entry<BlockPos, AccumulatedCrack>> iterator = data.cracks.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<BlockPos, AccumulatedCrack> entry = iterator.next();
            BlockPos pos = entry.getKey();

            // Unloaded chunks keep their saved cracks untouched; the entry is
            // processed again when the chunk comes back.
            if (!level.isLoaded(pos)) continue;

            AccumulatedCrack crack = entry.getValue();
            if (level.getBlockState(pos).getBlock() != crack.block()
                    || !crackStillValid(crack, now)) {
                level.destroyBlockProgress(crackOverlayId(pos), pos, -1);
                iterator.remove();
                data.setDirty();
            } else {
                level.destroyBlockProgress(crackOverlayId(pos), pos,
                        Mth.clamp((int) (crack.fraction() * 9.0f), 1, 9));
                noteCrack(level, pos, true); // (a crack loaded with the level is known from its first sweep)
            }
        }
    }

    /** Called from the dispatcher's EntityLeaveLevelEvent hook. */
    public static void onEntityLeave(Entity entity, ServerLevel level) {
        CRATERS.remove(entity.getId());
        CrackEntry previous = LAST_CRACK.remove(entity.getId());
        if (previous != null) {
            ServerLevel crackLevel = level.getServer().getLevel(previous.dimension());
            if (crackLevel != null) {
                crackLevel.destroyBlockProgress(entity.getId(), previous.pos(), -1);
            }
        }
    }

    /**
     * @param impactVelocity previous-tick velocity in native blocks/tick
     * @return whether a block was broken (suppresses the bounce for this impact)
     *         and any smash-through damage earned
     */
    public static ImpactResult handleBlockImpacts(Entity entity, Vec3 impactVelocity, List<BlockPos> impactedBlocks, List<BlockHitResult> impactedHits) {
        if (entity.level().isClientSide || !entity.isAlive() || !FullStopConfig.SERVER.kineticBlockBreaking.get()) {
            return ImpactResult.NONE;
        }

        ServerLevel level = (ServerLevel) entity.level();

        // Before dripstone snapping too — creative/spectator fliers shouldn't
        // knock spikes loose by flying into them.
        if (entity instanceof Player player && (player.isCreative() || player.isSpectator())) {
            return ImpactResult.NONE;
        }

        if (handleDripstoneSideImpact(entity, impactVelocity, impactedBlocks, impactedHits)) {
            return new ImpactResult(true, 0);
        }

        double velocityMag = impactVelocity.length();
        if (velocityMag < MIN_INTERACTION_VELOCITY) {
            clearCrack(entity, level);
            return ImpactResult.NONE;
        }

        // Which way is down for this entity (a gravity field may tilt it).
        FullStopCapability cap = FullStopCapability.grabCapability(entity);
        GravityFrame frame = cap != null ? cap.getFrame() : GravityFrame.DEFAULT;

        double totalMass = EntityStackUtils.getEntityMass(entity);
        if (entity instanceof LivingEntity living) {
            totalMass += living.getAttributeValue(Attributes.ARMOR) / 20.0;
        }
        // Tagged physics projectiles are DENSE (a metal hook, not a
        // volume-scaled body): a volume-based mass makes a 0.125-cube hook
        // weigh ~0.002, whose kinetic energy can't crack ice at any speed —
        // even large weight overrides barely register. Floor their mass at
        // half a block so speed decides what they smash; a heavier Camafy
        // weight (config/camafy-weight.toml) still raises it further.
        if (entity instanceof net.minecraft.world.entity.projectile.Projectile
                && entity.getType().is(FullStopTags.PHYSICS_PROJECTILES)) {
            totalMass = Math.max(totalMass, 0.5);
        }
        if (totalMass <= 0) return ImpactResult.NONE;

        double kineticEnergy = 0.5 * totalMass * (velocityMag * velocityMag);
        // Player-CAUSED, not just player-embodied: a player's own fired
        // projectile (grappling hook) or the vehicle they drive is the player
        // acting on the world — mobGriefing=false must not veto it, same as
        // vanilla doesn't veto player-lit TNT. Mob-thrown projectiles and
        // mob-driven vehicles stay gated, through Forge's mob-griefing event
        // (asked once per pass, and only if a block gets that far).
        Boolean mayGrief = null;
        FakePlayer fakePlayer = null;
        boolean blockBroken = false;
        // a body smashing through foliage only (rules/Foliage) is never hurt by it
        boolean hardBroken = false;
        double smashDamage = 0;
        double remainingVelocityMag = velocityMag;
        BlockPos crackPosThisPass = null;
        final List<BlockPos> processedToggles = new ArrayList<>();

        // A body wider than a block breaks what it lands on under its WHOLE footprint. The rays below reach a
        // handful of blocks (a giant's five), so a giant dropped from a height broke five scattered blocks and
        // stood on the rest. The crater comes first, with the whole impact energy: the rays then find their
        // blocks gone and spend what is left on whatever lies deeper.
        if (FullStopConfig.SERVER.impactCraters.get() && velocityMag >= MIN_VELOCITY_REQUIRED
                && !(entity instanceof FallingBlockEntity)
                && !(entity instanceof net.minecraft.world.entity.projectile.Projectile)) {
            mayGrief = BlockAlterRules.mayGrief(level, entity);
            if (mayGrief) {
                Crater crater = craterPass(level, entity, impactVelocity, velocityMag, kineticEnergy, impactedHits);
                if (crater != null && crater.blocks() > 0) {
                    if (entity instanceof net.minecraft.server.level.ServerPlayer player) {
                        net.camacraft.fullstop.advancement.FullStopTriggers.CRATER_MAKER.trigger(player);
                    }
                    kineticEnergy = crater.energyLeft();
                    smashDamage += crater.smashDamage();
                    blockBroken = true;
                    remainingVelocityMag = Math.sqrt(2 * kineticEnergy / totalMass);
                    // On into the hole with what is left, as punching through a block does.
                    Gravity.setWorldVelocity(entity, impactVelocity.normalize().scale(remainingVelocityMag), frame);
                    entity.hasImpulse = true;
                    entity.setOnGround(false);
                    entity.verticalCollision = false;
                    entity.horizontalCollision = false;
                    entity.hurtMarked = true;
                }
            }
        }

        for (int i = 0; i < impactedBlocks.size(); i++) {
            BlockPos pos = impactedBlocks.get(i);
            BlockState state = level.getBlockState(pos);
            BlockHitResult hitResult = impactedHits.get(i);
            Block block = state.getBlock();

            if (block instanceof SlimeBlock || block instanceof HoneyBlock || FullStopTags.landsAsBed(state)) {
                continue; // bounce handling owns these (beds, and #fullstop:springy seats and cushions)
            }
            // A liquid met as a solid (oobleck struck hard) is never cracked, broken or pathed.
            if (net.camacraft.fullstop.common.physics.collision.CommonCollisionDetector.isLiquidBlock(state)) {
                continue;
            }
            // A block that catches bodies (powder snow, a cobweb, a berry bush) is never smashed by the body it catches:
            // vanilla's fall lands on powder snow's falling shape and sinks in; a break-through met the stone under it.
            if (net.camacraft.fullstop.common.physics.rules.StuckBlocks.catches(state)) {
                continue;
            }

            // --- Interaction allowlist ------------------------------------
            if (block instanceof DoorBlock || block instanceof TrapDoorBlock || block instanceof FenceGateBlock) {
                BlockPos mainPos = (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                        && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER)
                        ? pos.below() : pos;
                if (processedToggles.contains(mainPos)) {
                    continue;
                }
                processedToggles.add(mainPos);

                if (shouldKineticOpen(state, impactVelocity)) {
                    fakePlayer = preparedFakePlayer(fakePlayer, level, entity);
                    // use() handles per-material open sounds, hand-openable checks (iron
                    // doors PASS) and both door halves — no casting to DoorBlock needed.
                    if (state.use(level, fakePlayer, InteractionHand.MAIN_HAND, hitResult).consumesAction()) {
                        continue;
                    }
                    // Not hand-openable (e.g. iron door): fall through to the break check.
                }
                // Wrong side / too slow / already open: no toggle. A fast enough
                // impact can still smash the door via the generic break check below.
            } else if (block instanceof NoteBlock) {
                if (!FullStopConfig.SERVER.kineticNoteBlocks.get()) continue;
                CrackEntry noteKey = new CrackEntry(level.dimension(), pos.immutable());
                long now = level.getGameTime();
                Long mutedUntil = NOTE_BLOCK_COOLDOWN.get(noteKey);
                if (mutedUntil == null || now >= mutedUntil) {
                    if (NOTE_BLOCK_COOLDOWN.size() > 256) {
                        NOTE_BLOCK_COOLDOWN.values().removeIf(until -> now >= until);
                    }
                    NOTE_BLOCK_COOLDOWN.put(noteKey, now + NOTE_BLOCK_COOLDOWN_TICKS);
                    fakePlayer = preparedFakePlayer(fakePlayer, level, entity);
                    state.attack(level, pos, fakePlayer);
                }
                continue;
            } else if (block instanceof ButtonBlock button) {
                if (mayPressButton(entity, button) && !state.getValue(BlockStateProperties.POWERED)) {
                    pressButton(level, pos, state, button, entity);
                }
                continue;
            } else if (block instanceof BellBlock bell) {
                if (FullStopConfig.SERVER.kineticBellRinging.get()) {
                    bell.attemptToRing(level, pos, hitResult.getDirection());
                }
                continue;
            }

            if (entity instanceof FallingBlockEntity fallingBlock) {
                fakePlayer = preparedFakePlayer(fakePlayer, level, entity);
                if (handleFallingBlockInteraction(level, pos, state, hitResult, fakePlayer, fallingBlock)) {
                    return new ImpactResult(true, 0); // the falling block was consumed
                }
                // This block didn't react — a corner landing must still check the
                // other impacted blocks (return-instead-of-continue was a past bug class).
                continue;
            }

            if (mayGrief == null) mayGrief = BlockAlterRules.mayGrief(level, entity);
            if (!mayGrief) continue;
            if (velocityMag < MIN_VELOCITY_REQUIRED) continue;
            // A minigame host's no-change regions: no break, no crack, no path.
            if (!BlockAlterRules.mayAlter(level, pos, entity)) continue;

            // Only speed INTO the hit face can smash or crack a block. Total
            // speed alone let a boat gliding across packed ice shatter it — huge
            // tangential velocity, almost none into the surface. Head-on impacts
            // are unaffected (their normal component ≈ the full speed).
            // A Valkyrien Skies ship's block: its face is in ship space, the hull
            // can be moving, and a collision with a ship can only spend what the
            // two bodies' closing speed carries with their reduced mass (a light
            // raft is shoved, not smashed) - see ShipEntityHits.blockImpact.
            ShipEntityHits.BlockImpact shipImpact = ShipEntityHits.blockImpact(level, entity, hitResult, impactVelocity, totalMass);
            // A rider that just crouched or stood up isn't striking its own ship: the server's position for it jumps that
            // tick (its client's move packet against VS's ship-relative setPos), and read as a speed the jump is the
            // ship's. The capability drops the jump; this is the same rule for a reading that slipped through.
            if (shipImpact != null && shipImpact.rider() && cap != null && cap.rideOrPoseChangedLately(entity, 2)) continue;
            Vec3 faceNormal = Vec3.atLowerCornerOf(hitResult.getDirection().getNormal());
            double intoFace = shipImpact != null ? shipImpact.closingBpt() : -impactVelocity.dot(faceNormal);
            if (intoFace < MIN_VELOCITY_REQUIRED) continue;
            double available = shipImpact != null ? Math.min(kineticEnergy, shipImpact.energyUnits()) : kineticEnergy;

            float hardness = state.getDestroySpeed(level, pos);
            boolean isFragile = state.is(FullStopTags.FRAGILE);
            if (isFragile) hardness = 0.01f;

            if (hardness < 0 || state.isAir()) continue;

            double breakCost = hardness * HARDNESS_BREAK_THRESHOLD_MULTIPLIER;

            // Crackable blocks (the ice family) remember damage from earlier
            // hits: prior cracks lower the energy needed to finish the block.
            CrackHistory crack = crackHistory(level, pos, state);
            // Same impact re-detected on a later tick: skip this block
            // entirely (no re-crack, no cheapened break-through).
            if (crack != null && crack.sameImpact()) continue;
            float priorFraction = crack != null ? crack.priorFraction() : 0;
            double effectiveBreakCost = breakCost * (1.0 - priorFraction);

            if (ShipCompat.isShipBlock(level, pos) && FullStopConfig.SERVER.debugShipCollisionLog.get()) {
                LOGGER.info("[FullStop] {} strikes ship block {} ({}): into face {} b/t, energy {} of its own {}, cost {}{}",
                        entity.getName().getString(), pos, net.minecraftforge.registries.ForgeRegistries.BLOCKS.getKey(state.getBlock()),
                        String.format(java.util.Locale.ROOT, "%.3f", intoFace), String.format(java.util.Locale.ROOT, "%.2f", available),
                        String.format(java.util.Locale.ROOT, "%.2f", kineticEnergy), String.format(java.util.Locale.ROOT, "%.2f", effectiveBreakCost),
                        shipImpact == null ? " (NOT resolved as a ship block)" : shipImpact.rider() ? " (rider)" : "");
            }

            // Claim/protection mods get their say through the break event.
            if (available >= effectiveBreakCost && BlockAlterRules.breakEventAllows(level, pos, state, entity)) {
                // a body is no tool: a block whose drops need one drops nothing (ImpactDrops)
                if (level.destroyBlock(pos, ImpactDrops.drops(state, true), entity)) {
                    forgetCrack(level, pos, crack);
                    blockBroken = true;
                    kineticEnergy -= effectiveBreakCost;
                    if (!isFragile) kineticEnergy *= ENERGY_DAMPING_FACTOR;
                    if (kineticEnergy < 0) kineticEnergy = 0;
                    double newVelocityMag = Math.sqrt(2 * kineticEnergy / totalMass);
                    remainingVelocityMag = newVelocityMag;
                    if (!net.camacraft.fullstop.common.physics.rules.Foliage.harmless(state)) {
                        hardBroken = true;
                        smashDamage += Math.max(velocityMag * 20 - GRAZE_MIN_SPEED_MPS, 0) * GRAZE_DAMAGE_FACTOR;
                    }

                    // Ship blocks: punching through one slows the entity like any
                    // block, and the ship takes the momentum it lost there - except
                    // for the ship's own rider (a hard landing through its deck):
                    // rewriting velocity + hurtMarked + clearing collision flags
                    // while VS's dragging constraint owns the entity fights its
                    // solver and can wedge the player against the ship until they
                    // teleport out.
                    if (shipImpact == null || !shipImpact.rider()) {
                        Vec3 newVelocity = impactVelocity.normalize().scale(newVelocityMag);
                        Gravity.setWorldVelocity(entity, newVelocity, frame);
                        entity.hasImpulse = true;
                        entity.setOnGround(false);
                        entity.verticalCollision = false;
                        entity.horizontalCollision = false;
                        entity.hurtMarked = true;
                        if (shipImpact != null) {
                            ShipEntityHits.punchedThrough(level, entity, shipImpact, impactVelocity,
                                    (velocityMag - newVelocityMag) * 20.0);
                        }
                    }
                }
            }

            if (kineticEnergy > GRASS_PATH_THRESHOLD) {
                if (frame.vertical(impactVelocity.normalize()) < -0.5 && state.is(Blocks.GRASS_BLOCK)) {
                    level.playSound(null, pos, SoundEvents.SHOVEL_FLATTEN, SoundSource.BLOCKS, 1.0f, 1.0f);
                    level.setBlockAndUpdate(pos, Blocks.DIRT_PATH.defaultBlockState());
                }
            }

            // Cracks show from 15% of break energy — at the old 40% a medium-speed
            // impact that clearly thumped a wall showed nothing at all.
            double partialThreshold = 0.15;
            double damageRatio = available / breakCost;
            if (!blockBroken && damageRatio > partialThreshold) {
                if (crack != null) {
                    // Persistent path: the damage sticks to the BLOCK.
                    accumulateCrack(level, pos, state, crack, damageRatio);
                } else if (damageRatio < 1.0) {
                    // Transient per-entity overlay for everything else.
                    int crackStage = (int) (((damageRatio - partialThreshold) / (1.0 - partialThreshold)) * 9);
                    // Only one crack is tracked per entity; if this pass cracks a second
                    // block, clear the first immediately so it can't linger.
                    if (crackPosThisPass != null && !crackPosThisPass.equals(pos)) {
                        level.destroyBlockProgress(entity.getId(), crackPosThisPass, -1);
                    }
                    level.destroyBlockProgress(entity.getId(), pos, crackStage);
                    noteCrack(level, pos, false);
                    crackPosThisPass = pos;
                }
            }
        }

        updateCrack(entity, level, crackPosThisPass);

        if (blockBroken && hardBroken) {
            // Speed actually lost punching through counts like any other stopping force.
            double speedLostMps = (velocityMag - remainingVelocityMag) * 20;
            // In zero gravity nothing is a fall: every direction takes the horizontal threshold.
            boolean mostlyVertical = Math.abs(frame.vertical(impactVelocity)) > frame.horizontalDistance(impactVelocity)
                    && !Gravity.isWeightless(entity);
            double threshold = mostlyVertical
                    ? FullStopConfig.SERVER.velocityDamageThresholdVertical.get()
                    : FullStopConfig.SERVER.velocityDamageThresholdHorizontal.get();
            smashDamage += Math.max(speedLostMps - threshold, 0);
        }

        return new ImpactResult(blockBroken, blockBroken ? smashDamage : 0);
    }

    /**
     * A crackable block's remembered damage (see {@link CrackData}), shared by entity and ship
     * impacts.
     *
     * @param priorFraction damage already on the block, 0..0.95 (0 once healed)
     * @param sameImpact    the block was hit within {@link #CRACK_IMPACT_DEDUP_TICKS}: one physical
     *                      impact detected again, which must neither re-crack nor cheapen it
     */
    public record CrackHistory(BlockPos pos, CrackData data, float priorFraction, boolean sameImpact) {}

    /** The crack history of a {@code fullstop:crackable} block, or null for any other block. */
    @Nullable
    static CrackHistory crackHistory(ServerLevel level, BlockPos pos, BlockState state) {
        if (!state.is(FullStopTags.CRACKABLE)) return null;
        BlockPos crackPos = pos.immutable();
        CrackData crackData = CrackData.get(level);
        float priorFraction = 0;
        boolean sameImpact = false;
        AccumulatedCrack prior = crackData.cracks.get(crackPos);
        if (prior != null && prior.block() == state.getBlock()) {
            if (level.getGameTime() - prior.lastHitTime() < CRACK_IMPACT_DEDUP_TICKS) {
                sameImpact = true;
            } else if (crackStillValid(prior, level.getGameTime())) {
                priorFraction = prior.fraction();
            }
        }
        return new CrackHistory(crackPos, crackData, priorFraction, sameImpact);
    }

    /** A broken block's crack record and overlay go with it. */
    static void forgetCrack(ServerLevel level, BlockPos pos, @Nullable CrackHistory crack) {
        if (crack == null) return;
        crack.data().cracks.remove(crack.pos());
        crack.data().setDirty();
        level.destroyBlockProgress(crackOverlayId(pos), pos, -1);
    }

    /**
     * Adds a sub-break hit to a crackable block's persistent crack, with its overlay and a hit
     * sound. Capped at 0.95 so a heavily cracked block still needs one (trivial) finishing hit
     * instead of silently sitting at 100% or more.
     */
    static void accumulateCrack(ServerLevel level, BlockPos pos, BlockState state, CrackHistory crack, double damageRatio) {
        float accumulated = Math.min(crack.priorFraction() + (float) damageRatio, 0.95f);
        crack.data().cracks.put(crack.pos(),
                new AccumulatedCrack(accumulated, level.getGameTime(), state.getBlock()));
        crack.data().setDirty();
        level.destroyBlockProgress(crackOverlayId(pos), pos,
                Mth.clamp((int) (accumulated * 9.0f), 1, 9));
        noteCrack(level, pos, true);
        level.playSound(null, pos, state.getSoundType().getHitSound(), SoundSource.BLOCKS,
                1.0f, 0.8f + level.random.nextFloat() * 0.3f);
    }

    /**
     * What {@link #smashBlock} did: whether the block broke, the energy (FullStop units) that
     * took, and whether it cracked instead.
     */
    public record SmashOutcome(boolean broken, double spent, boolean cracked) {
        public static final SmashOutcome HELD = new SmashOutcome(false, 0, false);
    }

    /**
     * One block struck with {@code energy} FullStop energy units available - the same rules as
     * an entity's impact: it breaks when the energy covers {@code cost} (lowered by the block's
     * accumulated cracks, see {@link #crackHistory}), otherwise hits of 15% or more crack it
     * (persistently for {@code fullstop:crackable} blocks, as a fading overlay for the rest).
     * The caller has already asked the mob-griefing and minigame-host questions
     * ({@link BlockAlterRules}); the break event is posted here, right before the break.
     *
     * @param cost  what breaking the undamaged block costs, FullStop units
     * @param drops whether it drops like a mined block (doTileDrops still applies)
     * @param cause who answers for the break (a ship's pilot), or null for FullStop's fake player
     */
    public static SmashOutcome smashBlock(ServerLevel level, BlockPos pos, BlockState state, double cost,
                                          double energy, boolean drops, @Nullable Entity cause) {
        if (!(cost >= 0.0) || state.isAir()) return SmashOutcome.HELD;
        CrackHistory crack = crackHistory(level, pos, state);
        if (crack != null && crack.sameImpact()) return SmashOutcome.HELD;
        double priorFraction = crack != null ? crack.priorFraction() : 0;
        double effectiveCost = cost * (1.0 - priorFraction);

        if (energy >= effectiveCost) {
            // ships and contraptions smash many blocks a tick: their dust and sound are rationed (BreakEffects)
            if (BlockAlterRules.breakEventAllows(level, pos, state, cause) && BreakEffects.destroy(level, pos, drops, cause)) {
                forgetCrack(level, pos, crack);
                return new SmashOutcome(true, effectiveCost, false);
            }
            return SmashOutcome.HELD;
        }

        double damageRatio = cost > 0 ? energy / cost : 0;
        if (damageRatio > 0.15) {
            if (crack != null) {
                accumulateCrack(level, pos, state, crack, damageRatio);
            } else {
                // No entity to key it to: the position's own overlay id, which
                // fades on its own on the client once nothing refreshes it.
                int crackStage = (int) (((damageRatio - 0.15) / (1.0 - 0.15)) * 9);
                level.destroyBlockProgress(crackOverlayId(pos), pos, Mth.clamp(crackStage, 0, 9));
                noteCrack(level, pos, false);
            }
            return new SmashOutcome(false, 0, true);
        }
        return SmashOutcome.HELD;
    }

    /**
     * Decides whether a kinetic impact may toggle a door/trapdoor/fence gate open.
     * Door-likes are never slammed shut, never open below sprint speed, and doors
     * only give way when pushed the way they swing (with FACING) — hitting the
     * pull side or sliding along the wall leaves them closed. Fence gates swing
     * away from whoever opens them, so they open from both broad sides.
     */
    private static boolean shouldKineticOpen(BlockState state, Vec3 impactVelocityNative) {
        // Config kill-switch — covers both the impact path and openDoorsAhead.
        if (!FullStopConfig.SERVER.kineticDoorOpening.get()) return false;

        if (state.hasProperty(BlockStateProperties.OPEN) && state.getValue(BlockStateProperties.OPEN)) {
            return false;
        }

        if (state.getBlock() instanceof TrapDoorBlock) {
            return impactVelocityNative.length() * 20 >= DOOR_OPEN_MIN_SPEED_MPS;
        }

        Vec3 horizontal = new Vec3(impactVelocityNative.x, 0, impactVelocityNative.z);
        if (horizontal.length() * 20 < DOOR_OPEN_MIN_SPEED_MPS) return false;
        if (!state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) return false;

        Vec3 facingVec = Vec3.atLowerCornerOf(state.getValue(BlockStateProperties.HORIZONTAL_FACING).getNormal());
        double alignment = horizontal.normalize().dot(facingVec);

        if (state.getBlock() instanceof DoorBlock) {
            return alignment > 0.5;
        }
        return Math.abs(alignment) > 0.5;
    }

    /**
     * Opens doors/fence gates in a fast mover's path BEFORE it reaches them, so
     * sprinting through a door never scrubs speed: the raycast collision only sees
     * a door about one tick ahead, and by the time the server's block update
     * reaches the client, the client has already predicted a collision against
     * the still-closed panel. Looking three ticks of travel ahead hides both.
     */
    public static void openDoorsAhead(Entity entity, Vec3 nativeVelocity) {
        if (!FullStopConfig.SERVER.kineticDoorOpening.get()) return;
        if (!(entity.level() instanceof ServerLevel level) || !entity.isAlive()) return;
        if (entity instanceof Player player && player.isSpectator()) return;

        // Across the entity's gravity frame: on a plated wall "horizontal" is
        // along the wall.
        FullStopCapability doorCap = FullStopCapability.grabCapability(entity);
        GravityFrame doorFrame = doorCap != null ? doorCap.getFrame() : GravityFrame.DEFAULT;
        Vec3 horizontal = doorFrame.horizontalPart(nativeVelocity);
        if (horizontal.length() * 20 < DOOR_OPEN_MIN_SPEED_MPS) return;

        Vec3 direction = horizontal.normalize();
        double reach = Math.max(horizontal.length() * 3, 1.0);

        AABB box = entity.getBoundingBox();

        // Anything a door ray could hit lies inside the ray-start envelope swept
        // along the look-ahead (the rays start at minY+0.1, so the envelope floor
        // excludes the block layer a grounded entity stands on — otherwise the
        // skip never fires on flat ground). All air and no ship near → nothing to
        // open, skip the four clips (this runs every tick for every sprinting
        // entity, so it must be cheap).
        AABB rayEnvelope = new AABB(box.minX, Math.min(box.minY + 0.1, box.maxY), box.minZ,
                box.maxX, box.maxY, box.maxZ);
        AABB swept = rayEnvelope.expandTowards(direction.scale(reach)).inflate(0.001);
        if (!FastRaycast.mayHitAnything(level, swept) && !ShipCompat.anyShipsNearby(level, swept)) {
            return;
        }
        Vec3 center = box.getCenter();
        // min of both axes so the side rays stay inside non-square hitboxes
        // (and inside the pre-check envelope) for any travel direction.
        Vec3 side = new Vec3(-direction.z, 0, direction.x)
                .scale(Math.min(box.getXsize(), box.getZsize()) * 0.45);
        List<Vec3> starts = List.of(
                new Vec3(center.x, box.minY + 0.1, center.z),
                new Vec3(center.x, box.maxY - 0.1, center.z),
                new Vec3(center.x, box.minY + 0.1, center.z).add(side),
                new Vec3(center.x, box.minY + 0.1, center.z).subtract(side)
        );

        List<BlockPos> handled = new ArrayList<>();
        FakePlayer fakePlayer = null;
        for (Vec3 start : starts) {
            BlockHitResult hit = level.clip(new ClipContext(start, start.add(direction.scale(reach)),
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, entity));
            if (hit.getType() != HitResult.Type.BLOCK) continue;

            BlockPos pos = hit.getBlockPos();
            BlockState state = level.getBlockState(pos);
            // Trapdoors included: sprinting at a closed wall-mounted trapdoor
            // otherwise scrubbed a tick of speed before the impact path opened it.
            if (!(state.getBlock() instanceof DoorBlock) && !(state.getBlock() instanceof FenceGateBlock)
                    && !(state.getBlock() instanceof TrapDoorBlock)) continue;

            BlockPos mainPos = (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                    && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER)
                    ? pos.below() : pos;
            if (handled.contains(mainPos)) continue;
            handled.add(mainPos);

            if (!shouldKineticOpen(state, nativeVelocity)) continue;

            fakePlayer = preparedFakePlayer(fakePlayer, level, entity);
            state.use(level, fakePlayer, InteractionHand.MAIN_HAND, hit);
        }
    }

    /**
     * Presses buttons a fast mover actually runs INTO. Buttons have no collision
     * shape, so the COLLIDER raycasts (and therefore the impact allowlist) can
     * never see one — the entity's swept volume is scanned directly instead.
     * Three precision gates keep it from being hair-triggered: the sweep is one
     * tick of travel (no early full-block activation), the entity must overlap
     * the button's actual outline shape (not just its block space), and it must
     * be moving into the button's face — brushing along the wall a button sits
     * on doesn't press it, and floor buttons need something falling onto them.
     * POWERED acts as the natural rate limit.
     */
    public static void pressButtonsInPath(Entity entity, Vec3 nativeVelocity) {
        if (!FullStopConfig.SERVER.kineticButtonPressing.get()) return;
        if (!(entity.level() instanceof ServerLevel level) || !entity.isAlive()) return;
        if (entity instanceof Player player && player.isSpectator()) return;
        if (nativeVelocity.lengthSqr() < MIN_INTERACTION_VELOCITY * MIN_INTERACTION_VELOCITY) return;

        Vec3 moveDir = nativeVelocity.normalize();
        AABB swept = entity.getBoundingBox().expandTowards(nativeVelocity);
        for (BlockPos pos : BlockPos.betweenClosed(
                (int) Math.floor(swept.minX), (int) Math.floor(swept.minY), (int) Math.floor(swept.minZ),
                (int) Math.floor(swept.maxX), (int) Math.floor(swept.maxY), (int) Math.floor(swept.maxZ))) {
            BlockState state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof ButtonBlock button)) continue;
            if (state.getValue(BlockStateProperties.POWERED)) continue;
            if (!mayPressButton(entity, button)) continue;

            Direction outward = switch (state.getValue(BlockStateProperties.ATTACH_FACE)) {
                case FLOOR -> Direction.UP;
                case CEILING -> Direction.DOWN;
                case WALL -> state.getValue(BlockStateProperties.HORIZONTAL_FACING);
            };
            if (moveDir.dot(Vec3.atLowerCornerOf(outward.getNormal())) > -0.3) continue;

            VoxelShape shape = state.getShape(level, pos);
            if (shape.isEmpty()) continue;
            AABB buttonBox = shape.bounds().move(pos);
            if (!swept.intersects(buttonBox)) continue;

            pressButton(level, pos.immutable(), state, button, entity);
        }
    }

    /**
     * Presses a button the way a player's use or an arrow's hit does: the press, its click (vanilla's
     * {@code press} is silent; only the release later clicked) and the game event for sculk sensors.
     */
    private static void pressButton(Level level, BlockPos pos, BlockState state, ButtonBlock button, Entity by) {
        button.press(state, level, pos);
        ((ButtonBlockAccessor) button).fullstop$playSound(null, level, pos, true);
        level.gameEvent(by, net.minecraft.world.level.gameevent.GameEvent.BLOCK_ACTIVATE, pos);
    }

    /** The last crater {@code entity} dug, or null (game tests). */
    @Nullable
    public static Crater lastCrater(Entity entity) {
        return CRATERS.get(entity.getId());
    }

    /**
     * Whether {@code entity} may press {@code button} by running into it. Vanilla lets an arrow press
     * a wooden button and never a stone one; a projectile FullStop flings at a button (an arrow, a
     * snowball, a fireball) keeps to that rule, so stone buttons answer only to bodies.
     */
    private static boolean mayPressButton(Entity entity, ButtonBlock button) {
        if (!FullStopConfig.SERVER.kineticButtonPressing.get()) return false;
        return !(entity instanceof net.minecraft.world.entity.projectile.Projectile)
                || ((ButtonBlockAccessor) button).fullstop$arrowsCanPress();
    }

    /**
     * The crater pass of {@link #handleBlockImpacts}: a wide body's landing breaks the blocks under its
     * whole footprint, and with energy to spare a shallow bowl below (the footprint shrunk a block a
     * side each layer down, to its centre column at the narrowest), {@code impactCraterMaxDepth}
     * layers at most and never further than {@code impactCraterMaxRadius} from the centre column.
     * <p>
     * The face is the hit the body struck most head-on; the surface layer is that face's block nearest
     * the body (the highest block under a falling giant). Blocks go from the centre outward, each
     * costing what an impact costs it ({@link #smashBlock}: the same rules as the rays, cracks and
     * the break event included), so the energy runs out in a centred hole and the block it stopped
     * at is cracked. The impact's damping applies once a layer, not once a block, or a wide footprint
     * would dissipate everything in its first row. Graze damage is earned once a layer too.
     * <p>
     * Dug once per impact ({@link #CRATER_DEDUP_TICKS}: the same landing is detected on consecutive
     * ticks); nothing for a ship's hull (ShipEntityHits' business), slime, honey, beds and the
     * interaction blocks, blocks without a collision shape, unbreakable blocks, or where a claim or
     * a minigame host forbids it.
     *
     * @return what it did, null when no crater was considered (dedup, a graze, a narrow body, a hull)
     */
    @Nullable
    private static Crater craterPass(ServerLevel level, Entity entity, Vec3 impactVelocity, double velocityMag,
                                     double energy, List<BlockHitResult> hits) {
        long now = level.getGameTime();
        Crater last = CRATERS.get(entity.getId());
        if (last != null && now - last.tick() < CRATER_DEDUP_TICKS) return null;
        if (hits.isEmpty() || impactVelocity.lengthSqr() < 1.0e-12) return null;

        // The face the body struck most head-on.
        Vec3 travel = impactVelocity.normalize();
        Direction face = null;
        double best = CRATER_MIN_APPROACH;
        BlockPos reference = null;
        for (BlockHitResult hit : hits) {
            Direction d = hit.getDirection();
            double opposed = -travel.dot(Vec3.atLowerCornerOf(d.getNormal()));
            if (opposed > best) {
                best = opposed;
                face = d;
                reference = hit.getBlockPos();
            }
        }
        if (face == null) return null;
        if (ShipCompat.isShipBlock(level, reference)) return null;

        // The surface: of that face's hits, the block nearest the body along the face (a face pointing
        // +axis toward the body: the largest coordinate).
        Direction.Axis axis = face.getAxis();
        boolean positive = face.getAxisDirection() == Direction.AxisDirection.POSITIVE;
        int surface = reference.get(axis);
        for (BlockHitResult hit : hits) {
            if (hit.getDirection() != face) continue;
            int c = hit.getBlockPos().get(axis);
            if (positive ? c > surface : c < surface) surface = c;
        }

        // The footprint: the body's box across the face, in blocks.
        Direction.Axis u = axis == Direction.Axis.X ? Direction.Axis.Y : Direction.Axis.X;
        Direction.Axis v = axis == Direction.Axis.Z ? Direction.Axis.Y : Direction.Axis.Z;
        // "Wide" is the body's own width, whichever face it struck: a player is tall enough to cover two
        // rows of a wall but stays a narrow body whose rays do the work.
        if (entity.getBbWidth() < CRATER_MIN_WIDTH) return null;
        AABB box = entity.getBoundingBox();
        int uMin = Mth.floor(box.min(u) + 1.0e-4), uMax = Mth.floor(box.max(u) - 1.0e-4);
        int vMin = Mth.floor(box.min(v) + 1.0e-4), vMax = Mth.floor(box.max(v) - 1.0e-4);
        if ((uMax - uMin + 1) * (vMax - vMin + 1) <= 1) return null;
        double cu = box.getCenter().get(u), cv = box.getCenter().get(v);
        int uCentre = Mth.floor(cu), vCentre = Mth.floor(cv);
        int radius = FullStopConfig.SERVER.impactCraterMaxRadius.get();
        uMin = Math.max(uMin, uCentre - radius);
        uMax = Math.min(uMax, uCentre + radius);
        vMin = Math.max(vMin, vCentre - radius);
        vMax = Math.min(vMax, vCentre + radius);
        int footprint = (uMax - uMin + 1) * (vMax - vMin + 1);

        int into = positive ? -1 : 1; // away from the body, into the ground
        int maxDepth = FullStopConfig.SERVER.impactCraterMaxDepth.get();
        double grazePerLayer = Math.max(velocityMag * 20 - GRAZE_MIN_SPEED_MPS, 0) * GRAZE_DAMAGE_FACTOR;
        int blocks = 0;
        int layers = 0;
        double smash = 0;
        boolean spent = false;
        for (int depth = 0; depth < maxDepth && !spent; depth++) {
            int lu0 = uMin + depth, lu1 = uMax - depth, lv0 = vMin + depth, lv1 = vMax - depth;
            if (lu0 > lu1 || lv0 > lv1) {
                if (depth == 0) break;
                lu0 = lu1 = Mth.clamp(uCentre, uMin, uMax); // the bowl narrows to the centre column
                lv0 = lv1 = Mth.clamp(vCentre, vMin, vMax);
            }
            int along = surface + into * depth;
            List<BlockPos> layer = new ArrayList<>((lu1 - lu0 + 1) * (lv1 - lv0 + 1));
            for (int a = lu0; a <= lu1; a++) {
                for (int b = lv0; b <= lv1; b++) {
                    layer.add(craterPos(axis, along, a, b));
                }
            }
            layer.sort(java.util.Comparator.comparingDouble(pos ->
                    Mth.square(pos.get(u) + 0.5 - cu) + Mth.square(pos.get(v) + 0.5 - cv)));
            int brokeHere = 0;
            for (BlockPos pos : layer) {
                BlockState state = level.getBlockState(pos);
                double cost = craterCost(level, pos, state, entity);
                if (cost < 0) continue;
                SmashOutcome outcome = smashBlock(level, pos, state, cost, energy, true, entity);
                if (outcome.broken()) {
                    energy -= outcome.spent();
                    brokeHere++;
                } else {
                    // Not enough for this block: the hole ends here (the block is cracked if the hit was worth it).
                    spent = true;
                    break;
                }
            }
            if (brokeHere == 0) break;
            blocks += brokeHere;
            layers++;
            energy *= ENERGY_DAMPING_FACTOR;
            smash += grazePerLayer;
        }
        if (energy < 0) energy = 0;
        Crater crater = new Crater(now, blocks, layers, footprint, energy, smash);
        CRATERS.put(entity.getId(), crater);
        if (blocks > 0 && FullStopConfig.SERVER.debugImpactLog.get()) {
            LOGGER.info("[FullStop] {} crashes at {} into the {} face: crater of {} blocks in {} layer(s) under a {}-block footprint, energy left {}",
                    entity.getName().getString(), String.format(java.util.Locale.ROOT, "%.1f m/s", velocityMag * 20), face,
                    blocks, layers, footprint, String.format(java.util.Locale.ROOT, "%.2f", energy));
        }
        return crater;
    }

    /**
     * A position {@code along} the face's axis with the footprint coordinates {@code a} (X, or Y for
     * an X face) and {@code b} (Z, or Y for a Z face).
     */
    private static BlockPos craterPos(Direction.Axis axis, int along, int a, int b) {
        return switch (axis) {
            case X -> new BlockPos(along, a, b);
            case Y -> new BlockPos(a, along, b);
            case Z -> new BlockPos(a, b, along);
        };
    }

    /**
     * What breaking {@code state} in a crater costs (FullStop energy units), or -1 for a block a crater
     * leaves alone: air and anything without a collision shape (nothing landed on there), the blocks
     * with their own reactions (slime, honey, beds and #fullstop:springy, doors, gates, trapdoors, note blocks, buttons,
     * bells), a ship's hull, unbreakable blocks, and wherever a claim or a minigame host forbids it.
     */
    private static double craterCost(ServerLevel level, BlockPos pos, BlockState state, Entity entity) {
        if (state.isAir()) return -1;
        if (net.camacraft.fullstop.common.physics.collision.CommonCollisionDetector.isLiquidBlock(state)) return -1;
        Block block = state.getBlock();
        if (block instanceof SlimeBlock || block instanceof HoneyBlock || FullStopTags.landsAsBed(state)
                || block instanceof DoorBlock || block instanceof TrapDoorBlock || block instanceof FenceGateBlock
                || block instanceof NoteBlock || block instanceof ButtonBlock || block instanceof BellBlock) return -1;
        if (state.getCollisionShape(level, pos).isEmpty()) return -1;
        if (net.camacraft.fullstop.common.physics.rules.StuckBlocks.catches(state)) return -1;
        if (ShipCompat.isShipBlock(level, pos)) return -1;
        float hardness = state.getDestroySpeed(level, pos);
        if (hardness < 0) return -1;
        if (!BlockAlterRules.mayAlter(level, pos, entity)) return -1;
        return (state.is(FullStopTags.FRAGILE) ? 0.01 : hardness) * HARDNESS_BREAK_THRESHOLD_MULTIPLIER;
    }

    /** Clears this entity's crack overlay if it stopped hitting the cracked block. */
    public static void clearCrack(Entity entity, ServerLevel level) {
        updateCrack(entity, level, null);
    }

    private static void updateCrack(Entity entity, ServerLevel level, BlockPos newCrack) {
        CrackEntry previous = LAST_CRACK.get(entity.getId());
        if (previous != null && (!previous.pos().equals(newCrack) || previous.dimension() != level.dimension())) {
            ServerLevel crackLevel = level.getServer().getLevel(previous.dimension());
            if (crackLevel != null) {
                crackLevel.destroyBlockProgress(entity.getId(), previous.pos(), -1);
            }
        }
        if (newCrack != null) {
            LAST_CRACK.put(entity.getId(), new CrackEntry(level.dimension(), newCrack));
        } else {
            LAST_CRACK.remove(entity.getId());
        }
    }

    private static FakePlayer preparedFakePlayer(FakePlayer existing, ServerLevel level, Entity entity) {
        if (existing != null) return existing;
        FakePlayer fakePlayer = FakePlayerFactory.getMinecraft(level);
        fakePlayer.setPos(entity.position());
        fakePlayer.setXRot(entity.getXRot());
        fakePlayer.setYRot(entity.getYRot());
        fakePlayer.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        return fakePlayer;
    }

    private static boolean handleDripstoneSideImpact(Entity entity, Vec3 impactVelocity, List<BlockPos> impactedBlocks, List<BlockHitResult> impactedHits) {
        if (impactVelocity.horizontalDistanceSqr() < 0.09) return false;

        ServerLevel level = (ServerLevel) entity.level();

        for (int i = 0; i < impactedBlocks.size(); i++) {
            BlockPos pos = impactedBlocks.get(i);
            BlockState state = level.getBlockState(pos);
            BlockHitResult hitResult = impactedHits.get(i);

            if (state.getBlock() instanceof PointedDripstoneBlock && hitResult.getDirection().getAxis().isHorizontal()) {
                // A spike on a Valkyrien Skies ship stays with it: the ship holds its blocks, and
                // a falling block at its shipyard position would appear far out in the world.
                if (GravityBlockHandler.onShip(level, pos)) continue;
                if (BlockAlterRules.mayGrief(level, entity) && BlockAlterRules.mayBreak(level, pos, state, entity)) {
                    level.playSound(null, pos, SoundEvents.POINTED_DRIPSTONE_BREAK, SoundSource.BLOCKS, 1.0f, 1.0f);
                    if (Gravity.ambientStrength(level, Vec3.atCenterOf(pos)) < Gravity.WEIGHTLESS_BELOW) {
                        // Zero gravity: a spike knocked loose would only float until it popped
                        // into an item; it just breaks off.
                        level.destroyBlock(pos, ImpactDrops.drops(state, true), entity);
                        return true;
                    }
                    FallingBlockEntity fallingSpike = FallingBlockEntity.fall(level, pos, state);
                    // Vanilla handles the impact from here: hurtEntities gives the spike
                    // the proper falling_stalactite damage on whatever it lands on.
                    fallingSpike.setHurtsEntities(1.0F, 40);
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean handleFallingBlockInteraction(ServerLevel level, BlockPos pos, BlockState state, BlockHitResult hitResult, FakePlayer fakePlayer, FallingBlockEntity fallingBlock) {
        BlockState fallingState = fallingBlock.getBlockState();

        // Sticky carriers (slime/honey) bounce instead of shattering — BounceHandler owns them.
        if (fallingState.isStickyBlock()) {
            return false;
        }

        if (fallingState.getBlock() instanceof PointedDripstoneBlock) {
            if (!BlockAlterRules.mayBreak(level, pos, state, fallingBlock)) return false;
            level.destroyBlock(pos, ImpactDrops.drops(state, true));
            level.levelEvent(PARTICLES_DESTROY_BLOCK, pos, Block.getId(state));
            fallingBlock.discard();
            return true;
        }

        float fallingHardness = fallingState.getDestroySpeed(level, fallingBlock.blockPosition());
        float hitHardness = state.getDestroySpeed(level, pos);

        if (fallingState.is(BlockTags.SAND) && FullStopConfig.SERVER.sandBlasting.get()
                && BlockAlterRules.mayAlter(level, pos, fallingBlock)) {
            boolean blasted = false;
            if (state.getBlock() instanceof WeatheringCopper) {
                Optional<BlockState> previous = WeatheringCopper.getPrevious(state);
                if (previous.isPresent()) {
                    level.setBlockAndUpdate(pos, previous.get());
                    blasted = true;
                }
            }
            if (!blasted) {
                ItemStack axe = new ItemStack(Items.IRON_AXE);
                UseOnContext context = new UseOnContext(level, fakePlayer, InteractionHand.MAIN_HAND, axe, hitResult);
                BlockState modified = state.getToolModifiedState(context, ToolActions.AXE_STRIP, false);
                if (modified != null) {
                    level.setBlockAndUpdate(pos, modified);
                    blasted = true;
                }
            }
            if (blasted) {
                level.levelEvent(LEVEL_EVENT_WAX_OFF, pos, 0);
                level.levelEvent(PARTICLES_DESTROY_BLOCK, fallingBlock.blockPosition(), Block.getId(fallingState));
                if (level.getGameRules().getBoolean(GameRules.RULE_DOBLOCKDROPS)) {
                    fallingBlock.spawnAtLocation(fallingState.getBlock());
                }
                fallingBlock.discard();
                return true;
            }
        }

        if (hitHardness > fallingHardness) {
            level.levelEvent(PARTICLES_DESTROY_BLOCK, fallingBlock.blockPosition(), Block.getId(fallingState));
            if (level.getGameRules().getBoolean(GameRules.RULE_DOBLOCKDROPS)) {
                fallingBlock.spawnAtLocation(fallingState.getBlock());
            }
            fallingBlock.discard();
            return true;
        }
        return false;
    }
}
