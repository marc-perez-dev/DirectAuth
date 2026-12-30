package com.marcp.directauth.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.marcp.directauth.events.HiddenPositions;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Compatibilidad con World Switcher (un inventario por mundo): al entrar compara la dimensión en la
 * que aparece el jugador con la que recordaba, y si no coinciden le cambia el inventario y lo
 * teletransporta. A quien entra escondido en el spawn (HiddenPositions) le daría el del Overworld, y
 * al volver a su sitio con el login no se lo cambiaría de nuevo, porque para las demás mods nunca
 * salió de allí. Aquí ve la dimensión real, y no cambia nada.
 *
 * @Pseudo + require = 0: sin World Switcher el mixin no se aplica. El destino es la clase anónima
 * PlayerStateManager.EVENTS; si una versión nueva la cambia, lo detecta el escenario
 * "world-switcher" de tools/mod-tests.
 */
@Pseudo
@Mixin(targets = "net.geraldhofbauer.worldswitcher.player.PlayerStateManager$1", remap = false)
public abstract class MixinWorldSwitcherLogin {

    @WrapOperation(method = "onPlayerLoggedIn", require = 0, at = @At(value = "INVOKE", ordinal = 0,
        target = "Lnet/geraldhofbauer/worldswitcher/world/WorldRegistry;inventoryGroupOf(Lnet/minecraft/server/MinecraftServer;Lnet/minecraft/resources/ResourceKey;)Ljava/lang/String;"))
    private String directAuth$realGroupAtLogin(MinecraftServer server, ResourceKey<Level> dimension, Operation<String> original,
                                               PlayerEvent.PlayerLoggedInEvent event) {
        return original.call(server, directAuth$real(event.getEntity(), dimension));
    }

    @WrapOperation(method = "onEntityJoinLevel", require = 0, at = @At(value = "INVOKE", ordinal = 0,
        target = "Lnet/geraldhofbauer/worldswitcher/world/WorldRegistry;inventoryGroupOf(Lnet/minecraft/server/MinecraftServer;Lnet/minecraft/resources/ResourceKey;)Ljava/lang/String;"))
    private String directAuth$realGroupAtJoin(MinecraftServer server, ResourceKey<Level> dimension, Operation<String> original,
                                              EntityJoinLevelEvent event) {
        return original.call(server, directAuth$real(event.getEntity(), dimension));
    }

    private static ResourceKey<Level> directAuth$real(Entity player, ResourceKey<Level> dimension) {
        return HiddenPositions.realDimension(player.getUUID(), dimension);
    }
}
