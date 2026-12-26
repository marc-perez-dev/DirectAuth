package com.marcp.directauth.commands;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.auth.AuthTasks;
import com.marcp.directauth.auth.ConfirmationManager;
import com.marcp.directauth.auth.MojangAPI;
import com.marcp.directauth.config.LangConfig;
import com.marcp.directauth.data.PlayerFiles;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public class PremiumCommand {

    private enum Status { NOT_FOUND, ALREADY_PREMIUM, NEEDS_CONFIRMATION, WRONG_PASSWORD, MOJANG_UNAVAILABLE, NO_MOJANG_ACCOUNT, ENABLED, CHOOSE_PLAYER }

    /**
     * Con {@link Status#CHOOSE_PLAYER}: la UUID de Mojang, la que la cuenta usa ahora y cuándo se
     * guardó el jugador de la de Mojang.
     */
    private record Result(Status status, String onlineUUID, String currentUUID, Instant mojangSaved) {
        static CompletableFuture<Result> of(Status status) {
            return CompletableFuture.completedFuture(new Result(status, null, null, null));
        }
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("online")
            .executes(context -> execute(context, null))
            .then(Commands.argument("password", StringArgumentType.string())
                .executes(context -> execute(context, StringArgumentType.getString(context, "password")))
            )
        );
    }

    private static int execute(CommandContext<CommandSourceStack> context, String password) {
        if (!(context.getSource().getEntity() instanceof ServerPlayer player)) {
            context.getSource().sendFailure(Component.literal(DirectAuth.getConfig().getLang().errNotPlayer));
            return 0;
        }

        if (!DirectAuth.getLoginManager().isAuthenticated(player)) {
            player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().errNotAuthenticated));
            return 0;
        }

        if (!AuthTasks.begin(player)) return 0;

        String username = player.getGameProfile().getName();
        String currentUUID = player.getStringUUID();
        if (password != null) {
            player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgVerifying));
        }

        Path playerData = PlayerFiles.playerDataDir(player.getServer());

        CompletableFuture<Result> result = DirectAuth.getDatabase().getUserAsync(username).thenCompose(user -> {
            if (user == null) return Result.of(Status.NOT_FOUND);
            if (user.isPremium()) return Result.of(Status.ALREADY_PREMIUM);
            if (password == null) return Result.of(Status.NEEDS_CONFIRMATION);

            return DirectAuth.getLoginManager().verifyPasswordAsync(password, user.getPasswordHash()).thenCompose(check -> {
                if (!check.matches()) return Result.of(Status.WRONG_PASSWORD);
                return MojangAPI.getOnlineUUID(username).handle((uuid, error) -> {
                    if (error != null) {
                        DirectAuth.LOGGER.warn("DirectAuth: Error querying Mojang API for {}: {}", username, error.getMessage());
                        return Result.of(Status.MOJANG_UNAVAILABLE);
                    }
                    String onlineUUID = MojangAPI.formatUUID(uuid);
                    if (onlineUUID == null) return Result.of(Status.NO_MOJANG_ACCOUNT);
                    // La cuenta seguirá jugando con la UUID con la que juega (ver UserData)...
                    String playerUUID = user.getAccountUUID() != null ? user.getAccountUUID() : currentUUID;
                    // ...salvo que su cuenta de Minecraft ya tenga un jugador en este mundo (un mundo
                    // de un jugador subido al servidor, un servidor que estuvo en online-mode): que
                    // elija. /online no demuestra que sea el dueño de esa cuenta, así que ese jugador
                    // solo se le da cuando Mojang lo confirme al entrar (pendingPlayerUUID).
                    if (!playerUUID.equalsIgnoreCase(onlineUUID)) {
                        Instant mojangSaved = PlayerFiles.lastSaved(playerData, onlineUUID);
                        if (mojangSaved != null) {
                            return CompletableFuture.completedFuture(new Result(Status.CHOOSE_PLAYER, onlineUUID, playerUUID, mojangSaved));
                        }
                    }
                    return DirectAuth.getDatabase().setOnlineModeAsync(username, true, onlineUUID, playerUUID)
                        .thenApply(updated -> new Result(updated ? Status.ENABLED : Status.NOT_FOUND, null, null, null));
                }).thenCompose(status -> status);
            });
        });

        AuthTasks.finish(player, result, PremiumCommand::onResult);
        return 1;
    }

    private static void onResult(ServerPlayer player, Result result) {
        var lang = DirectAuth.getConfig().getLang();
        switch (result.status()) {
            case NOT_FOUND -> player.sendSystemMessage(Component.literal(lang.errUserNotFound));
            case ALREADY_PREMIUM -> player.sendSystemMessage(Component.literal(lang.msgAlreadyPremium));
            case NEEDS_CONFIRMATION -> {
                player.sendSystemMessage(Component.literal(lang.msgOnlineModeKeepsData));
                player.sendSystemMessage(Component.literal(lang.msgPremiumWarning));
            }
            case WRONG_PASSWORD -> player.sendSystemMessage(Component.literal(lang.errWrongPasswordSimple));
            case MOJANG_UNAVAILABLE -> player.sendSystemMessage(Component.literal(lang.errMojangUnavailable));
            case NO_MOJANG_ACCOUNT -> {
                player.sendSystemMessage(Component.literal(lang.errMojangNotFound));
                player.sendSystemMessage(Component.literal(lang.msgMojangHint));
            }
            // Sigue jugando: no cambia nada hasta su próxima entrada, ya con Mojang
            case ENABLED -> player.sendSystemMessage(Component.literal(lang.msgPremiumEnabled));
            case CHOOSE_PLAYER -> askWhichPlayer(player, result);
        }
    }

    /** Pregunta con qué jugador seguirá la cuenta; el Modo Online se activa al elegir. */
    private static void askWhichPlayer(ServerPlayer player, Result result) {
        var lang = DirectAuth.getConfig().getLang();
        Map<String, Consumer<ServerPlayer>> options = new LinkedHashMap<>();
        // El de Mojang queda pendiente hasta que Mojang confirme al dueño al entrar (ver UserData)
        options.put("mojang", p -> enable(p, options, result.onlineUUID(), result.currentUUID(), result.onlineUUID()));
        options.put("current", p -> enable(p, options, result.onlineUUID(), result.currentUUID(), null));
        ConfirmationManager.requestChoice(player, options);

        player.sendSystemMessage(Component.literal(LangConfig.format(lang.msgOnlineChoice, PlayerFiles.format(result.mojangSaved()))));
        player.sendSystemMessage(button(lang.btnOnlineChoiceMojang, "/directauth confirm mojang")
            .append(Component.literal(" "))
            .append(button(lang.btnOnlineChoiceCurrent, "/directauth confirm current")));
        player.sendSystemMessage(Component.literal(lang.msgOnlineChoiceHint));
    }

    private static MutableComponent button(String text, String command) {
        return Component.literal(text).withStyle(style -> style
            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command))
            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(command))));
    }

    private static void enable(ServerPlayer player, Map<String, Consumer<ServerPlayer>> options, String onlineUUID, String playerUUID, String pendingUUID) {
        if (!AuthTasks.begin(player)) {
            ConfirmationManager.requestChoice(player, options); // Que pueda volver a elegir
            return;
        }
        String username = player.getGameProfile().getName();
        AuthTasks.finish(player, DirectAuth.getDatabase().enableOnlineModeAsync(username, onlineUUID, playerUUID, pendingUUID), (current, change) -> {
            var lang = DirectAuth.getConfig().getLang();
            switch (change.status()) {
                case NOT_FOUND -> current.sendSystemMessage(Component.literal(lang.errUserNotFound));
                case ALREADY_PREMIUM -> current.sendSystemMessage(Component.literal(lang.msgAlreadyPremium));
                case IN_USE -> current.sendSystemMessage(Component.literal(LangConfig.format(lang.errOnlineUuidInUse, change.usedBy())));
                case UPDATED -> {
                    if (pendingUUID == null) {
                        current.sendSystemMessage(Component.literal(lang.msgPremiumEnabled));
                        return;
                    }
                    // Al volver a entrar, con Mojang, jugará con otra UUID: como tras /directauth uuid,
                    // lo que hiciera conectado se guardaría en el jugador que deja. Que vuelva a entrar
                    // (revokeAccountAccess también descarta la cuenta pre-cargada de una entrada a medias).
                    AuthTasks.revokeAccountAccess(current.getServer(), username, null, lang.msgOnlineMojangPlayerKick);
                }
            }
        });
    }
}
