package com.marcp.directauth.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.marcp.directauth.events.PlayerRestrictionHandler;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla enseña a todos los operadores conectados lo que hacen los demás ("[Admin: Teleported X
 * to ...]"): no a quien ha entrado con el nombre de un operador y aún no se ha identificado.
 */
@Mixin(CommandSourceStack.class)
public abstract class MixinCommandSourceStack {

    @WrapOperation(method = "broadcastToAdmins", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/level/ServerPlayer;sendSystemMessage(Lnet/minecraft/network/chat/Component;)V"))
    private void directAuth$notToJailedOperators(ServerPlayer operator, Component message, Operation<Void> original) {
        if (!PlayerRestrictionHandler.isRestricted(operator)) original.call(operator, message);
    }
}
