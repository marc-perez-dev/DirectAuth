package com.marcp.directauth.mixin;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.auth.LoginManager;
import com.marcp.directauth.events.PlayerRestrictionHandler;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Chat de jugadores (el general, /msg, /teammsg, /say, /me): vanilla solo lo entrega si
 * acceptsChatMessages() (el cliente tiene el chat visible). Aquí además no se entrega:
 * - a un jugador en la jaula: quien entra con el nombre de una cuenta sin su contraseña no lee el
 *   chat del servidor ni los mensajes privados que le envían a esa cuenta;
 * - a quien tiene en pantalla el QR de /2fa: las líneas del chat tapan la parte de abajo del mapa.
 * Es lo mismo que hace vanilla con un cliente con el chat oculto, así que la cadena de mensajes
 * firmados no se rompe. Los mensajes del sistema (entradas, /tellraw, mods) siguen llegando.
 */
@Mixin(ServerPlayer.class)
public abstract class MixinServerPlayerChat {

    @Inject(method = "acceptsChatMessages", at = @At("HEAD"), cancellable = true)
    private void directAuth$noPlayerChatInJailOrOnQr(CallbackInfoReturnable<Boolean> cir) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        LoginManager loginManager = DirectAuth.getLoginManager();
        if (PlayerRestrictionHandler.isRestricted(self) || (loginManager != null && loginManager.isViewingQr(self))) {
            cir.setReturnValue(false);
        }
    }
}
