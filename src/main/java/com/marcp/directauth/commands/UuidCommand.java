package com.marcp.directauth.commands;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.auth.AuthTasks;
import com.marcp.directauth.auth.MojangAPI;
import com.marcp.directauth.config.LangConfig;
import com.marcp.directauth.data.AccessLists;
import com.marcp.directauth.data.DatabaseManager.UuidChange;
import com.marcp.directauth.data.PlayerFiles;
import com.marcp.directauth.data.UserData;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * {@code /directauth uuid <user> [offline|mojang|<uuid>]}: muestra o cambia la UUID con la que
 * juega una cuenta (su {@code playerUUID}). Sirve cuando los datos del jugador están bajo otra UUID
 * (un mundo de un jugador subido al servidor, un servidor que estaba en online-mode, un cambio de
 * nombre...). No mueve ningún fichero: la próxima entrada carga el jugador guardado bajo la UUID nueva.
 * Sí van con la cuenta sus entradas en la lista blanca, los operadores y los baneos ({@link AccessLists}).
 */
public final class UuidCommand {
    private UuidCommand() {}

    private static final String OFFLINE = "offline";
    private static final String MOJANG = "mojang";
    private static final Pattern UUID_FORMAT = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    public static LiteralArgumentBuilder<CommandSourceStack> node() {
        return Commands.literal("uuid")
            .requires(s -> s.hasPermission(4))
            .executes(ctx -> {
                ctx.getSource().sendFailure(Component.literal(lang().errAdminUsageUuid));
                return 0;
            })
            .then(Commands.argument("user", StringArgumentType.string())
                .executes(UuidCommand::show)
                .then(Commands.argument("uuid", StringArgumentType.word())
                    .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(List.of(OFFLINE, MOJANG), builder))
                    .executes(UuidCommand::set)
                )
            );
    }

    private static LangConfig lang() {
        return DirectAuth.getConfig().getLang();
    }

    /** {@code uuid} es null si no hay cuenta de Mojang con ese nombre; {@code reachable} false si no se pudo consultar. */
    private record MojangLookup(boolean reachable, String uuid) {}

    /** La UUID de Mojang guardada en la cuenta, o la que dé Mojang para ese nombre. */
    private static CompletableFuture<MojangLookup> mojangUUID(String username, UserData user) {
        if (user != null && user.getOnlineUUID() != null) {
            return CompletableFuture.completedFuture(new MojangLookup(true, user.getOnlineUUID()));
        }
        return MojangAPI.getOnlineUUID(username).handle((uuid, error) -> {
            if (error != null) {
                DirectAuth.LOGGER.warn("DirectAuth: Error querying Mojang API for {}: {}", username, error.getMessage());
                return new MojangLookup(false, null);
            }
            return new MojangLookup(true, MojangAPI.formatUUID(uuid));
        });
    }

    /** La UUID offline depende de las mayúsculas: se usa el nombre tal como lo escribió el admin. */
    private static String offlineUUID(String username) {
        return UUIDUtil.createOfflinePlayerUUID(username).toString();
    }

    // --- Mostrar ---

    private record Info(UserData user, MojangLookup mojang) {}

    private static int show(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        String username = StringArgumentType.getString(context, "user");
        CompletableFuture<Info> info = DirectAuth.getDatabase().getUserAsync(username)
            .thenCompose(user -> mojangUUID(username, user).thenApply(mojang -> new Info(user, mojang)));
        AuthTasks.finish(source, info, i -> report(source, username, i));
        return 1;
    }

    private static void report(CommandSourceStack source, String username, Info info) {
        LangConfig lang = lang();
        MinecraftServer server = source.getServer();
        send(source, LangConfig.format(lang.msgUuidHeader, username), null);
        UserData user = info.user();
        if (user == null) {
            send(source, LangConfig.format(lang.msgUuidNotRegistered, username), null);
        } else if (user.getAccountUUID() != null) {
            send(source, LangConfig.format(lang.msgUuidPlaysWith, user.getAccountUUID()), user.getAccountUUID());
        } else {
            send(source, lang.msgUuidPlaysWithLogin, null);
        }
        if (user != null && user.getPendingPlayerUUID() != null) {
            send(source, LangConfig.format(lang.msgUuidPending, user.getPendingPlayerUUID()), user.getPendingPlayerUUID());
        }

        String offline = offlineUUID(username);
        send(source, LangConfig.format(lang.msgUuidOffline, username, offline, savedText(server, offline)), offline);

        MojangLookup mojang = info.mojang();
        if (!mojang.reachable()) {
            send(source, lang.errMojangUnavailable, null);
        } else if (mojang.uuid() == null) {
            send(source, lang.msgUuidMojangNone, null);
        } else {
            send(source, LangConfig.format(lang.msgUuidMojang, mojang.uuid(), savedText(server, mojang.uuid())), mojang.uuid());
        }

        if (user != null) send(source, LangConfig.format(lang.msgUuidHint, username), null);
    }

    private static String savedText(MinecraftServer server, String uuid) {
        Instant saved = PlayerFiles.lastSaved(server, uuid);
        return saved == null ? lang().msgUuidNoData : LangConfig.format(lang().msgUuidData, PlayerFiles.format(saved));
    }

    /** En el juego, hacer clic en la línea copia la UUID. */
    private static void send(CommandSourceStack source, String text, String copy) {
        Component line = copy == null ? Component.literal(text)
            : Component.literal(text).withStyle(style -> style.withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, copy)));
        source.sendSuccess(() -> line, false);
    }

    // --- Cambiar ---

    /** Jugador conectado y autenticado con la cuenta (cualquier variante de mayúsculas), o null. */
    private static ServerPlayer authenticatedPlayerOf(MinecraftServer server, String username) {
        for (ServerPlayer player : AuthTasks.playersOfAccount(server, username)) {
            if (DirectAuth.getLoginManager().isAuthenticated(player)) return player;
        }
        return null;
    }

    private static int set(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        String username = StringArgumentType.getString(context, "user");
        String target = StringArgumentType.getString(context, "uuid");

        String literalUUID = null;
        if (!target.equalsIgnoreCase(OFFLINE) && !target.equalsIgnoreCase(MOJANG)) {
            if (!UUID_FORMAT.matcher(target).matches()) {
                source.sendFailure(Component.literal(LangConfig.format(lang().errAdminUuidInvalid, target)));
                return 0;
            }
            literalUUID = target.toLowerCase(Locale.ROOT);
        }
        String fixedUUID = literalUUID;

        AuthTasks.finish(source, DirectAuth.getDatabase().getUserAsync(username), user -> {
            if (user == null) {
                source.sendFailure(Component.literal(LangConfig.format(lang().errAdminUserNotFound, username)));
                return;
            }
            if (fixedUUID != null) {
                apply(source, username, user, fixedUUID);
            } else if (target.equalsIgnoreCase(OFFLINE)) {
                // Con las mayúsculas con las que entra, si está conectado
                ServerPlayer player = authenticatedPlayerOf(source.getServer(), username);
                apply(source, username, user, offlineUUID(player != null ? player.getGameProfile().getName() : username));
            } else {
                resolveMojang(source, username, user, uuid -> apply(source, username, user, uuid));
            }
        });
        return 1;
    }

    private static void resolveMojang(CommandSourceStack source, String username, UserData user, Consumer<String> then) {
        AuthTasks.finish(source, mojangUUID(username, user), mojang -> {
            if (!mojang.reachable()) {
                source.sendFailure(Component.literal(lang().errMojangUnavailable));
            } else if (mojang.uuid() == null) {
                source.sendFailure(Component.literal(lang().errMojangNotFound));
            } else {
                then.accept(mojang.uuid());
            }
        });
    }

    private static void apply(CommandSourceStack source, String username, UserData user, String uuid) {
        LangConfig lang = lang();
        MinecraftServer server = source.getServer();
        // La UUID con la que juega ahora: si no la tiene guardada, la del jugador conectado (depende
        // de las mayúsculas con las que entra) o, si no, la offline del nombre escrito
        ServerPlayer connected = authenticatedPlayerOf(server, username);
        String previous = user.getAccountUUID() != null ? user.getAccountUUID()
            : connected != null ? connected.getStringUUID() : null;
        if (uuid.equalsIgnoreCase(previous) && user.getPendingPlayerUUID() == null) {
            source.sendSuccess(() -> Component.literal(LangConfig.format(lang.msgAdminUuidUnchanged, username, uuid)), false);
            return;
        }
        // Un jugador conectado de otra cuenta con esa UUID (p. ej. una cuenta offline sin UUID
        // guardada, que la base de datos no puede comprobar)
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.getStringUUID().equalsIgnoreCase(uuid) && !player.getGameProfile().getName().equalsIgnoreCase(username)) {
                source.sendFailure(Component.literal(LangConfig.format(lang.errAdminUuidInUse, uuid, player.getGameProfile().getName())));
                return;
            }
        }

        AuthTasks.finish(source, DirectAuth.getDatabase().setPlayerUUIDAsync(username, uuid), result -> {
            if (result.status() == UuidChange.NOT_FOUND) {
                source.sendFailure(Component.literal(LangConfig.format(lang.errAdminUserNotFound, username)));
                return;
            }
            if (result.status() == UuidChange.IN_USE) {
                source.sendFailure(Component.literal(LangConfig.format(lang.errAdminUuidInUse, uuid, result.usedBy())));
                return;
            }

            // Quien esté conectado con la cuenta con otra UUID: que vuelva a entrar. Lo que guarde
            // al salir se queda bajo esa UUID. Una entrada a medias tampoco debe usar la cuenta
            // pre-cargada con la UUID anterior (revokeAccountAccess la descarta).
            ServerPlayer keep = null;
            for (ServerPlayer player : AuthTasks.playersOfAccount(server, username)) {
                if (player.getStringUUID().equalsIgnoreCase(uuid)) keep = player;
            }
            AuthTasks.revokeAccountAccess(server, username, keep, lang.msgAdminUuidKick);

            // Quien haya entrado con ese jugador desde la comprobación de arriba: ya no es suyo
            for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers())) {
                if (player.getStringUUID().equalsIgnoreCase(uuid) && !player.getGameProfile().getName().equalsIgnoreCase(username)) {
                    AuthTasks.kickFromTakenCharacter(player);
                }
            }

            // La lista blanca, los operadores y los baneos de vanilla van por UUID: que sigan a la cuenta
            AccessLists.Changed lists = AccessLists.move(server, username, previous, UUID.fromString(uuid));

            source.sendSuccess(() -> Component.literal(LangConfig.format(lang.msgAdminUuidChanged, username, uuid)), true);
            if (lists.any()) {
                List<String> moved = new ArrayList<>();
                if (lists.whitelist()) moved.add(lang.txtUuidWhitelist);
                if (lists.operator()) moved.add(lang.txtUuidOperator);
                if (lists.ban()) moved.add(lang.txtUuidBan);
                source.sendSuccess(() -> Component.literal(LangConfig.format(lang.msgAdminUuidLists, String.join(", ", moved))), true);
            }
            if (PlayerFiles.lastSaved(server, uuid) == null) {
                String back = previous != null ? previous : offlineUUID(username) + " " + lang.msgUuidCaseNote;
                source.sendSuccess(() -> Component.literal(LangConfig.format(lang.msgAdminUuidNoData, uuid, username, back)), false);
            }
        });
    }
}
