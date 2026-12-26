package com.marcp.directauth.auth;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.commands.TwoFactorCommand;
import com.marcp.directauth.config.LangConfig;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public class ConfirmationManager {
    private static final Map<UUID, PendingAction> pendingActions = new ConcurrentHashMap<>();
    private static final long TIMEOUT_MS = 30000; // 30 segundos para confirmar
    /** Opción de una confirmación simple: {@code /directauth confirm} sin nada más. */
    private static final String CONFIRM = "";

    /**
     * Las acciones reciben el jugador que confirma (la entidad puede haber cambiado tras un respawn).
     * @param code si no es null, la confirmación exige un código de la verificación en dos pasos.
     */
    private record PendingAction(Map<String, Consumer<ServerPlayer>> options, long timestamp, CodeCheck code) {}

    /** Secreto con el que se comprueba el código de una confirmación (leído junto con la contraseña). */
    private record CodeCheck(String username, String secret) {}

    public static void requestConfirmation(ServerPlayer player, Consumer<ServerPlayer> action) {
        put(player, Map.of(CONFIRM, action), null);
        player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgConfirmRequest));
    }

    /**
     * Como {@link #requestConfirmation}, pero para una cuenta con verificación en dos pasos: se
     * confirma con {@code /directauth confirm <código>}. Así no basta con una sesión abierta y la
     * contraseña para borrar la cuenta o cambiarla.
     */
    public static void requestCodeConfirmation(ServerPlayer player, String username, String secret, Consumer<ServerPlayer> action) {
        put(player, Map.of(CONFIRM, action), new CodeCheck(username, secret));
        player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgConfirmCodeRequest));
    }

    /**
     * Deja al jugador elegir una opción con {@code /directauth confirm <opción>}. Quien llama le
     * explica las opciones.
     */
    public static void requestChoice(ServerPlayer player, Map<String, Consumer<ServerPlayer>> options) {
        put(player, new LinkedHashMap<>(options), null);
    }

    private static void put(ServerPlayer player, Map<String, Consumer<ServerPlayer>> options, CodeCheck code) {
        long now = System.currentTimeMillis();
        pendingActions.values().removeIf(pending -> now - pending.timestamp > TIMEOUT_MS);
        pendingActions.put(player.getUUID(), new PendingAction(options, now, code));
    }

    /** @param option la opción elegida, o null para una confirmación simple. */
    public static void confirm(ServerPlayer player, String option) {
        LangConfig lang = DirectAuth.getConfig().getLang();
        PendingAction pending = pendingActions.get(player.getUUID());

        if (pending == null) {
            player.sendSystemMessage(Component.literal(lang.errNoPendingAction));
            return;
        }

        if (System.currentTimeMillis() - pending.timestamp > TIMEOUT_MS) {
            pendingActions.remove(player.getUUID(), pending);
            player.sendSystemMessage(Component.literal(lang.msgActionExpired));
            return;
        }

        if (pending.code != null) {
            confirmWithCode(player, pending, option);
            return;
        }

        Consumer<ServerPlayer> action = pending.options.get(option == null ? CONFIRM : option.toLowerCase(Locale.ROOT));
        if (action == null) {
            // Sin consumirla: puede volver a intentarlo con una opción válida
            if (pending.options.containsKey(CONFIRM)) {
                player.sendSystemMessage(Component.literal(lang.msgConfirmRequest));
            } else {
                String choices = pending.options.keySet().stream().map(o -> LangConfig.format(lang.msgConfirmOption, o)).collect(Collectors.joining("§c, "));
                player.sendSystemMessage(Component.literal(LangConfig.format(lang.errChooseOption, choices)));
            }
            return;
        }

        if (!pendingActions.remove(player.getUUID(), pending)) return; // Otra confirmación se adelantó
        action.accept(player);
    }

    /**
     * Un código incorrecto o ya usado anula la acción: para volver a intentarlo hay que repetir el
     * comando con la contraseña, así que no se pueden probar códigos sin parar.
     */
    private static void confirmWithCode(ServerPlayer player, PendingAction pending, String option) {
        LangConfig lang = DirectAuth.getConfig().getLang();
        String code = Totp.normalize(option);
        if (code == null) {
            // Sin consumirla: le falta el código
            player.sendSystemMessage(Component.literal(lang.msgConfirmCodeRequest));
            return;
        }
        if (!pendingActions.remove(player.getUUID(), pending)) return; // Otra confirmación se adelantó
        // Además, mismo bloqueo y cooldown por cuenta e IP que las contraseñas: quien tiene la
        // contraseña podría repetir el comando y seguir probando códigos
        if (!TwoFactorCommand.beginCodeAttempt(player)) return;

        long step = Totp.matchingStep(pending.code.secret(), code, System.currentTimeMillis());
        if (step < 0) {
            TwoFactorCommand.codeFailed(player, lang.errTwoFactorWrongCodeSimple);
            return;
        }
        if (!AuthTasks.begin(player)) return;
        Consumer<ServerPlayer> action = pending.options.get(CONFIRM);
        AuthTasks.finish(player, DirectAuth.getDatabase().useTwoFactorCodeAsync(pending.code.username(), pending.code.secret(), step, null, null), (p, accepted) -> {
            if (!accepted) {
                TwoFactorCommand.codeFailed(p, DirectAuth.getConfig().getLang().errTwoFactorCodeUsed);
                return;
            }
            DirectAuth.getLoginManager().recordLoginResult(p, true);
            action.accept(p);
        });
    }

    /** Descarta la acción pendiente de un jugador (al desconectarse). */
    public static void cancel(ServerPlayer player) {
        pendingActions.remove(player.getUUID());
    }

    public static void clear() {
        pendingActions.clear();
    }
}
