package com.marcp.directauth.commands;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.auth.AuthTasks;
import com.marcp.directauth.auth.AutoLogin;
import com.marcp.directauth.auth.LoginManager;
import com.marcp.directauth.auth.LoginManager.AwaitingCode;
import com.marcp.directauth.auth.QrMap;
import com.marcp.directauth.auth.Totp;
import com.marcp.directauth.config.LangConfig;
import com.marcp.directauth.config.ModConfig;
import com.marcp.directauth.config.TwoFactorPolicy;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

/**
 * Verificación en dos pasos (TOTP):
 * {@code /2fa} la configura (o dice si ya está), {@code /2fa <código>} confirma la configuración o
 * el login, y {@code /2fa off <código>} la desactiva. Vale también para las cuentas del Modo
 * Online: Mojang comprueba quién inicia sesión en la cuenta de Microsoft, pero un token de sesión
 * robado entra sin pasar por ahí. Quién tiene que tenerla lo decide twoFactor en la config.
 */
public class TwoFactorCommand {

    private static final int MAX_ISSUER_LENGTH = 32;

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("2fa")
            .executes(TwoFactorCommand::status)
            .then(Commands.literal("off")
                .then(Commands.argument("code", StringArgumentType.greedyString())
                    .executes(TwoFactorCommand::disable)
                )
            )
            .then(Commands.argument("code", StringArgumentType.greedyString())
                .executes(TwoFactorCommand::code)
            )
        );
    }

    private static LangConfig lang() {
        return DirectAuth.getConfig().getLang();
    }

    private static void send(ServerPlayer player, String message) {
        player.sendSystemMessage(Component.literal(message));
    }

    // --- /2fa ---

    private static int status(CommandContext<CommandSourceStack> context) {
        if (!(context.getSource().getEntity() instanceof ServerPlayer player)) {
            context.getSource().sendFailure(Component.literal(lang().errNotPlayer));
            return 0;
        }
        LoginManager loginManager = DirectAuth.getLoginManager();
        if (loginManager.isAwaitingCode(player)) {
            send(player, lang().msgTwoFactorCodeRequest);
            return 1;
        }
        if (loginManager.isSetupRequired(player)) {
            showSetup(player);
            return 1;
        }
        if (!loginManager.isAuthenticated(player)) {
            send(player, lang().errNotAuthenticated);
            return 0;
        }
        if (!AuthTasks.begin(player)) return 0;

        AuthTasks.finish(player, DirectAuth.getDatabase().getUserAsync(player.getGameProfile().getName()), (p, user) -> {
            if (user == null) {
                send(p, lang().errUserNotFound);
            } else if (user.hasTwoFactor()) {
                send(p, lang().msgTwoFactorStatusOn);
            } else if (policy() == TwoFactorPolicy.DISABLED) {
                send(p, lang().errTwoFactorDisabledOnServer);
            } else {
                showSetup(p);
            }
        });
        return 1;
    }

    private static TwoFactorPolicy policy() {
        return DirectAuth.getConfig().twoFactorPolicy();
    }

    /**
     * Las exigencias de twoFactor ("ops", "everyone") no se aplican al dueño de una partida local
     * (reconocido por su conexión, no solo por el nombre: ver {@link AutoLogin#isLocalOwner}), que
     * nunca pasa por la jaula. Sí en un servidor online-mode (también un mundo abierto a LAN): sus
     * jugadores pasan por la jaula igual, y Mojang no es un segundo paso (un token de sesión robado
     * entra por Mojang).
     */
    public static boolean requirementApplies(MinecraftServer server, GameProfile profile, Connection connection) {
        return !AutoLogin.isLocalOwner(server, profile, connection);
    }

    /**
     * Último paso de cualquier login (registro, contraseña, código, Mojang, sesión de gracia).
     * Si twoFactor le obliga a tener la verificación en dos pasos y no la tiene, sigue en la jaula
     * con el QR, y {@code finish} se ejecuta cuando la active; si no, ahora mismo. Es la puerta: lo
     * que proteja la cuenta tiene que estar antes de salir de la jaula, no repartido por cada
     * comprobación de permisos de dentro.
     * @param finish recibe el jugador y si su cuenta tiene ya la verificación en dos pasos.
     */
    public static void finishOrRequireSetup(ServerPlayer player, boolean hasTwoFactor, BiConsumer<ServerPlayer, Boolean> finish) {
        if (!mustSetUp(player, hasTwoFactor)) {
            finish.accept(player, hasTwoFactor);
            return;
        }
        DirectAuth.getLoginManager().requireSetup(player, finish);
        // La línea del QR ya dice que es obligatoria (cuanto menos chat, menos tapa el mapa)
        showSetup(player);
    }

    /**
     * Tras un /directauth reload: quienes esperaban en la jaula a activarla porque era obligatoria
     * y ya no lo es terminan su login sin ella. Hilo del servidor.
     */
    public static void releaseIfNoLongerRequired(MinecraftServer server) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        for (ServerPlayer player : java.util.List.copyOf(server.getPlayerList().getPlayers())) {
            if (!loginManager.isSetupRequired(player) || mustSetUp(player, false)) continue;
            BiConsumer<ServerPlayer, Boolean> finish = loginManager.takeRequiredSetup(player);
            if (finish == null) continue;
            loginManager.clearSetupSecret(player);
            QrMap.hide(player);
            finish.accept(player, false);
        }
    }

    /**
     * true si twoFactor le obliga a activar la verificación en dos pasos antes de jugar: con
     * "everyone" a todos, con "ops" a los ops (que lo sean en el momento de entrar).
     */
    public static boolean mustSetUp(ServerPlayer player, boolean hasTwoFactor) {
        return mustSetUp(player.getServer(), player.getGameProfile(), player.connection.getConnection(), hasTwoFactor);
    }

    /** Igual, antes de que el jugador tenga su conexión de juego (al cargarlo en PlayerList.placeNewPlayer). */
    public static boolean mustSetUp(MinecraftServer server, GameProfile profile, Connection connection, boolean hasTwoFactor) {
        return !hasTwoFactor && isRequired(server, profile, connection);
    }

    /** true si twoFactor exige a este jugador tener la verificación en dos pasos. */
    private static boolean isRequired(ServerPlayer player) {
        return isRequired(player.getServer(), player.getGameProfile(), player.connection.getConnection());
    }

    private static boolean isRequired(MinecraftServer server, GameProfile profile, Connection connection) {
        TwoFactorPolicy policy = policy();
        boolean required = policy == TwoFactorPolicy.EVERYONE
            || (policy == TwoFactorPolicy.OPS && server.getPlayerList().isOp(profile));
        return required && requirementApplies(server, profile, connection);
    }

    /**
     * Recuerda a un op sin verificación en dos pasos que la active, con twoFactor "optional" (con
     * "ops" o "everyone" ya no habría salido de la jaula sin ella; con "disabled" no podría). No en
     * las sesiones de gracia: ya lo vio al entrar.
     */
    public static void remindOperator(ServerPlayer player, boolean hasTwoFactor) {
        if (hasTwoFactor || policy() != TwoFactorPolicy.OPTIONAL) return;
        if (!player.getServer().getPlayerList().isOp(player.getGameProfile())) return;
        send(player, lang().msgOpNoTwoFactor);
    }

    /**
     * Enseña el QR (y la clave a mano) del secreto que se está configurando. Solo dos líneas
     * cortas: el chat dibuja una franja oscura por línea que tapa la parte de abajo del mapa.
     * El código se puede escribir en el chat, también quien ya juega: no lo ve nadie (en la jaula
     * lo descarta JailPackets.dropChat; fuera, JailPackets.takeSetupCode), y {@code /2fa <código>}
     * sigue valiendo.
     */
    private static void showSetup(ServerPlayer player) {
        String secret = DirectAuth.getLoginManager().getOrCreateSetupSecret(player);
        String uri = Totp.otpauthUri(issuer(player.getServer()), player.getGameProfile().getName(), secret);
        QrMap.show(player, uri);

        LangConfig lang = lang();
        String instruction = !DirectAuth.getLoginManager().isSetupRequired(player) ? lang.msgTwoFactorScanTypeCode
            : policy() == TwoFactorPolicy.OPS ? lang.msgTwoFactorScanRequiredOps
            : lang.msgTwoFactorScanRequired;
        send(player, instruction);
        // La clave no va en el texto: el cliente guarda en su log cada línea del chat (no lo que se
        // copia al hacer clic ni lo que sale al pasar el ratón)
        Component hover = Component.literal(Totp.formatSecret(secret)).withStyle(ChatFormatting.AQUA)
            .append(Component.literal("\n" + lang.txtTwoFactorCopyKeyHover).withStyle(ChatFormatting.GRAY));
        player.sendSystemMessage(Component.literal(lang.btnTwoFactorCopyKey).withStyle(style -> style
            .withColor(ChatFormatting.AQUA)
            .withUnderlined(true)
            .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, secret))
            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hover))));
    }

    /** Nombre con el que la app muestra la cuenta: el de la config o, si no hay, el MOTD sin formato. */
    private static String issuer(MinecraftServer server) {
        String issuer = DirectAuth.getConfig().twoFactorIssuer;
        if (issuer == null || issuer.isBlank()) {
            issuer = ChatFormatting.stripFormatting(server.getMotd());
        }
        // Los ':' separan emisor y cuenta en la etiqueta del QR
        issuer = issuer == null ? "" : issuer.replace('\n', ' ').replace(':', ' ').trim();
        if (issuer.isEmpty()) issuer = "Minecraft";
        return issuer.length() > MAX_ISSUER_LENGTH ? issuer.substring(0, MAX_ISSUER_LENGTH).trim() : issuer;
    }

    // --- /2fa <código> ---

    private static int code(CommandContext<CommandSourceStack> context) {
        if (!(context.getSource().getEntity() instanceof ServerPlayer player)) {
            context.getSource().sendFailure(Component.literal(lang().errNotPlayer));
            return 0;
        }
        return submitCode(player, StringArgumentType.getString(context, "code")) ? 1 : 0;
    }

    /**
     * {@code /2fa <código>}, o el código que escribe en el chat quien ya juega mientras configura la
     * verificación en dos pasos (ver {@link #isSetupCode}). Hilo del servidor.
     * @return false si no esperaba ningún código (y ya se lo dijo).
     */
    public static boolean submitCode(ServerPlayer player, String raw) {
        if (submitJailCode(player, raw)) return true;
        LoginManager loginManager = DirectAuth.getLoginManager();
        if (!loginManager.isAuthenticated(player)) {
            send(player, lang().errNotAuthenticated);
            return false;
        }
        String secret = loginManager.getSetupSecret(player);
        if (secret == null) {
            send(player, lang().errTwoFactorNothingPending);
            return false;
        }
        confirmSetup(player, secret, raw);
        return true;
    }

    /**
     * true si un mensaje de chat de un jugador que no está en la jaula es el código de la
     * verificación en dos pasos que está configurando con /2fa: entonces vale como
     * {@code /2fa <código>} y no se difunde (JailPackets.takeSetupCode). Hilo de red.
     */
    public static boolean isSetupCode(ServerPlayer player, String message) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        return loginManager != null && loginManager.getSetupSecret(player) != null && Totp.normalize(message) != null;
    }

    /**
     * Código de un jugador en la jaula (desde {@code /2fa <código>} o escrito en el chat): el de
     * su login, o el que confirma la verificación en dos pasos que twoFactor "everyone" le exige.
     * @return false si no estaba esperando ninguno de los dos.
     */
    public static boolean submitJailCode(ServerPlayer player, String raw) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        if (loginManager.isAwaitingCode(player)) {
            submitLoginCode(player, raw);
            return true;
        }
        if (loginManager.isSetupRequired(player)) {
            confirmSetup(player, loginManager.getOrCreateSetupSecret(player), raw);
            return true;
        }
        return false;
    }

    /** true si un jugador en la jaula está esperando un código (para aceptarlo escrito en el chat). */
    public static boolean expectsJailCode(ServerPlayer player) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        return loginManager.isAwaitingCode(player) || loginManager.isSetupRequired(player);
    }

    /**
     * Código de una cuenta con verificación en dos pasos que ya acertó la contraseña (desde
     * {@code /2fa <código>} o escrito en el chat). Los fallos cuentan para el mismo bloqueo por
     * cuenta e IP que las contraseñas. Hilo del servidor.
     */
    public static void submitLoginCode(ServerPlayer player, String raw) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        AwaitingCode awaiting = loginManager.getAwaitingCode(player);
        if (awaiting == null) {
            send(player, lang().errTwoFactorNothingPending);
            return;
        }
        String code = Totp.normalize(raw);
        if (code == null) {
            send(player, lang().errTwoFactorCodeFormat);
            return;
        }
        if (!beginCodeAttempt(player)) return;

        long now = System.currentTimeMillis();
        long step = Totp.matchingStep(awaiting.secret(), code, now);
        if (step < 0) {
            codeFailed(player, null);
            return;
        }
        if (!AuthTasks.begin(player)) return;

        ModConfig config = DirectAuth.getConfig();
        String trustedIp = config.twoFactorTrustIpDays > 0 ? player.getIpAddress() : null;
        Long trustedUntil = trustedIp != null ? now + config.twoFactorTrustIpDays * 86_400_000L : null;
        AuthTasks.finish(player, DirectAuth.getDatabase().useTwoFactorCodeAsync(awaiting.username(), awaiting.secret(), step, trustedIp, trustedUntil), (p, accepted) -> {
            // Otro código de la misma conexión se adelantó
            if (loginManager.getAwaitingCode(p) != awaiting) return;
            if (!accepted) {
                // Ya usado (alguien lo vio) o el secreto cambió mientras tanto
                codeFailed(p, lang().errTwoFactorCodeUsed);
                return;
            }
            loginManager.clearAwaitingCode(p);
            LoginCommand.completeLogin(p, awaiting.username(), true, awaiting.missedAt(), awaiting.viaMojang());
        });
    }

    /**
     * Antes de comprobar un código que protege la cuenta (login, /2fa off, confirmar
     * /changepassword o /unregister): mismo bloqueo y cooldown por cuenta e IP que las
     * contraseñas, para que no se puedan probar códigos sin parar.
     * @return false (y ya avisó o lo echó) si ahora no puede intentarlo.
     */
    public static boolean beginCodeAttempt(ServerPlayer player) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        if (loginManager.hasExceededMaxAttempts(player)) {
            player.connection.disconnect(Component.literal(lang().errMaxAttempts));
            return false;
        }
        if (!loginManager.canAttemptLogin(player)) {
            send(player, lang().errCooldown);
            return false;
        }
        loginManager.markLoginAttempt(player);
        return true;
    }

    /**
     * Código incorrecto (o ya usado): cuenta como un intento fallido y lo echa al llegar al máximo.
     * @param message mensaje en vez del de código incorrecto con el contador, o null.
     */
    public static void codeFailed(ServerPlayer player, String message) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        loginManager.recordLoginResult(player, false);
        int attempts = loginManager.getFailedAttempts(player);
        int maxAttempts = DirectAuth.getConfig().maxLoginAttempts;
        if (attempts >= maxAttempts) {
            player.connection.disconnect(Component.literal(lang().errMaxAttempts));
        } else {
            send(player, message != null ? message : LangConfig.format(lang().errTwoFactorWrongCode, attempts, maxAttempts));
        }
    }

    private static void confirmSetup(ServerPlayer player, String secret, String raw) {
        String code = Totp.normalize(raw);
        if (code == null) {
            send(player, lang().errTwoFactorCodeFormat);
            return;
        }
        long now = System.currentTimeMillis();
        long step = Totp.matchingStep(secret, code, now);
        if (step < 0) {
            send(player, lang().errTwoFactorWrongCodeSimple);
            return;
        }
        if (!AuthTasks.begin(player)) return;

        // Acaba de demostrar que tiene la app desde esta IP
        ModConfig config = DirectAuth.getConfig();
        String trustedIp = config.twoFactorTrustIpDays > 0 ? player.getIpAddress() : null;
        Long trustedUntil = trustedIp != null ? now + config.twoFactorTrustIpDays * 86_400_000L : null;
        String username = player.getGameProfile().getName();
        MinecraftServer server = player.getServer();
        UUID confirmerId = player.getUUID();
        ServerGamePacketListenerImpl confirmerConnection = player.connection;
        CompletableFuture<Boolean> enabling = DirectAuth.getDatabase().enableTwoFactorAsync(username, secret, step, trustedIp, trustedUntil);

        // Lo que ya estuviera dentro de la cuenta entró sin el código: fuera las sesiones de gracia
        // y las demás conexiones (otras variantes de mayúsculas), y una que aún está entrando
        // tampoco usa la cuenta que leyó sin verificación en dos pasos. Como en /changepassword,
        // aunque quien la activó se haya desconectado mientras tanto.
        enabling.thenAcceptAsync(enabled -> {
            if (!enabled) return;
            ServerPlayer keep = server.getPlayerList().getPlayer(confirmerId);
            if (keep != null && keep.connection != confirmerConnection) keep = null;
            AuthTasks.revokeAccountAccess(server, username, keep, lang().msgTwoFactorSetupRaceKick);
        }, AuthTasks.onServerThread(server));

        AuthTasks.finish(player, enabling, (p, enabled) -> {
            LoginManager loginManager = DirectAuth.getLoginManager();
            loginManager.clearSetupSecret(p);
            QrMap.hide(p);
            if (!enabled) {
                // Ya la había activado desde otra conexión (o la cuenta ya no existe)
                if (loginManager.takeRequiredSetup(p) != null) {
                    // Tenía que activarla para salir de la jaula, y no ha demostrado tener ESE
                    // secreto: que vuelva a entrar e identificarse con la cuenta como esté ahora
                    p.connection.disconnect(Component.literal(lang().msgTwoFactorSetupRaceKick));
                } else {
                    send(p, lang().msgTwoFactorStatusOn);
                }
                return;
            }
            send(p, lang().msgTwoFactorEnabled);
            // Si era obligatoria para salir de la jaula, ahora termina su login
            BiConsumer<ServerPlayer, Boolean> finish = loginManager.takeRequiredSetup(p);
            if (finish != null) finish.accept(p, true);
        });
    }

    // --- /2fa off <código> ---

    private static int disable(CommandContext<CommandSourceStack> context) {
        if (!(context.getSource().getEntity() instanceof ServerPlayer player)) {
            context.getSource().sendFailure(Component.literal(lang().errNotPlayer));
            return 0;
        }
        if (!DirectAuth.getLoginManager().isAuthenticated(player)) {
            send(player, lang().errNotAuthenticated);
            return 0;
        }
        // Si es obligatoria para él, sin ella no habría salido de la jaula (el admin sí puede quitarla)
        if (isRequired(player)) {
            send(player, lang().errTwoFactorRequiredOnServer);
            return 0;
        }
        String code = Totp.normalize(StringArgumentType.getString(context, "code"));
        if (code == null) {
            send(player, lang().errTwoFactorCodeFormat);
            return 0;
        }
        if (!AuthTasks.begin(player)) return 0;

        String username = player.getGameProfile().getName();
        AuthTasks.finish(player, DirectAuth.getDatabase().getUserAsync(username), (p, user) -> {
            if (user == null) {
                send(p, lang().errUserNotFound);
                return;
            }
            if (!user.hasTwoFactor()) {
                send(p, lang().errTwoFactorNotEnabled);
                return;
            }
            // Quien entró sin código (IP de confianza, sesión de gracia) no puede probar códigos
            // sin límite para quitársela al dueño
            if (!beginCodeAttempt(p)) return;
            long step = Totp.matchingStep(user.getTotpSecret(), code, System.currentTimeMillis());
            if (step < 0) {
                codeFailed(p, null);
                return;
            }
            if (!AuthTasks.begin(p)) return;
            AuthTasks.finish(p, DirectAuth.getDatabase().disableTwoFactorAsync(username, user.getTotpSecret(), step), (q, disabled) -> {
                if (!disabled) {
                    codeFailed(q, lang().errTwoFactorCodeUsed);
                    return;
                }
                DirectAuth.getLoginManager().recordLoginResult(q, true);
                accountLostTwoFactor(q.getServer(), username);
                send(q, lang().msgTwoFactorDisabled);
            });
        });
        return 1;
    }

    /**
     * La cuenta ya no tiene verificación en dos pasos: se olvida el secreto que alguna de sus
     * conexiones estuviera configurando, y a una que aún está entrando no se le pedirá un código
     * del secreto que leyó antes. Hilo del servidor.
     */
    public static void accountLostTwoFactor(MinecraftServer server, String username) {
        LoginManager loginManager = DirectAuth.getLoginManager();
        loginManager.preLoadedLostTwoFactor(username);
        for (ServerPlayer connection : AuthTasks.playersOfAccount(server, username)) {
            // Quien tenía que activarla sigue con su QR (y con el mismo secreto)
            if (!loginManager.isSetupRequired(connection)) loginManager.clearSetupSecret(connection);
        }
    }
}
