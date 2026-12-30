package com.marcp.directauth.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.marcp.directauth.events.HiddenPositions;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Los eventos de cambio de dimensión de un jugador que entró escondido en el spawn (HiddenPositions).
 * Solo cambian los eventos: lo que hace vanilla, no.
 */
@Mixin(ServerPlayer.class)
public abstract class MixinServerPlayerChangeDimension {

    /**
     * Al volver a su sitio no hay EntityTravelToDimensionEvent: para las demás mods ya está allí, y
     * algunas guardan ahí lo que lleva encima como lo de la dimensión en la que está la entidad.
     */
    @WrapOperation(method = "changeDimension", at = @At(value = "INVOKE",
        target = "Lnet/neoforged/neoforge/common/CommonHooks;onTravelToDimension(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/resources/ResourceKey;)Z"))
    private boolean directAuth$returnWithoutTravelling(Entity entity, ResourceKey<Level> to, Operation<Boolean> original) {
        return HiddenPositions.isReturning((ServerPlayer) (Object) this, to) || original.call(entity, to);
    }

    /**
     * PlayerChangedDimensionEvent sí se dispara (muchas mods reenvían entonces sus datos al cliente,
     * que estrena jugador al cambiar de mundo), pero sale de su dimensión real, no del Overworld.
     */
    @ModifyArg(method = "changeDimension", index = 1, at = @At(value = "INVOKE",
        target = "Lnet/neoforged/neoforge/event/EventHooks;firePlayerChangedDimensionEvent(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/resources/ResourceKey;)V"))
    private ResourceKey<Level> directAuth$realDimension(ResourceKey<Level> from) {
        return HiddenPositions.dimensionLeft((ServerPlayer) (Object) this, from);
    }
}
