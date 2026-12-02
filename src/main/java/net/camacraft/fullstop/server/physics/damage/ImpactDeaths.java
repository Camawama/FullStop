package net.camacraft.fullstop.server.physics.damage;

import net.camacraft.fullstop.FullStop;
import net.camacraft.fullstop.FullStopConfig;
import net.camacraft.fullstop.common.capability.FullStopCapability;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.common.util.FakePlayer;
import org.jetbrains.annotations.Nullable;

/**
 * A death that a damaging block dealt to a body that had just slammed into it carries the speed of the slam in its
 * message, as Full Stop's own impact deaths do ("was impaled on a spike (going 24.60 m/s)"). Supplementaries' bamboo
 * spikes, a cactus, a sweet berry bush: each deals its own damage with its own message, which had no speed, however hard
 * the body came down on it. Heat and every other state never take one: a fire, a campfire, lava and magma burn whatever
 * the speed (2.0.9 let any block's damage without an entity take it, and a player who ran into a fire "went up in
 * flames (going 9 m/s)").
 *
 * <p>The rule: the killing hit came from no entity (a block's or the world's damage; a fake player a block hurts
 * through, as Supplementaries' spikes do when they drop player loot, counts as none), it is not Full Stop's own (that
 * already carries the speed), its type is one a body meets by striking something ({@code #fullstop:impact_speed}: a
 * cactus, a berry bush, spikes, thorns, brambles, a stalagmite, a fall, a wall flown into) and none of
 * {@code #fullstop:no_impact_speed} (a pack's way to take one out again), and Full Stop measured the body coming in fast
 * just before it: a hard stop (at
 * least {@link #MIN_STOP_MPS} lost in a tick, coming in at {@link #MIN_SPEED_MPS} or more) within
 * {@link #IMPACT_WINDOW_TICKS} ticks, or a move at that speed on the tick before (a block's hit on the very tick the
 * body met it comes before Full Stop's measure of the stop). The speed shown is the speed it came in at.
 *
 * <p>Cost: two field writes a moving body a tick ({@link #note}); the rest only when a death message is made (mixin
 * {@code CombatTrackerImpactSpeedMixin}). Switch: {@code deathMessageAppend}, as for Full Stop's own messages.
 */
public final class ImpactDeaths {
    /** Coming in slower than this (m/s) is no slam: walking into a cactus says nothing of speed. */
    public static final double MIN_SPEED_MPS = 8.0;
    /** The least speed lost in a tick (m/s) that counts as having struck something. */
    public static final double MIN_STOP_MPS = 4.0;
    /**
     * How long a hard stop counts (ticks): a block's next hit after Full Stop's own lands when the hurt cooldown has
     * half run (10 ticks), and a body stuck in spikes or a bush takes it a moment later.
     */
    public static final int IMPACT_WINDOW_TICKS = 20;
    /** How long a fast move counts (ticks): the hit on the tick the body met the block. */
    public static final int MOTION_WINDOW_TICKS = 2;

    /** Damage types a body meets by striking something: only their deaths take the speed. */
    public static final TagKey<DamageType> IMPACT_SPEED =
            TagKey.create(Registries.DAMAGE_TYPE, new ResourceLocation(FullStop.MODID, "impact_speed"));

    /** Damage types whose deaths never take a speed: they come from a state, not from what was struck. */
    public static final TagKey<DamageType> NO_IMPACT_SPEED =
            TagKey.create(Registries.DAMAGE_TYPE, new ResourceLocation(FullStop.MODID, "no_impact_speed"));

    private ImpactDeaths() {
    }

    /** Every tick a living body is measured (the server's physics dispatch): its hard stops and fast moves. */
    public static void note(Entity entity, FullStopCapability cap) {
        if (!(entity instanceof LivingEntity)) return;
        long now = entity.level().getGameTime();
        if (cap.getStoppingForce() >= MIN_STOP_MPS) {
            double in = cap.getPreImpactScaledVelocity().length();
            if (in >= MIN_SPEED_MPS) cap.noteImpactSpeed(now, in, IMPACT_WINDOW_TICKS);
        }
        double moving = cap.getCurrentScaledVelocity().length();
        if (moving >= MIN_SPEED_MPS) cap.noteMotionSpeed(now, moving);
    }

    /** A hit Full Stop measured itself somewhere else (a passable point met from inside its block). */
    public static void noteHit(Entity entity, double mps) {
        if (!(entity instanceof LivingEntity) || mps < MIN_SPEED_MPS) return;
        FullStopCapability cap = FullStopCapability.grabCapability(entity);
        if (cap != null) cap.noteImpactSpeed(entity.level().getGameTime(), mps, IMPACT_WINDOW_TICKS);
    }

    /**
     * {@code message} (the combat tracker's death message for {@code victim}, killed by {@code killing}) with the
     * speed of the slam appended, or null when it keeps its own words.
     */
    @Nullable
    public static Component decorate(LivingEntity victim, DamageSource killing, Component message) {
        if (victim.level().isClientSide || message == null) return null;
        if (!FullStopConfig.SERVER_SPEC.isLoaded() || !FullStopConfig.SERVER.deathMessageAppend.get()) return null;
        if (killing instanceof FullStopDamageSources.KineticSource) return null;
        if (!killing.is(IMPACT_SPEED) || killing.is(NO_IMPACT_SPEED)) return null;
        if (!fromNoEntity(killing.getDirectEntity(), victim)) return null;
        FullStopCapability cap = FullStopCapability.grabCapability(victim);
        if (cap == null) return null;
        double speed = cap.deathSpeedAt(victim.level().getGameTime(), IMPACT_WINDOW_TICKS, MOTION_WINDOW_TICKS);
        if (speed < MIN_SPEED_MPS) return null;
        return message.copy().append(FullStopDamageSources.speedSuffix(speed));
    }

    /** No entity struck the blow: none at all, the victim itself, or a fake player a block hurts through. */
    private static boolean fromNoEntity(@Nullable Entity direct, LivingEntity victim) {
        if (direct == null || direct == victim) return true;
        if (direct instanceof FakePlayer) return true;
        // a mod's own fake player (Moonlight's): a server player the server doesn't list
        return direct instanceof ServerPlayer player && player.getServer() != null
                && player.getServer().getPlayerList().getPlayer(player.getUUID()) != player;
    }
}
