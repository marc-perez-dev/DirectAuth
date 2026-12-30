package com.marcp.directauth.events;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.auth.AuthTasks;
import com.marcp.directauth.auth.AutoLogin;
import com.marcp.directauth.auth.ConfirmationManager;
import com.marcp.directauth.auth.LoginManager;
import com.marcp.directauth.commands.LoginCommand;
import com.marcp.directauth.commands.TwoFactorCommand;
import com.marcp.directauth.data.AccessLists;
import com.marcp.directauth.data.StoredLocation;
import com.marcp.directauth.data.UserData;
import com.marcp.directauth.network.JailTraffic;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.MinecraftServer;
import java.nio.file.Path;
import java.util.UUID;
import java.util.function.BiConsumer;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

public final class ConnectionHandler {

    private ConnectionHandler() {
    }

    /**
     * Arranque y parada del servidor. La entrada y salida de jugadores no usan
     * ServerPlayConnectionEvents: JOIN se dispara a mitad de PlayerList.placeNewPlayer, antes de
     * que el jugador esté en el mundo y en la lista de jugadores. MixinPlayerList llama a
     * onPlayerLogin al final de placeNewPlayer y a onPlayerLogout al principio de PlayerList.remove,
     * donde NeoForge dispara PlayerLoggedInEvent / PlayerLoggedOutEvent.
     * AFTER_RESPAWN de Fabric API se dispara al final de PlayerList.respawn, como PlayerRespawnEvent.
     */
    public static void register() {
        ServerLifecycleEvents.SERVER_STARTED.register(ConnectionHandler::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPED.register(ConnectionHandler::onServerStopped);
        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> onPlayerRespawn(newPlayer, alive));
    }

    private static void onServerStarted(MinecraftServer server) {
        // Estado de autenticación limpio para esta instancia de servidor
        // (en singleplayer se arrancan varios servidores en la misma JVM)
        DirectAuth.resetLoginManager();

        // Inicializar la base de datos usando la ruta del nivel principal
        Path worldRoot = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
        DirectAuth.initDatabase(worldRoot);
        // Inicializar configuración en world/serverconfig/DirectAuth-config.json
        DirectAuth.initConfig(worldRoot.resolve("serverconfig").resolve("DirectAuth-config.json"));

        // Inicializar el Scheduler del LoginManager con la configuración cargada
        DirectAuth.getLoginManager().init(DirectAuth.getConfig().sessionCleanupInterval);
    }

    /**
     * Se usa SERVER_STOPPED (no SERVER_STOPPING) porque vanilla guarda y desconecta a los jugadores
     * (PlayerList.removeAll) DESPUÉS de SERVER_STOPPING. Ojo: para los jugadores por red no llega
     * onPlayerLogout al parar (el tick de red que procesaría su desconexión, y llamaría a
     * PlayerList.remove, ya no corre).
     */
    private static void onServerStopped(MinecraftServer server) {
        DirectAuth.closeDatabase();
        DirectAuth.getLoginManager().shutdown();
        PlayerRestrictionHandler.clearAnchors();
        JailedVehicles.clear();
        HiddenPositions.clear();
        ConfirmationManager.clear();
        JailTraffic.clear();
    }

    /** Al final de PlayerList.placeNewPlayer (MixinPlayerList). */
    public static void onPlayerLogin(ServerPlayer player) {
        // Registrar tiempo de entrada
        DirectAuth.getLoginManager().recordJoin(player);
        String username = player.getGameProfile().getName();

        // El dueño de una partida local (un jugador, o un mundo abierto a LAN) nunca pasa por
        // la jaula, tenga cuenta o no. En Fabric la mod solo se carga en servidores dedicados, así
        // que no se da nunca (ver AutoLogin.isLocalOwner); se mantiene como en main.
        if (AutoLogin.isLocalOwner(player)) {
            DirectAuth.getLoginManager().getAndRemovePreLoadedData(username);
            letLocalOwnerIn(player);
            return;
        }

        // 1. Intentamos obtener datos PRE-CARGADOS (Instantáneo). Hay que mirar si estaban
        // ANTES de sacarlos: el marcador de "no existe" se devuelve como null.
        boolean preLoaded = DirectAuth.getLoginManager().isPreLoaded(username);
        UserData cachedData = DirectAuth.getLoginManager().getAndRemovePreLoadedData(username);
        boolean playedBefore = HiddenPositions.hasPlayedBefore(player);
        // Ahora, antes de que tickee: la jaula la pone a cero, y con el fallback asíncrono ya se
        // habría perdido
        float fallDistance = player.fallDistance;

        if (preLoaded) {
            processLogin(player, cachedData, playedBefore, fallDistance);
        } else {
            // 2. Si no dio tiempo a cargar (raro), hacemos el fallback asíncrono
            UUID uuid = player.getUUID();
            ServerGamePacketListenerImpl connection = player.connection;
            DirectAuth.getDatabase().getUserAsync(username).whenCompleteAsync((userData, error) -> {
                ServerPlayer current = player.getServer().getPlayerList().getPlayer(uuid);
                if (current == null || current.connection != connection) return; // Se fue mientras tanto
                if (error != null) {
                    DirectAuth.LOGGER.error("DirectAuth: Could not load account data for {}", username, error);
                    current.connection.disconnect(Component.literal(DirectAuth.getConfig().getLang().errInternal));
                    return;
                }
                processLogin(current, userData, playedBefore, fallDistance);
            }, AuthTasks.onServerThread(player.getServer()));
        }
    }

