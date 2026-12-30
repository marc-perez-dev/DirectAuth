package com.marcp.directauth.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.marcp.directauth.events.ConnectionHandler;
import com.marcp.directauth.events.HiddenPositions;
import com.marcp.directauth.events.JailedVehicles;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * Entrada y salida de jugadores, en los mismos puntos que PlayerLoggedInEvent y
 * PlayerLoggedOutEvent de NeoForge: al final de placeNewPlayer (el jugador ya está en el mundo y
 * en la lista de jugadores) y al principio de remove. ServerPlayConnectionEvents.JOIN de Fabric
 * API se dispara antes, a mitad de placeNewPlayer.
 * Además, lo que un jugador sin autenticar no debe recibir al entrar: el vehículo en el que salió
 * (JailedVehicles) y su posición real (HiddenPositions). MixinExtras (WrapOperation, WrapMethod)
 * viene con Fabric Loader.
 */
@Mixin(PlayerList.class)
public abstract class MixinPlayerList {

    /** load solo lo llama placeNewPlayer, antes de que vuelva a montar al jugador en su vehículo. */
    @Inject(method = "load", at = @At("RETURN"))
    private void directAuth$stashVehicle(ServerPlayer player, CallbackInfoReturnable<Optional<CompoundTag>> cir) {
        cir.getReturnValue().ifPresent(tag -> JailedVehicles.take(player, tag));
    }

    /**
     * Recién cargado, antes de que placeNewPlayer lea la dimensión del fichero y le envíe el paquete
     * de login, su posición y las entidades de alrededor. Aquí se conoce su conexión (Mojang, IP,
     * dueño local), que el jugador aún no tiene.
     */
    @WrapOperation(method = "placeNewPlayer", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/players/PlayerList;load(Lnet/minecraft/server/level/ServerPlayer;)Ljava/util/Optional;"))
    private Optional<CompoundTag> directAuth$hidePosition(PlayerList playerList, ServerPlayer player,
                                                          Operation<Optional<CompoundTag>> original,
                                                          @Local(argsOnly = true) Connection connection) {
        Optional<CompoundTag> tag = original.call(playerList, player);
        HiddenPositions.onLookup(player, tag.isPresent());
        tag.ifPresent(playerTag -> HiddenPositions.onLoad(player, connection, playerTag));
        return tag;
    }

    /** Solo los guardados en disco llevan la posición real de un jugador escondido. */
    @WrapMethod(method = "save")
    private void directAuth$saveToDisk(ServerPlayer player, Operation<Void> original) {
        HiddenPositions.savingToDisk(() -> original.call(player));
    }

    @Inject(method = "placeNewPlayer", at = @At("TAIL"))
    private void directAuth$onPlayerLoggedIn(Connection connection, ServerPlayer player, CommonListenerCookie cookie, CallbackInfo ci) {
        ConnectionHandler.onPlayerLogin(player);
    }

    @Inject(method = "remove", at = @At("HEAD"))
    private void directAuth$onPlayerLoggedOut(ServerPlayer player, CallbackInfo ci) {
        ConnectionHandler.onPlayerLogout(player);
    }

    /** remove ya lo ha guardado, con el vehículo apartado y la posición real. */
    @Inject(method = "remove", at = @At("TAIL"))
    private void directAuth$forgetJailedState(ServerPlayer player, CallbackInfo ci) {
        JailedVehicles.forget(player);
        HiddenPositions.onRemoved(player);
    }
}
