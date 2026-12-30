package com.marcp.directauth.data;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.mixin.StoredUserEntryAccessor;
import com.mojang.authlib.GameProfile;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.players.ServerOpList;
import net.minecraft.server.players.ServerOpListEntry;
import net.minecraft.server.players.StoredUserEntry;
import net.minecraft.server.players.StoredUserList;
import net.minecraft.server.players.UserBanList;
import net.minecraft.server.players.UserBanListEntry;
import net.minecraft.server.players.UserWhiteList;
import net.minecraft.server.players.UserWhiteListEntry;

import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * La lista blanca, los operadores y los baneos de vanilla van por UUID: cuando una cuenta pasa a
 * jugar con otra (/directauth uuid, o el jugador elegido en /online), sus entradas tienen que ir
 * con ella; si no, se queda fuera de la lista blanca, deja de ser operador o se libra de un baneo.
 * <p>
 * Una entrada es de la cuenta si lleva su nombre (sin mirar mayúsculas). Las que llevan otro nombre
 * son de otra persona, aunque estén en la UUID que la cuenta usa ahora o va a usar: ni se mueven, ni
 * se copian, ni se cambian. Vanilla solo admite una entrada por UUID, así que si la UUID nueva ya
 * tiene la de otra persona, la de la cuenta se queda donde estaba. Si las dos son de la cuenta,
 * queda la más fuerte.
 * <p>
 * Las entradas se mueven; un baneo se queda además en la UUID offline de su nombre, con la que
 * volvería a entrar si se borrara la cuenta. En un servidor en online-mode no se toca nada: allí la
 * UUID guardada en la cuenta no se usa. Todo en el hilo del servidor; vanilla guarda cada cambio en disco.
 */
public final class AccessLists {
    private AccessLists() {}

    /** Las entradas de la cuenta que ahora están en su UUID nueva. */
    public record Changed(boolean whitelist, boolean operator, boolean ban) {
        private static final Changed NONE = new Changed(false, false, false);

        public boolean any() {
            return whitelist || operator || ban;
        }

        private Changed or(Changed other) {
            return new Changed(whitelist || other.whitelist, operator || other.operator, ban || other.ban);
        }
    }

    /**
     * Un admin cambia la UUID con la que juega la cuenta.
     * @param previousUUID la UUID con la que jugaba, o null si no se sabe (nunca se guardó y no está
     *                 conectada): entonces era la offline de su nombre, con las mayúsculas con las
     *                 que esté en cada lista.
     */
    public static Changed move(MinecraftServer server, String username, String previousUUID, UUID next) {
        Changed changed = copy(server, username, previousUUID, next);
        remove(server, username, previousUUID, next);
        return changed;
    }

    /**
     * Mojang ha confirmado al dueño, que entra por primera vez con el jugador que eligió en /online.
     * Las entradas de la UUID anterior no se quitan hasta que la entrada termina y la elección se
     * guarda ({@link #leavePreviousPlayer}): si el login se rechaza ahora, no queda a medias.
     */
    public static void copyToChosenPlayer(MinecraftServer server, UserData user, GameProfile chosen) {
        String previous = user.getAccountUUID();
        if (previous == null) return;
        Changed changed = copy(server, chosen.getName(), previous, chosen.getId());
        if (changed.any()) {
            DirectAuth.LOGGER.info("DirectAuth: {} now plays with UUID {} (chosen in /online); copied from {}: whitelist={}, operator={}, ban={}",
                chosen.getName(), chosen.getId(), previous, changed.whitelist(), changed.operator(), changed.ban());
        }
    }

    /** La cuenta ya juega con el jugador elegido en /online: sus entradas dejan la UUID anterior. */
    public static void leavePreviousPlayer(MinecraftServer server, String username, String previousUUID, UUID current) {
        if (previousUUID != null) remove(server, username, previousUUID, current);
    }

    // --- Los dos pasos ---

    private static Changed copy(MinecraftServer server, String username, String previousUUID, UUID next) {
        if (server.usesAuthentication()) return Changed.NONE;
        PlayerList players = server.getPlayerList();
        Changed changed = Changed.NONE;
        for (UUID from : previousUUIDs(server, username, previousUUID, next)) {
            changed = changed.or(new Changed(
                copyWhitelist(server, players.getWhiteList(), username, from, next),
                copyOperator(server, players.getOps(), username, from, next),
                copyBan(server, players.getBans(), username, from, next)));
        }
        // El baneo que se quedó en su UUID offline (ver arriba): no se libra de él aunque en la UUID
        // anterior estuviera la entrada de otra persona
        for (UUID from : listedOffline(server, username, next)) {
            changed = changed.or(new Changed(false, false, copyBan(server, players.getBans(), username, from, next)));
        }
        return changed;
    }

