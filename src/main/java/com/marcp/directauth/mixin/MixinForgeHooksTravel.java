package com.marcp.directauth.mixin;

import com.marcp.directauth.events.HiddenPositions;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraftforge.common.ForgeHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Cuando un jugador que entró escondido en el spawn (HiddenPositions) vuelve a su sitio no hay
 * EntityTravelToDimensionEvent: para las demás mods ya está allí, y algunas guardan ahí lo que lleva
 * encima como lo de la dimensión en la que está la entidad. El viaje se permite sin preguntar. El
 * otro evento, PlayerChangedDimensionEvent, en MixinServerPlayerChangedDimension.
 * <p>
 * Aquí, y no en las llamadas de ServerPlayer (teleportTo y changeDimension): sin MixinExtras haría
 * falta un @Redirect, que choca con el de cualquier otra mod en la misma llamada.
 */
@Mixin(value = ForgeHooks.class, remap = false)
public abstract class MixinForgeHooksTravel {

    @Inject(method = "onTravelToDimension", at = @At("HEAD"), cancellable = true)
    private static void directAuth$returnWithoutTravelling(Entity entity, ResourceKey<Level> dimension, CallbackInfoReturnable<Boolean> cir) {
        if (entity instanceof ServerPlayer player && HiddenPositions.isReturning(player, dimension)) {
            cir.setReturnValue(true);
        }
    }
}
