package com.marcp.directauth.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.auth.AuthTasks;
import com.marcp.directauth.auth.AutoLogin;
import com.marcp.directauth.auth.LoginManager;
import com.marcp.directauth.auth.MojangVerifiedConnection;
import com.marcp.directauth.data.AccessLists;
import com.marcp.directauth.data.UserData;
import com.mojang.authlib.GameProfile;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ClientboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

@Mixin(ServerLoginPacketListenerImpl.class)
public abstract class MixinServerLoginPacketListenerImpl {

    @Shadow @Final private MinecraftServer server;
    @Shadow @Final public Connection connection;
    @Shadow private byte[] challenge;
    @Shadow private ServerLoginPacketListenerImpl.State state;
    @Shadow private String requestedUsername;

    // Bandera para evitar bucles infinitos (se escribe en el hilo del servidor y se lee en el de red)
    @Unique
    private volatile boolean directAuth$isDataPreloaded = false;

    @Inject(method = "handleHello", at = @At("HEAD"), cancellable = true)
    public void onHandleHello(ServerboundHelloPacket packet, CallbackInfo ci) {
        // Si el servidor es premium nativo, ignoramos
        if (this.server.usesAuthentication()) return;

        String username = packet.name();

        // Safety check por si la DB no cargó
        if (DirectAuth.getDatabase() == null || DirectAuth.getLoginManager() == null) return;

        // --- FASE 1: Si no hemos cargado los datos, PAUSAMOS el login ---
        if (!this.directAuth$isDataPreloaded) {
            // 1. Cancelamos el procesamiento normal (El jugador se queda "esperando")
            ci.cancel();

            // 2. Iniciamos la búsqueda asíncrona (Hilo de la DB)
            String offlineUUID = UUIDUtil.createOfflinePlayerUUID(username).toString();
            DirectAuth.getDatabase().getLoginAsync(username, offlineUUID).whenCompleteAsync((login, error) -> {
                if (error != null) {
                    DirectAuth.LOGGER.error("DirectAuth: Could not load account data for {}", username, error);
                    this.disconnect(Component.literal(DirectAuth.getConfig().getLang().errInternal));
                    return;
                }

                // El jugador que cargaría es de otra cuenta: fuera aquí, antes de que vanilla eche
                // a quien esté jugando con él. Al dueño de una partida local vanilla le da su propio
                // perfil, no el offline de su nombre.
                GameProfile owner = this.server.getSingleplayerProfile();
                if (login.playedBy() != null && !(owner != null && username.equalsIgnoreCase(owner.getName()))) {
                    DirectAuth.LOGGER.warn("DirectAuth: Rejected login of {}: its player {} now belongs to the account {}", username, offlineUUID, login.playedBy());
                    this.disconnect(Component.literal(DirectAuth.getConfig().getLang().errCharacterTaken));
                    return;
                }

                // 3. Guardamos en caché (incluido el marcador de "no existe")
                DirectAuth.getLoginManager().addPreLoadedData(username, login.user());

                // 4. Marcamos que ya tenemos los datos
                this.directAuth$isDataPreloaded = true;

                // 5. REINICIAMOS el proceso: Llamamos a handleHello de nuevo.
                // Como ahora la bandera es true, pasará a la FASE 2.
                // Las validaciones de vanilla (nombre inválido, paquete duplicado) lanzan aquí
                // dentro del future; sin este catch la excepción se perdería y la conexión
                // se quedaría colgada hasta el timeout de login.
                try {
                    this.handleHello(packet);
                } catch (RuntimeException e) {
                    DirectAuth.LOGGER.warn("DirectAuth: Rejected login of {}: {}", username, e.getMessage());
                    this.disconnect(Component.literal(DirectAuth.getConfig().getLang().errInternal));
                }

            }, AuthTasks.onServerThread(this.server)); // <- IMPORTANTE: Ejecutar el callback en el hilo del servidor

            return; // Salimos y esperamos al futuro
        }

        // --- FASE 2: Ya tenemos datos (Ejecución Síncrona pero Rápida) ---
        // Leemos de la caché SIN quitarlos: ConnectionHandler los consumirá al entrar al mundo.
        // Un usuario no registrado se queda como marcador en la caché, así que nunca hace falta
        // volver a leer la DB en el hilo del servidor.
        UserData data = DirectAuth.getLoginManager().peekPreLoadedData(username);

        // Lógica de Premium (Handshake de encriptación)
        if (data != null && data.isPremium() && data.getOnlineUUID() != null) {
            try {
                this.requestedUsername = username;
                this.state = ServerLoginPacketListenerImpl.State.KEY;

                this.connection.send(new ClientboundHelloPacket(
                    "", // Server ID vacío usualmente
                    this.server.getKeyPair().getPublic().getEncoded(),
                    this.challenge,
                    true
                ));

                ci.cancel(); // Cancelamos para que Vanilla no intente hacer su propia lógica offline

            } catch (Exception e) {
                DirectAuth.LOGGER.error("DirectAuth: Premium handshake error: {}", e.getMessage());
            }
        }
    }

