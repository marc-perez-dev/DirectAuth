package com.marcp.directauth.mixin;

import com.marcp.directauth.events.HiddenPositions;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * PlayerChangedDimensionEvent de un jugador que entró escondido en el spawn: sale de su dimensión
 * real, no del Overworld (HiddenPositions.dimensionLeft). Solo cambia el evento: vanilla no lo usa.
 */
@Mixin(ServerPlayer.class)
public abstract class MixinServerPlayerChangedDimension {

    /** El teletransporte del login (y cualquier otro). */
    @ModifyArg(method = "teleportTo(Lnet/minecraft/server/level/ServerLevel;DDDFF)V", index = 1, at = @At(value = "INVOKE", remap = false,
        target = "Lnet/minecraftforge/event/ForgeEventFactory;firePlayerChangedDimensionEvent(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/resources/ResourceKey;)V"))
    private ResourceKey<Level> directAuth$realDimensionOnTeleport(ResourceKey<Level> from) {
        return HiddenPositions.dimensionLeft((ServerPlayer) (Object) this, from);
    }

    /** Un portal, u otra mod, mientras está en la jaula. Método de Forge: su nombre no se remapea. */
    @ModifyArg(method = "changeDimension(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraftforge/common/util/ITeleporter;)Lnet/minecraft/world/entity/Entity;", remap = false, index = 1, at = @At(value = "INVOKE", remap = false,
        target = "Lnet/minecraftforge/event/ForgeEventFactory;firePlayerChangedDimensionEvent(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/resources/ResourceKey;)V"))
    private ResourceKey<Level> directAuth$realDimensionOnPortal(ResourceKey<Level> from) {
        return HiddenPositions.dimensionLeft((ServerPlayer) (Object) this, from);
    }
}
