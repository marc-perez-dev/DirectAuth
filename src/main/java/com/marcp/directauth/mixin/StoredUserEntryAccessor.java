package com.marcp.directauth.mixin;

import net.minecraft.server.players.StoredUserEntry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** De quién es una entrada de la lista blanca, los operadores o los baneos (GameProfile, con el nombre). Ver AccessLists. */
@Mixin(StoredUserEntry.class)
public interface StoredUserEntryAccessor {
    @Invoker("getUser")
    Object callGetUser();
}