    /**
     * El dueño de una partida local entra siempre autenticado, como los otros logins automáticos.
     * Si una entrada anterior en la jaula (antes de esta versión el dueño también tenía que
     * identificarse) guardó su posición real, vuelve a ella y deja de estar guardada.
     */
    private static void letLocalOwnerIn(ServerPlayer player) {
        LoginCommand.enterGame(player);
    }

    /**
     * El login ya comprobó que este jugador no es de otra cuenta (MixinServerLoginPacketListenerImpl),
     * pero un admin pudo dárselo a otra mientras esta conexión entraba. A partir de aquí ya es un
     * jugador conectado, y /directauth uuid lo ve (UuidCommand). Solo si juega con la UUID offline de
     * su nombre: la que tiene guardada una cuenta es suya.
     */
    private static void kickIfCharacterTaken(ServerPlayer player, UserData userData) {
        MinecraftServer server = player.getServer();
        if (server.usesAuthentication() || (userData != null && userData.getJoinUUID() != null)) return;
        ServerGamePacketListenerImpl connection = player.connection;
        DirectAuth.getDatabase().getLoginAsync(player.getGameProfile().getName(), player.getStringUUID()).whenCompleteAsync((login, error) -> {
            if (error != null) {
                DirectAuth.LOGGER.error("DirectAuth: Could not check who the player of {} belongs to", player.getGameProfile().getName(), error);
            } else if (login.playedBy() != null && connection.connection.isConnected()) {
                AuthTasks.kickFromTakenCharacter(connection.player);
            }
        }, AuthTasks.onServerThread(server));
    }