    private static void remove(MinecraftServer server, String username, String previousUUID, UUID next) {
        if (server.usesAuthentication()) return;
        PlayerList players = server.getPlayerList();
        for (UUID from : previousUUIDs(server, username, previousUUID, next)) {
            removeMoved(players.getWhiteList(), username, from, next);
            removeMoved(players.getOps(), username, from, next);
            GameProfile banned = ownProfile(players.getBans().get(key(from)), username);
            if (banned != null && !from.equals(UUIDUtil.createOfflinePlayerUUID(banned.getName()))) {
                removeMoved(players.getBans(), username, from, next);
            }
        }
    }

    /** Solo si la cuenta ya tiene la suya en la UUID nueva: si no cupo, se queda donde estaba. */
    private static <V extends StoredUserEntry<GameProfile>> void removeMoved(StoredUserList<GameProfile, V> list, String username, UUID from, UUID next) {
        if (ownProfile(list.get(key(from)), username) != null && ownProfile(list.get(key(next)), username) != null) {
            list.remove(key(from));
        }
    }

    private static boolean copyWhitelist(MinecraftServer server, UserWhiteList list, String username, UUID from, UUID next) {
        GameProfile old = ownProfile(list.get(key(from)), username);
        UserWhiteListEntry there = list.get(key(next));
        if (old == null || isOfAnother(there, username)) return false;
        GameProfile profile = newProfile(server, old, next);
        if (there == null) list.add(new UserWhiteListEntry(profile));
        return true;
    }

    private static boolean copyOperator(MinecraftServer server, ServerOpList list, String username, UUID from, UUID next) {
        ServerOpListEntry op = list.get(key(from));
        GameProfile old = ownProfile(op, username);
        ServerOpListEntry there = list.get(key(next));
        if (old == null || isOfAnother(there, username)) return false;
        int level = there == null ? op.getLevel() : Math.max(op.getLevel(), there.getLevel());
        boolean bypass = op.getBypassesPlayerLimit() || (there != null && there.getBypassesPlayerLimit());
        list.add(new ServerOpListEntry(newProfile(server, old, next), level, bypass));
        return true;
    }

    private static boolean copyBan(MinecraftServer server, UserBanList list, String username, UUID from, UUID next) {
        UserBanListEntry ban = list.get(key(from));
        GameProfile old = ownProfile(ban, username);
        UserBanListEntry there = list.get(key(next));
        if (old == null || isOfAnother(there, username)) return false;
        GameProfile profile = newProfile(server, old, next);
        if (there == null || lastsLonger(ban.getExpires(), there.getExpires())) {
            list.add(new UserBanListEntry(profile, null, ban.getSource(), ban.getExpires(), ban.getReason()));
        }
        return true;
    }

    /** null = para siempre. */
    private static boolean lastsLonger(Date expires, Date other) {
        return other != null && (expires == null || expires.after(other));
    }

    // --- De quién es cada entrada ---

    /** El perfil de la entrada si lleva el nombre de la cuenta; null si no hay o es de otra persona. */
    private static GameProfile ownProfile(StoredUserEntry<GameProfile> entry, String username) {
        return entry != null && ((StoredUserEntryAccessor) entry).callGetUser() instanceof GameProfile profile
            && username.equalsIgnoreCase(profile.getName()) ? profile : null;
    }

    private static boolean isOfAnother(StoredUserEntry<GameProfile> entry, String username) {
        return entry != null && ownProfile(entry, username) == null;
    }

    /** Las listas buscan solo por la UUID. */
    private static GameProfile key(UUID uuid) {
        return new GameProfile(uuid, "");
    }

    private static GameProfile newProfile(MinecraftServer server, GameProfile old, UUID next) {
        GameProfile profile = new GameProfile(next, old.getName());
        // Para que /whitelist, /op y /pardon con su nombre encuentren la UUID nueva antes de que vuelva a entrar
        if (server.getProfileCache() != null) server.getProfileCache().add(profile);
        return profile;
    }

    private static List<UUID> previousUUIDs(MinecraftServer server, String username, String previousUUID, UUID next) {
        UUID previous = parse(previousUUID);
        if (previous == null) return listedOffline(server, username, next);
        return previous.equals(next) ? List.of() : List.of(previous);
    }

    /** Las UUID offline del nombre de la cuenta, con las mayúsculas con las que esté en las listas. */
    private static List<UUID> listedOffline(MinecraftServer server, String username, UUID next) {
        PlayerList players = server.getPlayerList();
        return Stream.of(players.getWhiteList().getUserList(), players.getOps().getUserList(), players.getBans().getUserList())
            .flatMap(Stream::of)
            .filter(username::equalsIgnoreCase)
            .map(UUIDUtil::createOfflinePlayerUUID)
            .filter(uuid -> !uuid.equals(next))
            .distinct()
            .toList();
    }

    private static UUID parse(String uuid) {
        try {
            return uuid == null ? null : UUID.fromString(uuid);
        } catch (IllegalArgumentException e) {
            return null; // Solo si se editó la DB a mano
        }
    }
}
