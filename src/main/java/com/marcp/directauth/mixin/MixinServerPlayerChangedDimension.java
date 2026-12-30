package com.marcp.directauth.mixin;

import com.marcp.directauth.events.HiddenPositions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * AFTER_PLAYER_CHANGE_WORLD de un jugador que entró escondido en el spawn: sale de su dimensión
 * real, no del Overworld (HiddenPositions.dimensionLeft). Fabric API lo dispara al final de
 * triggerDimensionChangeTriggers con el argumento de ese método, así que se cambia ahí, cuando
 * vanilla ya lo ha usado (los logros siguen viendo el Overworld). Con menos prioridad que la de
 * Fabric API (1000), esta inyección va delante de la suya.
 */
@Mixin(value = ServerPlayer.class, priority = 900)
public abstract class MixinServerPlayerChangedDimension {

    @ModifyVariable(method = "triggerDimensionChangeTriggers", at = @At("TAIL"), argsOnly = true)
    private ServerLevel directAuth$realDimension(ServerLevel origin) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        ServerLevel left = player.getServer().getLevel(HiddenPositions.dimensionLeft(player, origin.dimension()));
        // null: otra mod ha quitado ese mundo mientras estaba en la jaula
        return left != null ? left : origin;
    }
}
