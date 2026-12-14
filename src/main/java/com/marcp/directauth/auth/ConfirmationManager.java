package com.marcp.directauth.auth;

import com.marcp.directauth.DirectAuth;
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

    /** Las acciones reciben el jugador que confirma (la entidad puede haber cambiado tras un respawn). */
    private record PendingAction(Map<String, Consumer<ServerPlayer>> options, long timestamp) {}

    public static void requestConfirmation(ServerPlayer player, Consumer<ServerPlayer> action) {
        put(player, Map.of(CONFIRM, action));
        player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgConfirmRequest));
    }

    /**
     * Deja al jugador elegir una opción con {@code /directauth confirm <opción>}. Quien llama le
     * explica las opciones.
     */
    public static void requestChoice(ServerPlayer player, Map<String, Consumer<ServerPlayer>> options) {
        put(player, new LinkedHashMap<>(options));
    }

    private static void put(ServerPlayer player, Map<String, Consumer<ServerPlayer>> options) {
        long now = System.currentTimeMillis();
        pendingActions.values().removeIf(pending -> now - pending.timestamp > TIMEOUT_MS);
        pendingActions.put(player.getUUID(), new PendingAction(options, now));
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

    /** Descarta la acción pendiente de un jugador (al desconectarse). */
    public static void cancel(ServerPlayer player) {
        pendingActions.remove(player.getUUID());
    }

    public static void clear() {
        pendingActions.clear();
    }
}
