package com.marcp.directauth.mixin;

import com.marcp.directauth.events.HiddenPositions;
import com.marcp.directauth.events.JailedVehicles;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lo que un jugador sin autenticar no debe recibir al entrar: el vehículo en el que salió
 * (JailedVehicles) y su posición real (HiddenPositions).
 * <p>
 * Forge 1.20.1 no incluye MixinExtras: en vez de envolver la llamada a load dentro de
 * placeNewPlayer (@WrapOperation, con su conexión como argumento) y el método save (@WrapMethod),
 * se guarda la conexión al principio de placeNewPlayer para usarla al final de load, y el guardado
 * en disco se marca justo antes y justo después de la llamada a playerIo.save dentro de save.
 */
@Mixin(PlayerList.class)
public abstract class MixinPlayerList {

    // Jugador que placeNewPlayer está colocando y su conexión (hilo del servidor), hasta su load
    @Unique
    private ServerPlayer directAuth$placingPlayer;
    @Unique
    private Connection directAuth$placingConnection;

    /** El jugador aún no tiene su conexión de juego: la de placeNewPlayer es la que usa load. */
    @Inject(method = "placeNewPlayer", at = @At("HEAD"))
    private void directAuth$rememberConnection(Connection connection, ServerPlayer player, CallbackInfo ci) {
        this.directAuth$placingPlayer = player;
        this.directAuth$placingConnection = connection;
    }

    /**
     * load solo lo llama placeNewPlayer, recién cargado el fichero (en 1.20.1 devuelve el
     * CompoundTag, null si no hay), antes de que lea la dimensión del fichero y le envíe el paquete
     * de login, su posición y las entidades de alrededor, y antes de que vuelva a montar al jugador
     * en su vehículo. Aquí se conoce su conexión (Mojang, IP, dueño local), que el jugador aún no tiene.
     */
    @Inject(method = "load", at = @At("RETURN"))
    private void directAuth$onLoad(ServerPlayer player, CallbackInfoReturnable<CompoundTag> cir) {
        CompoundTag playerTag = cir.getReturnValue();
        JailedVehicles.take(player, playerTag);
        Connection connection = player == this.directAuth$placingPlayer ? this.directAuth$placingConnection : null;
        this.directAuth$placingPlayer = null;
        this.directAuth$placingConnection = null;
        if (connection == null) return;
        HiddenPositions.onLookup(player, playerTag != null);
        if (playerTag != null) HiddenPositions.onLoad(player, connection, playerTag);
    }

    /**
     * Solo los guardados en disco llevan la posición real de un jugador escondido. Se marca solo la
     * llamada a playerIo.save dentro de save, el único paso que serializa al jugador:
     * PlayerDataStorage.save captura cualquier Exception, así que el final siempre se ejecuta. El
     * resto de save sí puede lanzar (en PlayerAdvancements.save, Gson convierte la IOException de la
     * escritura en una JsonIOException que nadie captura), y sin try/finally una marca abierta desde
     * HEAD se quedaría puesta para siempre en el hilo del servidor.
     */
    @Inject(method = "save", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/storage/PlayerDataStorage;save(Lnet/minecraft/world/entity/player/Player;)V"))
    private void directAuth$beginDiskSave(ServerPlayer player, CallbackInfo ci) {
        HiddenPositions.beginDiskSave();
    }

    @Inject(method = "save", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/storage/PlayerDataStorage;save(Lnet/minecraft/world/entity/player/Player;)V",
        shift = At.Shift.AFTER))
    private void directAuth$endDiskSave(ServerPlayer player, CallbackInfo ci) {
        HiddenPositions.endDiskSave();
    }

    /** remove ya lo ha guardado, con el vehículo apartado y la posición real. */
    @Inject(method = "remove", at = @At("TAIL"))
    private void directAuth$forgetJailedState(ServerPlayer player, CallbackInfo ci) {
        JailedVehicles.forget(player);
        HiddenPositions.onRemoved(player);
    }
}
