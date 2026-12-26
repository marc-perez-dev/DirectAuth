package com.marcp.directauth.mixin;

import com.marcp.directauth.auth.MojangVerifiedConnection;
import com.marcp.directauth.commands.TwoFactorCommand;
import com.marcp.directauth.events.PlayerRestrictionHandler;
import com.marcp.directauth.network.JailPackets;
import com.marcp.directauth.network.JailTraffic;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundChatPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

/**
 * Descarta los paquetes vanilla que un jugador sin autenticar no debe poder enviar (ver
 * JailPackets). Algunos comprueban los permisos por su cuenta (bloques de comandos, dificultad...),
 * y quien entra con el nombre de un op los tiene aunque no haya hecho /login. Tampoco deja pasar a
 * vanilla handleChat (ni a las mods que lo enganchan) el código de la verificación en dos pasos
 * que escribe en el chat quien ya juega mientras la configura (JailPackets.takeSetupCode).
 * genericsFtw es el punto por el que pasa cada paquete recibido, en el hilo de red.
 * Aquí se aplazan también las pantallas de otras mods (ver JailTraffic): PacketDistributor de Forge
 * envía directamente por la conexión, sin pasar por ServerGamePacketListenerImpl.send.
 * También guarda qué UUID de Mojang verificó el login de la conexión (MojangVerifiedConnection).
 */
@Mixin(Connection.class)
public abstract class MixinConnection implements MojangVerifiedConnection {

    @Shadow
    private PacketListener packetListener;

    // Se escribe en el hilo de autenticación del login y se lee en el del servidor
    @Unique
    private volatile UUID directAuth$mojangUUID;

    @Override
    public UUID directAuth$getMojangUUID() {
        return this.directAuth$mojangUUID;
    }

    @Override
    public void directAuth$setMojangUUID(UUID uuid) {
        this.directAuth$mojangUUID = uuid;
    }

    @Inject(method = "genericsFtw", at = @At("HEAD"), cancellable = true)
    private static void directAuth$dropPacketWhileUnauthenticated(Packet<?> packet, PacketListener listener, CallbackInfo ci) {
        if (!(listener instanceof ServerGamePacketListenerImpl game)) return;
        if (PlayerRestrictionHandler.isRestricted(game.player)) {
            if (packet instanceof ServerboundChatPacket chat) {
                JailPackets.dropChat(game, chat);
                ci.cancel();
            } else if (!JailPackets.allowed(packet)) {
                ci.cancel();
            }
        } else if (packet instanceof ServerboundChatPacket chat && TwoFactorCommand.isSetupCode(game.player, chat.message())) {
            // El código de /2fa escrito en el chat por quien ya juega: tampoco lo ve nadie
            JailPackets.takeSetupCode(game, chat);
            ci.cancel();
        }
    }

    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketSendListener;)V",
        at = @At("HEAD"), cancellable = true)
    private void directAuth$deferScreenPayloadWhileUnauthenticated(Packet<?> packet, PacketSendListener listener, CallbackInfo ci) {
        if (this.packetListener instanceof ServerGamePacketListenerImpl game && JailTraffic.deferToClient(game, packet, listener)) {
            ci.cancel();
        }
    }
}
