package com.marcp.directauth.mixin;

import com.marcp.directauth.events.PlayerRestrictionHandler;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla enseña a todos los operadores conectados lo que hacen los demás ("[Admin: Teleported X
 * to ...]", CommandSourceStack.broadcastToAdmins): no a quien ha entrado con el nombre de un
 * operador y aún no se ha identificado.
 * <p>
 * Se reconoce por su traducción, chat.type.admin, que vanilla solo usa para esto. Quitarlo de
 * broadcastToAdmins necesitaría, sin MixinExtras, un @Redirect, que choca con el de cualquier otra
 * mod en la misma llamada.
 */
@Mixin(ServerPlayer.class)
public abstract class MixinServerPlayerAdminFeedback {

    @Inject(method = "sendSystemMessage(Lnet/minecraft/network/chat/Component;)V", at = @At("HEAD"), cancellable = true)
    private void directAuth$notToJailedOperators(Component message, CallbackInfo ci) {
        if (message.getContents() instanceof TranslatableContents contents && "chat.type.admin".equals(contents.getKey())
                && PlayerRestrictionHandler.isRestricted(this)) {
            ci.cancel();
        }
    }
}