    /**
     * Perfil con el que entra el jugador, offline o confirmado por Mojang. Se llama en el hilo del
     * servidor (offline) o en el de autenticación (premium).
     * <p>
     * Una cuenta conserva su UUID al cambiar de modo ({@link UserData#getAccountUUID()}): pasar al
     * Modo Online solo cambia cómo se identifica el jugador. Así no hay que mover ficheros, que las
     * mods con los datos en memoria sobrescribirían (y que no tratarían a una UUID nueva como un
     * jugador nuevo: kits de inicio, equipos, misiones...). Se conserva la skin de Mojang.
     */
    @ModifyVariable(method = "startClientVerification", at = @At("HEAD"), argsOnly = true)
    private GameProfile directAuth$accountProfile(GameProfile profile) {
        // Mojang lo confirmó: viene de handleKey y no es el perfil offline que el singleplayer
        // usa si la verificación falla. ConnectionHandler solo da por buena una cuenta premium así.
        boolean fromMojang = this.state == ServerLoginPacketListenerImpl.State.AUTHENTICATING
            && !profile.getId().equals(UUIDUtil.createOfflinePlayerUUID(profile.getName()));
        if (fromMojang) {
            ((MojangVerifiedConnection) this.connection).directAuth$setMojangUUID(profile.getId());
        }

        if (this.server.usesAuthentication() || profile == this.server.getSingleplayerProfile()
                || DirectAuth.getLoginManager() == null || this.requestedUsername == null) {
            return profile;
        }
        UserData data = DirectAuth.getLoginManager().peekPreLoadedData(this.requestedUsername);
        // Premium: Mojang lo confirma abajo, así que puede entrar ya con la UUID que eligió en /online
        String joinUUID = data == null ? null : data.getJoinUUID();
        if (joinUUID == null) return profile;
        if (data.isPremium()
                ? !fromMojang || !profile.getId().toString().equalsIgnoreCase(data.getOnlineUUID())
                : this.state != ServerLoginPacketListenerImpl.State.HELLO) {
            return profile; // No es su dueño: ConnectionHandler lo expulsa
        }

        UUID accountUUID;
        try {
            accountUUID = UUID.fromString(joinUUID);
        } catch (IllegalArgumentException e) {
            // Solo si se editó la DB a mano. ConnectionHandler no lo deja entrar con otra UUID.
            DirectAuth.LOGGER.error("DirectAuth: Invalid UUID '{}' for account {}", joinUUID, data.getUsername());
            return profile;
        }
        if (accountUUID.equals(profile.getId())) return profile;
        GameProfile accountProfile = new GameProfile(accountUUID, profile.getName());
        accountProfile.getProperties().putAll(profile.getProperties()); // Skin
        return accountProfile;
    }

    /**
     * Cuenta del Modo Online, pero Mojang ha confirmado a otra persona (alguien que ahora usa ese
     * nombre): entraría con su propia UUID de Mojang, que puede ser el jugador de otra cuenta.
     * ConnectionHandler lo echaría ya dentro del mundo; aquí, antes de que vanilla eche a nadie.
     */
    @Inject(method = "verifyLoginAndFinishConnectionSetup", at = @At("HEAD"), cancellable = true)
    private void directAuth$rejectOtherMojangAccount(GameProfile profile, CallbackInfo ci) {
        if (this.server.usesAuthentication() || DirectAuth.getLoginManager() == null || this.requestedUsername == null) return;
        if (AutoLogin.isLocalOwner(this.server, profile, this.connection)) return;
        UserData data = DirectAuth.getLoginManager().peekPreLoadedData(this.requestedUsername);
        if (data == null || !data.isPremium() || AutoLogin.mojangConfirmed(data, AutoLogin.mojangUUID(this.connection))) return;
        this.disconnect(Component.literal(DirectAuth.getConfig().getLang().msgPremiumError));
        ci.cancel();
    }

    /**
     * Primera entrada con el jugador elegido en /online: la lista blanca, los operadores y los
     * baneos van por UUID, y vanilla los comprueba aquí mismo, antes de que ConnectionHandler le dé
     * a la cuenta la UUID elegida. Solo si Mojang acaba de confirmar en ESTA conexión al dueño de la
     * cuenta de Minecraft: hasta entonces la elección no cambia ninguna lista. Hilo del servidor.
     */
    @Inject(method = "verifyLoginAndFinishConnectionSetup", at = @At("HEAD"))
    private void directAuth$copyAccessToChosenPlayer(GameProfile profile, CallbackInfo ci) {
        if (this.server.usesAuthentication() || DirectAuth.getLoginManager() == null || this.requestedUsername == null) return;
        UserData data = DirectAuth.getLoginManager().peekPreLoadedData(this.requestedUsername);
        if (data == null || !data.isPremium() || data.getPendingPlayerUUID() == null) return;
        if (!AutoLogin.mojangConfirmed(data, AutoLogin.mojangUUID(this.connection))) return;
        if (!data.getPendingPlayerUUID().equalsIgnoreCase(profile.getId().toString())) return;
        AccessLists.copyToChosenPlayer(this.server, data, profile);
    }

    /**
     * Apunta desde qué IP llega quien va a echar al jugador conectado con su misma UUID: al salir
     * ese jugador, LoginManager.pauseSession decide si le deja sesión de gracia.
     */
    @WrapOperation(method = "verifyLoginAndFinishConnectionSetup", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/players/PlayerList;disconnectAllPlayersWithProfile(Lcom/mojang/authlib/GameProfile;)Z"))
    private boolean directAuth$recordDuplicateLogin(PlayerList playerList, GameProfile profile, Operation<Boolean> original) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        if (loginManager == null) return original.call(playerList, profile);
        // Antes de echarlo: puede salir dentro de la propia llamada
        loginManager.duplicateLoginStarted(profile.getId(), AutoLogin.ipAddress(this.connection));
        boolean kicked = original.call(playerList, profile);
        if (!kicked) loginManager.duplicateLoginCancelled(profile.getId());
        return kicked;
    }

    // Shadow del método handleHello para poder llamarlo recursivamente
    @Shadow
    public abstract void handleHello(ServerboundHelloPacket p_10047_);

    @Shadow
    public abstract void disconnect(Component reason);
}
