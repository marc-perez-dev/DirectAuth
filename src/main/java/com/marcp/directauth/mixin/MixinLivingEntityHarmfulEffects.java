package com.marcp.directauth.mixin;

import com.marcp.directauth.events.PlayerRestrictionHandler;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Los efectos dañinos que llegan sin golpe (pociones arrojadizas, nubes) tampoco se le quedan a un
 * jugador sin autenticar (MobEffectEvent.Applicable en NeoForge). Los que ya tenía no pasan por
 * aquí: se cargan con el jugador.
 */
@Mixin(LivingEntity.class)
public abstract class MixinLivingEntityHarmfulEffects {

    @Inject(method = "canBeAffected", at = @At("HEAD"), cancellable = true)
    private void directAuth$noHarmfulEffectWhileUnauthenticated(MobEffectInstance effect, CallbackInfoReturnable<Boolean> cir) {
        if (effect.getEffect().value().getCategory() == MobEffectCategory.HARMFUL && PlayerRestrictionHandler.isRestricted(this)) {
            cir.setReturnValue(false);
        }
    }
}
