package com.marcp.directauth.mixin;

import com.marcp.directauth.events.PlayerRestrictionHandler;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Los golpes a un jugador sin autenticar. */
@Mixin(Player.class)
public abstract class MixinPlayerDamage {

    /**
     * Un golpe se rechaza entero, antes de que la armadura pierda durabilidad: hurt devuelve false,
     * así que el atacante tampoco le deja fuego ni efectos (ni retroceso). Como
     * EntityInvulnerabilityCheckEvent de NeoForge.
     */
    @Inject(method = "isInvulnerableTo", at = @At("HEAD"), cancellable = true)
    private void directAuth$invulnerableWhileUnauthenticated(DamageSource source, CallbackInfoReturnable<Boolean> cir) {
        if (PlayerRestrictionHandler.isRestricted(this)) cir.setReturnValue(true);
    }

    /**
     * Respaldo, por si otra mod hace daño sin pasar por la comprobación de arriba: ni vida ni
     * corazones de absorción. Como LivingDamageEvent.Pre de NeoForge: el daño se anula ya reducido
     * por armadura y efectos y antes de restarlo de la absorción.
     */
    @ModifyVariable(method = "actuallyHurt",
        at = @At(value = "INVOKE_ASSIGN", target = "Lnet/minecraft/world/entity/player/Player;getDamageAfterMagicAbsorb(Lnet/minecraft/world/damagesource/DamageSource;F)F"),
        argsOnly = true)
    private float directAuth$noDamageWhileUnauthenticated(float damage) {
        return PlayerRestrictionHandler.onDamage(this, damage);
    }
}
