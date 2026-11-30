package net.camacraft.fullstop.common.mixin;

import net.camacraft.fullstop.server.physics.damage.ImpactDeaths;
import net.minecraft.network.chat.Component;
import net.minecraft.world.damagesource.CombatEntry;
import net.minecraft.world.damagesource.CombatTracker;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * A death a damaging block dealt to a body that had just slammed into it gets the speed of the slam appended to its
 * message ({@link ImpactDeaths#decorate}): every death message of a living body (a player's broadcast, a named mob's
 * log line, a pet's owner's notice) is made here, on the server. An inject at the return, which stacks with any other.
 */
@Mixin(CombatTracker.class)
public abstract class CombatTrackerImpactSpeedMixin {

    @Shadow
    @Final
    private List<CombatEntry> entries;

    @Shadow
    @Final
    private LivingEntity mob;

    @Inject(method = "getDeathMessage", at = @At("RETURN"), cancellable = true)
    private void fullstop$impactSpeed(CallbackInfoReturnable<Component> cir) {
        if (entries.isEmpty()) return;
        Component decorated = ImpactDeaths.decorate(mob, entries.get(entries.size() - 1).source(), cir.getReturnValue());
        if (decorated != null) cir.setReturnValue(decorated);
    }
}
