package com.marcp.directauth.auth;

import com.google.common.net.InetAddresses;
import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.commands.TwoFactorCommand;
import com.marcp.directauth.data.UserData;
import com.mojang.authlib.GameProfile;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Las entradas que terminan sin que el jugador escriba nada: el dueño de una partida local, una
 * sesión de gracia y Mojang (Modo Online). ConnectionHandler las aplica al entrar el jugador al
 * mundo; HiddenPositions pregunta lo mismo antes, al cargar el jugador, para no esconder en el
 * spawn a quien no se va a quedar en la jaula. Las dos decisiones salen de aquí para que no se
 * separen.
 */
public final class AutoLogin {
    private AutoLogin() {}

    /** Lo que da {@link ServerPlayer#getIpAddress()} si la conexión no tiene una dirección de red. */
    public static final String UNKNOWN_IP = "<unknown>";

    /** Cómo termina la entrada de una cuenta registrada si nadie escribe nada. */
    public enum Kind {
        /** Se queda en la jaula hasta /login (o /register si no hay cuenta). */
        NONE,
        /** Recupera su sesión de gracia: ni contraseña ni código. */
        SESSION,
        /** Mojang confirmó su cuenta del Modo Online y no le hace falta código. */
        MOJANG,
        /** Mojang confirmó su cuenta, pero tiene verificación en dos pasos: falta el código. */
        MOJANG_NEEDS_CODE
    }

    /**
     * El dueño de una partida local (un jugador, o un mundo abierto a LAN), que nunca pasa por la
     * jaula. Vanilla da el perfil del dueño a cualquier conexión con su nombre, también a un
     * invitado de la LAN, así que el nombre no basta: el dueño es el que entra por la conexión en
     * memoria del propio cliente.
     * En Fabric la mod solo se carga en servidores dedicados ("environment": "server"), donde no
     * hay dueño local: siempre es false. Se mantiene para que el código siga igual que en main.
     */
    public static boolean isLocalOwner(MinecraftServer server, GameProfile profile, Connection connection) {
        return server.isSingleplayerOwner(profile) && connection.isMemoryConnection();
    }

    public static boolean isLocalOwner(ServerPlayer player) {
        return isLocalOwner(player.getServer(), player.getGameProfile(), player.connection.connection);
    }

    /** La IP de la conexión, igual que {@link ServerPlayer#getIpAddress()} (que necesita su conexión de juego). */
    public static String ipAddress(Connection connection) {
        return connection.getRemoteAddress() instanceof InetSocketAddress address
            ? InetAddresses.toAddrString(address.getAddress())
            : UNKNOWN_IP;
    }

    /** La UUID de Mojang que confirmó el login de esta conexión, o null (ver MojangVerifiedConnection). */
    public static UUID mojangUUID(Connection connection) {
        return ((MojangVerifiedConnection) connection).directAuth$getMojangUUID();
    }

    /** Mojang confirmó la cuenta de Minecraft de esta cuenta del Modo Online. */
    public static boolean mojangConfirmed(UserData user, UUID mojangUUID) {
        return mojangUUID != null && mojangUUID.toString().equalsIgnoreCase(user.getOnlineUUID());
    }

    /**
     * true si el login no le dio la UUID con la que juega la cuenta (MixinServerLoginPacketListenerImpl):
     * sus datos se descartaron a mitad del login, o la DB tiene una UUID ilegible. Las mods lo
     * tratarían como un jugador nuevo con otra UUID; ConnectionHandler lo echa.
     */
    public static boolean wrongUUID(MinecraftServer server, GameProfile profile, Connection connection, UserData user) {
        // Una cuenta premium ya está confirmada por Mojang aquí: entra con la UUID pendiente si la hay
        String accountUUID = user != null ? user.getJoinUUID() : null;
        return accountUUID != null && !accountUUID.equalsIgnoreCase(profile.getId().toString())
            && !server.usesAuthentication() && !isLocalOwner(server, profile, connection);
    }

    /**
     * Cómo termina la entrada de esta cuenta sin que el jugador escriba nada. Una cuenta del Modo
     * Online que Mojang no ha confirmado da NONE (ConnectionHandler la echa antes de preguntar).
     * @param graceSession comprueba la sesión de gracia; solo se llama si la cuenta puede usarla
     *                     (ConnectionHandler la gasta, HiddenPositions solo mira).
     */
    public static Kind of(UserData user, UUID mojangUUID, String ip, BooleanSupplier graceSession) {
        if (user == null) return Kind.NONE;
        boolean premium = user.isPremium();
        boolean hasTwoFactor = user.hasTwoFactor();
        if (premium && !mojangConfirmed(user, mojangUUID)) return Kind.NONE;
        // Sesión de gracia: ni contraseña ni código. Una cuenta premium sin código no la necesita:
        // entra por Mojang como siempre.
        if ((!premium || hasTwoFactor) && graceSession.getAsBoolean()) return Kind.SESSION;
        if (premium) {
            // Con verificación en dos pasos le falta el código (un token de sesión robado también
            // pasa por Mojang), salvo desde una IP de confianza
            boolean trusted = DirectAuth.getConfig().twoFactorTrustIpDays > 0
                && user.isTrustedIp(ip, System.currentTimeMillis());
            return hasTwoFactor && !trusted ? Kind.MOJANG_NEEDS_CODE : Kind.MOJANG;
        }
        return Kind.NONE;
    }

    /**
     * Al cargar el jugador (PlayerList.placeNewPlayer, antes de que vanilla le envíe nada): true si
     * va a entrar sin pasar por la jaula, por una sesión de gracia o por Mojang, y sin una
     * verificación en dos pasos obligatoria por activar. Sin datos pre-cargados no se sabe: false.
     * No mira al dueño de una partida local (HiddenPositions lo descarta antes). No cambia nada.
     */
    public static boolean skipsJail(ServerPlayer player, Connection connection) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        if (loginManager == null || DirectAuth.getConfig() == null) return false;
        GameProfile profile = player.getGameProfile();
        String name = profile.getName();
        UserData user = loginManager.peekPreLoadedData(name); // null también si no está registrado
        if (user == null) return false;
        MinecraftServer server = player.getServer();
        UUID mojangUUID = mojangUUID(connection);
        if (user.isPremium() && !mojangConfirmed(user, mojangUUID)) return false;
        if (wrongUUID(server, profile, connection, user)) return false;
        String ip = ipAddress(connection);
        Kind kind = of(user, mojangUUID, ip, () -> loginManager.canRestoreSession(player.getUUID(), ip, name));
        return (kind == Kind.SESSION || kind == Kind.MOJANG)
            && !TwoFactorCommand.mustSetUp(server, profile, connection, user.hasTwoFactor());
    }
}
