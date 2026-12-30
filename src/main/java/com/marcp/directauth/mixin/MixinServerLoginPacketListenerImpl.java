package com.marcp.directauth.mixin;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.auth.AuthTasks;
import com.marcp.directauth.auth.AutoLogin;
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
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

@Mixin(ServerLoginPacketListenerImpl.class)
public abstract class MixinServerLoginPacketListenerImpl {

    @Shadow @Final private MinecraftServer server;
    @Shadow @Final public Connection connection;
    @Shadow private byte[] challenge;
    @Shadow private ServerLoginPacketListenerImpl.State state;
    @Shadow public GameProfile gameProfile;

    // Bandera para evitar bucles infinitos (se escribe en el hilo del servidor y se lee en el de red)
    @Unique
    private volatile boolean directAuth$isDataPreloaded = false;

    // Hemos pedido a Mojang que verifique la sesión (cuenta premium)
    @Unique
    private boolean directAuth$premiumHandshake = false;

    // La cuenta leída en la fase 2 (null = no registrada). handleAcceptedLogin llega varios ticks
    // después, tras la negociación de Forge, y para entonces la caché puede haberla perdido (la
    // vacía la desconexión de otra conexión con el mismo nombre)
    @Unique
    private UserData directAuth$account;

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
        this.directAuth$account = data;

