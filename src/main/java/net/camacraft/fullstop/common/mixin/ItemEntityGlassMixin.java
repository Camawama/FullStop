package net.camacraft.fullstop.common.mixin;

import net.camacraft.fullstop.server.physics.interaction.ThrownItemImpacts;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A thrown or dropped item that hit glass hard enough this tick cracks or breaks it ({@link ThrownItemImpacts}): the
 * item's velocity as its tick began, and at the tick's end whether its move was stopped and on which axes (vanilla
 * zeroes a collided axis of the velocity and sets the collision flags). On the item's own tick rather than inside
 * {@code Entity.move}: the move's own end did not see the hit in the game tests (another mod's handling of the move),
 * the tick's end always does. One reference stored and one length test per item a tick; plain Mixin.
 */
@Mixin(ItemEntity.class)
public abstract class ItemEntityGlassMixin {

    /** The item's velocity as its tick began. */
    @Unique
    private Vec3 fullstop$tickVelocity;

    @Inject(method = "tick", at = @At("HEAD"))
    private void fullstop$beforeTick(CallbackInfo ci) {
        fullstop$tickVelocity = ((ItemEntity) (Object) this).getDeltaMovement();
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void fullstop$afterTick(CallbackInfo ci) {
        ThrownItemImpacts.afterTick((ItemEntity) (Object) this, fullstop$tickVelocity);
    }
}