    // Método auxiliar para no duplicar código
    private static void processLogin(ServerPlayer player, UserData userData, boolean playedBefore, float fallDistance) {
        MinecraftServer server = player.getServer();
        Connection connection = player.connection.connection;
        UUID mojangUUID = AutoLogin.mojangUUID(connection);

        // Caso Premium: Mojang tiene que haber confirmado ESTA cuenta en el login. La UUID del
        // jugador no lo demuestra: la cuenta juega con la que ya tenía antes del Modo Online.
        boolean premium = userData != null && userData.isPremium();
        if (premium && !AutoLogin.mojangConfirmed(userData, mojangUUID)) {
            player.connection.disconnect(Component.literal(DirectAuth.getConfig().getLang().msgPremiumError));
            return;
        }

        // El login tiene que haberle dado la UUID de la cuenta (MixinServerLoginPacketListenerImpl).
        // Si no (sus datos se descartaron a mitad del login), las mods lo tratarían como un jugador
        // nuevo con esa otra UUID: mejor que vuelva a entrar.
        if (AutoLogin.wrongUUID(server, player.getGameProfile(), connection, userData)) {
            DirectAuth.LOGGER.warn("DirectAuth: {} joined as {} instead of the account's UUID {}; disconnecting", player.getGameProfile().getName(), player.getStringUUID(), userData.getJoinUUID());
            player.connection.disconnect(Component.literal(DirectAuth.getConfig().getLang().errInternal));
            return;
        }

        kickIfCharacterTaken(player, userData);

        LoginManager loginManager = DirectAuth.getLoginManager();
        boolean hasTwoFactor = userData != null && userData.hasTwoFactor();

        if (premium) {
            String pending = userData.getPendingPlayerUUID();
            if (pending != null && pending.equalsIgnoreCase(player.getStringUUID())) {
                // El dueño de la cuenta de Minecraft confirmó la elección de /online. Si no se
                // guarda, la próxima entrada con Mojang lo vuelve a intentar.
                String accountName = player.getGameProfile().getName();
                UUID chosen = player.getUUID();
                DirectAuth.getDatabase().applyPendingPlayerUUIDAsync(userData.getUsername(), pending).exceptionally(error -> {
                    DirectAuth.LOGGER.error("DirectAuth: Could not save the UUID chosen by {}", userData.getUsername(), error);
                    return false;
                }).thenAcceptAsync(applied -> {
                    // Sus entradas en la lista blanca y los operadores ya se copiaron a la UUID
                    // elegida, antes de que vanilla las comprobara (MixinServerLoginPacketListenerImpl)
                    if (applied) AccessLists.leavePreviousPlayer(server, accountName, userData.getAccountUUID(), chosen);
                }, AuthTasks.onServerThread(server));
            }
        }

        // Lo que falta para dejarlo jugar si ya se ha identificado (recibe si su cuenta tiene la
        // verificación en dos pasos); null = se queda en la jaula hasta /login, /register o el código.
        BiConsumer<ServerPlayer, Boolean> finish = null;
        boolean awaitingCode = false;

        // Sesión de gracia (solo si la cuenta sigue existiendo) o Mojang: los mismos casos que
        // HiddenPositions no esconde al cargarlo (AutoLogin)
        switch (AutoLogin.of(userData, mojangUUID, player.getIpAddress(), () -> loginManager.tryRestoreSession(player))) {
            case SESSION -> {
                // Ni contraseña ni código. Lo autentica finish (con twoFactor "everyone", quizá tras activarla)
                loginManager.setAuthenticated(player, false);
                Long missedAt = userData.getTotpMissedAt();
                String username = userData.getUsername();
                boolean viaMojang = userData.isPremium();
                finish = (p, has) -> {
                    p.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgSessionRestored));
                    // Como tras /login. Si una entrada anterior sin login (p. ej. alguien con su nombre
                    // desde otra IP) lo movió al spawn, su posición real quedó guardada; y lo que otras
                    // mods le enviaron (o él a ellas) en este mismo evento de entrada, antes de que
                    // DirectAuth lo autenticara, estaba retenido
                    LoginCommand.enterGame(p);
                    // Alguien pasó la contraseña (o Mojang) sin el código mientras tenía la sesión pausada
                    if (has && missedAt != null) LoginCommand.showMissedNotice(p, username, missedAt, viaMojang);
                };
            }
            case MOJANG -> {
                Long missedAt = userData.getTotpMissedAt();
                String username = userData.getUsername();
                finish = (p, has) -> {
                    p.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgAutoLogin));
                    LoginCommand.enterGame(p);
                    if (has && missedAt != null) LoginCommand.showMissedNotice(p, username, missedAt, true);
                    TwoFactorCommand.remindOperator(p, has);
                };
            }
            case MOJANG_NEEDS_CODE -> {
                // Mojang lo ha identificado, pero le falta el código de la app
                loginManager.awaitCode(player, userData);
                awaitingCode = true;
            }
            case NONE -> {
                // A la jaula hasta /login o /register
            }
        }

        // Si entró escondido en el spawn (HiddenPositions), su posición real se guarda como antes
        // se guardaba la posición desde la que se le llevaba al spawn, para que su login lo
        // devuelva a ella. También si al final entra solo: sin datos pre-cargados no se pudo saber
        // al cargarlo. Solo si está vivo y con salud, como abajo.
        boolean alive = !player.isDeadOrDying() && player.getHealth() > 0;
        StoredLocation hiddenFrom = HiddenPositions.realLocation(player);
        if (hiddenFrom != null && alive && playedBefore) {
            hiddenFrom.fallDistance = fallDistance;
            DirectAuth.getPositionManager().savePosition(player, hiddenFrom);
        }

        if (finish != null && !TwoFactorCommand.mustSetUp(player, hasTwoFactor)) {
            finish.accept(player, hasTwoFactor);
            return;
        }

        // Si NO está autenticado (usuario nuevo, login pendiente o le falta activar la
        // verificación en dos pasos), ocultar coordenadas
        {
            // Un jugador que nunca ha jugado no tiene una posición que ocultar: se queda donde lo
            // haya puesto el juego o una mod que lo mueve en la primera entrada (a otra dimensión, a
            // una isla...), corra antes o después que DirectAuth.

            // Normalmente ya entró escondido en el spawn. Si no (se esperaba que entrara solo y no
            // ha sido así, p. ej. su sesión de gracia caducó entre medias, u otra mod lo movió),
            // se guarda su posición y se le lleva al spawn aquí.
            if (hiddenFrom == null) {
                // [CAMBIO CLAVE] Solo guardar posición si está vivo y con salud. Un jugador que nunca
                // ha jugado ya está en el spawn: no hace falta guardarle nada (y así los bots con
                // nombres aleatorios no hacen crecer el fichero de posiciones).
                if (alive && playedBefore) {
                    StoredLocation location = StoredLocation.fromPlayer(player);
                    location.fallDistance = fallDistance;
                    DirectAuth.getPositionManager().savePosition(player, location);
                }

                // Teletransportar al Spawn del Overworld para no revelar dónde estaba
                if (playedBefore) {
                    ServerLevel overworld = server.overworld();
                    BlockPos spawnPos = overworld.getSharedSpawnPos();
                    player.teleportTo(overworld, spawnPos.getX() + 0.5, spawnPos.getY(), spawnPos.getZ() + 0.5, 0, 0);
                }
            }

            // Si el jugador ya tickeó antes de llegar aquí (fallback asíncrono), su ancla apunta
            // a la posición original: la descartamos para que se re-ancle donde está ahora.
            PlayerRestrictionHandler.removeAnchor(player);

            // El mixin de tickEffects congela las duraciones en servidor. Limpiamos
            // el HUD del cliente para que no muestre cuentas atrás fantasma; el
            // estado real persiste y se resincronizará al autenticar.
            PlayerRestrictionHandler.hideEffectsFromClient(player);

            if (finish != null) {
                // twoFactor "everyone": sale de la jaula cuando active la verificación en dos pasos
                TwoFactorCommand.finishOrRequireSetup(player, hasTwoFactor, finish);
            } else if (awaitingCode) {
                player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgTwoFactorCodeRequest));
            } else if (userData == null) {
                player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgWelcome));
            } else {
                player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgLoginRequest));
                player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgPremiumHint));
            }
        }
    }

    /**
     * Un jugador escondido en el spawn que reaparece (murió antes de salir y pulsa "Reaparecer" en
     * la jaula) ya no está en su posición real. Se anota en disco: irá a su punto de reaparición al
     * identificarse, aunque sea en otra entrada (o tras otra persona que entró con su nombre).
     * AFTER_RESPAWN de Fabric API (al final de PlayerList.respawn, como PlayerRespawnEvent en main).
     * @param alive no ha muerto: vuelve del End (isEndConquered en main).
     */
    private static void onPlayerRespawn(ServerPlayer player, boolean alive) {
        HiddenPositions.forget(player);
        if (!alive && PlayerRestrictionHandler.isRestricted(player)) {
            DirectAuth.getPositionManager().saveRespawnedInJail(player);
        }
    }

    /** Al principio de PlayerList.remove (MixinPlayerList). */
    public static void onPlayerLogout(ServerPlayer player) {
        // Acertó la contraseña (o entró por Mojang) con una cuenta con verificación en dos pasos
        // pero se fue sin el código (lo echaron por intentos o por tiempo, o abandonó): la
        // contraseña (o la sesión de Minecraft) está comprometida. Se avisa al dueño en su
        // próximo login y al admin en el log.
        LoginManager.AwaitingCode awaiting = DirectAuth.getLoginManager().getAwaitingCode(player);
        // Con el servidor apagándose no se fue él: lo ha sacado el apagado
        if (awaiting != null && player.getServer().isRunning()) {
            if (awaiting.viaMojang()) {
                DirectAuth.LOGGER.warn("DirectAuth: {} joined through Mojang from {} but did not pass two-step verification",
                    awaiting.username(), player.getIpAddress());
            } else {
                DirectAuth.LOGGER.warn("DirectAuth: The password of {} was used from {} without passing two-step verification",
                    awaiting.username(), player.getIpAddress());
            }
            long missedAt = System.currentTimeMillis();
            // El dueño puede estar entrando ahora mismo (es lo que ha echado a este jugador)
            DirectAuth.getLoginManager().preLoadedTwoFactorMissed(awaiting.username(), missedAt);
            DirectAuth.getDatabase().setTwoFactorMissedAsync(awaiting.username(), missedAt).exceptionally(error -> {
                DirectAuth.LOGGER.error("DirectAuth: Could not save the two-step verification notice of {}", awaiting.username(), error);
                return false;
            });
        }

        // SI estaba autenticado, guardamos la sesión temporal
        if (DirectAuth.getLoginManager().isAuthenticated(player)) {
            DirectAuth.getLoginManager().pauseSession(player);
        } else {
            // Si no estaba logueado, limpieza normal
            DirectAuth.getLoginManager().removePlayer(player);
        }

        PlayerRestrictionHandler.removeAnchor(player);
        ConfirmationManager.cancel(player);
        // Lo retenido de una conexión que no llegó a autenticarse no se procesa nunca
        JailTraffic.discard(player);
        // Nota: No borramos la posición guardada aquí. Se mantiene hasta que se autentique correctamente.
    }
}