        // Lógica de Premium (Handshake de encriptación)
        if (data != null && data.isPremium() && data.getOnlineUUID() != null) {
            try {
                // Lo mismo que hace vanilla en handleHello con online-mode=true: handleKey lee
                // el nombre de este perfil para verificar la sesión con Mojang
                this.gameProfile = new GameProfile(null, username);
                this.state = ServerLoginPacketListenerImpl.State.KEY;
                this.directAuth$premiumHandshake = true;

                this.connection.send(new ClientboundHelloPacket(
                    "", // Server ID vacío usualmente
                    this.server.getKeyPair().getPublic().getEncoded(),
                    this.challenge
                ));

                ci.cancel(); // Cancelamos para que Vanilla no intente hacer su propia lógica offline

            } catch (Exception e) {
                DirectAuth.LOGGER.error("DirectAuth: Premium handshake error: {}", e.getMessage());
            }
        }
    }

    /**
     * Perfil con el que entra el jugador, offline o confirmado por Mojang, justo antes de que
     * vanilla complete el offline (createFakeProfile) y lo use para entrar al mundo. Hilo del
     * servidor, después de la negociación de Forge.
     * <p>
     * Una cuenta conserva su UUID al cambiar de modo ({@link UserData#getAccountUUID()}): pasar al
     * Modo Online solo cambia cómo se identifica el jugador. Así no hay que mover ficheros, que las
     * mods con los datos en memoria sobrescribirían (y que no tratarían a una UUID nueva como un
     * jugador nuevo: kits de inicio, equipos, misiones...). Se conserva la skin de Mojang.
     */
    @Inject(method = "handleAcceptedLogin", at = @At("HEAD"))
    private void directAuth$accountProfile(CallbackInfo ci) {
        GameProfile profile = this.gameProfile;
        if (profile == null || profile == this.server.getSingleplayerProfile()) return;

        // Mojang lo confirmó: hubo handshake de cifrado (el de DirectAuth para una cuenta premium, o
        // el de vanilla en un servidor online o abierto a LAN) y el hilo de autenticación dejó un
        // perfil completo (el singleplayer, si la verificación falla, deja el perfil sin UUID).
        // ConnectionHandler solo da por buena una cuenta premium así.
        boolean handshake = this.directAuth$premiumHandshake
            || this.server.usesAuthentication() && !this.connection.isMemoryConnection();
        boolean fromMojang = handshake && profile.getId() != null
            && !profile.getId().equals(UUIDUtil.createOfflinePlayerUUID(profile.getName()));
        if (fromMojang) {
            ((MojangVerifiedConnection) this.connection).directAuth$setMojangUUID(profile.getId());
        }

        if (this.server.usesAuthentication()) return;
        UserData data = this.directAuth$account;
        // Premium: Mojang lo confirma abajo, así que puede entrar ya con la UUID que eligió en /online
        String joinUUID = data == null ? null : data.getJoinUUID();
        if (joinUUID == null) return;
        if (data.isPremium()
                ? !fromMojang || !profile.getId().toString().equalsIgnoreCase(data.getOnlineUUID())
                : this.directAuth$premiumHandshake || profile.getId() != null) {
            return; // No es su dueño: ConnectionHandler lo expulsa
        }

        UUID accountUUID;
        try {
            accountUUID = UUID.fromString(joinUUID);
        } catch (IllegalArgumentException e) {
            // Solo si se editó la DB a mano. ConnectionHandler no lo deja entrar con otra UUID.
            DirectAuth.LOGGER.error("DirectAuth: Invalid UUID '{}' for account {}", joinUUID, data.getUsername());
            return;
        }
        if (accountUUID.equals(profile.getId())) return;
        GameProfile accountProfile = new GameProfile(accountUUID, profile.getName());
        accountProfile.getProperties().putAll(profile.getProperties()); // Skin
        this.gameProfile = accountProfile; // Completo: vanilla ya no crea el perfil offline
    }

    /**
     * Justo antes de que vanilla compruebe los baneos y la lista blanca, ya con el perfil definitivo
     * (directAuth$accountProfile y, si es offline, createFakeProfile). Hilo del servidor.
     * <p>
     * Cuenta del Modo Online, pero Mojang ha confirmado a otra persona (alguien que ahora usa ese
     * nombre): entraría con su propia UUID de Mojang, que puede ser el jugador de otra cuenta.
     * ConnectionHandler lo echaría ya dentro del mundo; aquí, antes de que vanilla eche a nadie.
     * <p>
     * Primera entrada con el jugador elegido en /online: la lista blanca, los operadores y los
     * baneos van por UUID, y vanilla los comprueba a continuación, antes de que ConnectionHandler le
     * dé a la cuenta la UUID elegida. Solo si Mojang acaba de confirmar en ESTA conexión al dueño de
     * la cuenta de Minecraft: hasta entonces la elección no cambia ninguna lista.
     */
    @Inject(method = "handleAcceptedLogin", cancellable = true, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/players/PlayerList;canPlayerLogin(Ljava/net/SocketAddress;Lcom/mojang/authlib/GameProfile;)Lnet/minecraft/network/chat/Component;"))
    private void directAuth$beforeAccessLists(CallbackInfo ci) {
        UserData data = this.directAuth$account;
        if (this.server.usesAuthentication() || data == null || !data.isPremium()) return;
        if (AutoLogin.isLocalOwner(this.server, this.gameProfile, this.connection)) return;
        if (!AutoLogin.mojangConfirmed(data, AutoLogin.mojangUUID(this.connection))) {
            this.disconnect(Component.literal(DirectAuth.getConfig().getLang().msgPremiumError));
            ci.cancel();
            return;
        }
        // Si la cuenta cambió durante el login (ya no está en la caché), la elección puede no valer
        if (DirectAuth.getLoginManager() == null || DirectAuth.getLoginManager().peekPreLoadedData(data.getUsername()) == null) return;
        if (data.getPendingPlayerUUID() != null && data.getPendingPlayerUUID().equalsIgnoreCase(this.gameProfile.getId().toString())) {
            AccessLists.copyToChosenPlayer(this.server, data, this.gameProfile);
        }
    }

    /**
     * Apunta desde qué IP llega quien va a echar al jugador conectado con su misma UUID (en 1.20.1
     * lo hace getPlayerForLogin): al salir ese jugador, LoginManager.pauseSession decide si le deja
     * sesión de gracia. Antes de echarlo: puede salir dentro de la propia llamada.
     */
    @Inject(method = "handleAcceptedLogin", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/players/PlayerList;getPlayerForLogin(Lcom/mojang/authlib/GameProfile;)Lnet/minecraft/server/level/ServerPlayer;"))
    private void directAuth$recordDuplicateLogin(CallbackInfo ci) {
        UUID uuid = this.gameProfile.getId();
        if (DirectAuth.getLoginManager() != null && this.server.getPlayerList().getPlayer(uuid) != null) {
            DirectAuth.getLoginManager().duplicateLoginStarted(uuid, AutoLogin.ipAddress(this.connection));
        }
    }

    // Shadow del método handleHello para poder llamarlo recursivamente
    @Shadow
    public abstract void handleHello(ServerboundHelloPacket p_10047_);

    @Shadow
    public abstract void disconnect(Component reason);
}
