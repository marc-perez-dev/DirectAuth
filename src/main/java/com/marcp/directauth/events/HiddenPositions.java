package com.marcp.directauth.events;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.auth.AutoLogin;
import com.marcp.directauth.data.StoredLocation;
import com.mojang.serialization.Dynamic;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.Connection;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Un jugador que vuelve y va a esperar en la jaula entra ya en el spawn del Overworld: vanilla le
 * envía en PlayerList.placeNewPlayer la dimensión (paquete de login), sus coordenadas exactas y las
 * entidades de alrededor antes de que ningún evento pueda moverlo, y así no las recibe quien entra
 * con su nombre sin contraseña. Al cargarlo (MixinPlayerList, justo después de PlayerList.load) se
 * mueve al spawn y se cambia la dimensión del fichero cargado; la posición real se guarda aquí.
 * <p>
 * Ciclo de vida como el de JailedVehicles: cada vez que se guarda el jugador en disco mientras está
 * escondido se vuelve a escribir la posición real (MixinServerPlayerSave, solo dentro de
 * PlayerList.save), así que el autoguardado, la desconexión, un cierre inesperado, desinstalar
 * DirectAuth o volver a una versión anterior dejan su fichero con la posición real. Se olvida al
 * final de PlayerList.remove, al detenerse el servidor, al reaparecer, al cambiar de dimensión si
 * se escondió desde otra (dimensionLeft) y al autenticarse (PlayerRestrictionHandler.release).
 * ConnectionHandler la guarda en PositionManager al entrar,
 * como antes guardaba la posición desde la que lo llevaba al spawn, y los logins la restauran.
 * <p>
 * No se esconde a quien va a entrar solo (sesión de gracia, Mojang: ver AutoLogin), ni al dueño de
 * una partida local, ni a quien nunca ha jugado (no tiene posición que ocultar, y así las mods que
 * lo mueven en su primera entrada siguen funcionando). LastDeathLocation no se toca: la brújula de
 * recuperación tiene que funcionar como en vanilla.
 */
public final class HiddenPositions {

    /**
     * Posición real de un jugador escondido. Las etiquetas originales del fichero se guardan para
     * volver a escribirlas tal cual; las coordenadas, para PositionManager.
     * @param hiddenAt dónde se le puso (para saber si otra mod lo ha movido después).
     */
    private record Real(ResourceKey<Level> dimension, double x, double y, double z, float yRot, float xRot,
                        Vec3 hiddenAt, Tag dimensionTag, Tag posTag, Tag rotationTag) {}

    private static final String DIMENSION = "Dimension";
    private static final String POS = "Pos";
    private static final String ROTATION = "Rotation";

    // Si otra mod lo movió más que esto desde el spawn antes de que DirectAuth lo procese, su sitio
    // es ese (como cuando DirectAuth aún no lo escondía); el ancla de la jaula lo deja a menos de 1,5
    private static final double MOVED_BY_OTHERS_SQR = 4.0;

    private static final Map<UUID, Real> hidden = new ConcurrentHashMap<>();

    // Jugadores conectados que entraron con un fichero guardado (ver hasPlayedBefore)
    private static final Set<UUID> loadedFromFile = ConcurrentHashMap.newKeySet();

    // Mayor que 0 mientras PlayerList.save escribe un jugador en disco (PlayerDataStorage.save, en ese
    // hilo). Otros guardados (p. ej. /data get entity) muestran dónde está de verdad la entidad: el spawn.
    private static final ThreadLocal<int[]> savingToDisk = ThreadLocal.withInitial(() -> new int[1]);

    private HiddenPositions() {
    }

    /** PlayerList.placeNewPlayer ha buscado el fichero del jugador: apunta si lo tenía. */
    public static void onLookup(ServerPlayer player, boolean hasFile) {
        if (hasFile) {
            loadedFromFile.add(player.getUUID());
        } else {
            loadedFromFile.remove(player.getUUID());
        }
    }

    /**
     * true si el jugador ha jugado antes en este mundo: entró con un fichero guardado. No vale el
     * tiempo de juego, que está en otro fichero (stats) y puede faltar (un jugador traído de otro
     * mundo) o haberse borrado: su posición real quedaría a la vista. Hasta que sale.
     */
    public static boolean hasPlayedBefore(ServerPlayer player) {
        return loadedFromFile.contains(player.getUUID());
    }

    /**
     * PlayerList.placeNewPlayer, recién cargado el fichero del jugador ({@code playerTag}, el que
     * placeNewPlayer va a leer) y antes de que se le envíe nada: lo esconde si va a esperar en la jaula.
     */
    public static void onLoad(ServerPlayer player, Connection connection, CompoundTag playerTag) {
        if (DirectAuth.getLoginManager() == null || DirectAuth.getConfig() == null) return;
        // El dueño de un mundo integrado nunca va a la jaula. Un invitado LAN con su nombre recibe
        // de vanilla su perfil y el jugador de level.dat (el mismo objeto que el servidor vuelve a
        // escribir si el dueño no está): no se toca; ConnectionHandler lo lleva al spawn como antes.
        if (player.getServer().isSingleplayerOwner(player.getGameProfile())) return;
        if (AutoLogin.skipsJail(player, connection)) return;
        hide(player, playerTag);
    }

    private static void hide(ServerPlayer player, CompoundTag playerTag) {
        MinecraftServer server = player.getServer();
        // La dimensión como la resuelve placeNewPlayer: si ya no existe, el Overworld con las mismas
        // coordenadas (y ahí lo devuelve el login, como antes)
        Tag dimensionTag = playerTag.get(DIMENSION);
        ResourceKey<Level> dimension = dimensionTag == null ? Level.OVERWORLD
            : DimensionType.parseLegacy(new Dynamic<>(NbtOps.INSTANCE, dimensionTag)).result().orElse(Level.OVERWORLD);
        if (server.getLevel(dimension) == null) dimension = Level.OVERWORLD;

        // Mismo destino que el teletransporte al spawn que ConnectionHandler hacía al entrar
        ServerLevel overworld = server.overworld();
        BlockPos spawn = overworld.getSharedSpawnPos();
        Vec3 hiddenAt = new Vec3(spawn.getX() + 0.5, spawn.getY(), spawn.getZ() + 0.5);

        Real real = new Real(dimension, player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot(),
            hiddenAt, copy(dimensionTag), copy(playerTag.get(POS)), copy(playerTag.get(ROTATION)));
        hidden.put(player.getUUID(), real);

        player.moveTo(hiddenAt.x, hiddenAt.y, hiddenAt.z, 0, 0);
        playerTag.putString(DIMENSION, Level.OVERWORLD.location().toString());

        // El "logged in ... at (x, y, z)" de vanilla dirá el spawn: la posición real, solo en el log
        DirectAuth.LOGGER.info("DirectAuth: {} joined hidden at spawn; real position {} {} {} {}",
            player.getGameProfile().getName(), dimension.location(), real.x(), real.y(), real.z());
    }

    private static Tag copy(Tag tag) {
        return tag == null ? null : tag.copy();
    }

    /**
     * Su posición real (con su salud, hambre y fuego de ahora) para PositionManager, o null si no
     * se le escondió. Si otra mod lo ha movido desde el spawn antes de que DirectAuth lo procesara
     * (una mod que lleva a todos a un sitio al entrar), su sitio es ese: se olvida la posición
     * escondida y devuelve null, y ConnectionHandler lo trata como a quien no se escondió.
     */
    public static StoredLocation realLocation(ServerPlayer player) {
        Real real = hidden.get(player.getUUID());
        if (real == null) return null;
        if (player.level().dimension() != Level.OVERWORLD || player.position().distanceToSqr(real.hiddenAt()) > MOVED_BY_OTHERS_SQR) {
            hidden.remove(player.getUUID(), real);
            return null;
        }
        return StoredLocation.fromPlayerAt(player, real.dimension().location().toString(),
            real.x(), real.y(), real.z(), real.yRot(), real.xRot());
    }

    /**
     * De qué dimensión sale un jugador que cambia a otra ({@code from}, donde está la entidad), para
     * las demás mods. A quien se escondió lejos del Overworld nadie le anunció que venía al spawn:
     * las mods que guardan algo por dimensión (un inventario en cada una) lo siguen teniendo en la
     * suya, y es lo que lleva encima. Si se les dijera que sale del Overworld, guardarían esas cosas
     * como las del Overworld y le darían otras. Así, al volver a su sitio con el login, para ellas no
     * ha cambiado de dimensión.
     * Desde este cambio, anunciado, ya está donde está la entidad: deja de estar escondido, y en
     * disco se guarda dónde está de verdad (su sitio sigue en PositionManager).
     */
    public static ResourceKey<Level> dimensionLeft(ServerPlayer player, ResourceKey<Level> from) {
        Real real = hidden.get(player.getUUID());
        if (real == null || real.dimension() == Level.OVERWORLD) return from;
        hidden.remove(player.getUUID(), real);
        return real.dimension();
    }

    /** true si un jugador escondido lejos del Overworld va a la dimensión en la que, para las demás mods, ya está. */
    public static boolean isReturning(ServerPlayer player, ResourceKey<Level> to) {
        Real real = hidden.get(player.getUUID());
        return real != null && real.dimension() != Level.OVERWORLD && real.dimension() == to;
    }

    /**
     * Principio y final de un guardado en disco del jugador (la llamada a PlayerDataStorage.save
     * dentro de PlayerList.save, MixinPlayerList): solo ahí se escribe la posición real. En 1.20.1
     * no hay MixinExtras (@WrapMethod con try/finally), así que van en dos inyecciones, justo antes
     * y justo después de esa llamada. PlayerDataStorage.save captura cualquier Exception, así que
     * el final siempre llega; el resto de PlayerList.save sí puede lanzar (PlayerAdvancements.save
     * deja escapar una JsonIOException) y por eso queda fuera de la marca.
     */
    public static void beginDiskSave() {
        savingToDisk.get()[0]++;
    }

    public static void endDiskSave() {
        int[] depth = savingToDisk.get();
        if (depth[0] > 0) depth[0]--;
    }

    /** Al final de ServerPlayer.addAdditionalSaveData: en disco queda la posición real, no el spawn. */
    public static void writeBack(ServerPlayer player, CompoundTag playerTag) {
        if (hidden.isEmpty() || savingToDisk.get()[0] == 0) return;
        Real real = hidden.get(player.getUUID());
        if (real == null) return;
        if (real.dimensionTag() != null) playerTag.put(DIMENSION, real.dimensionTag().copy());
        if (real.posTag() != null) playerTag.put(POS, real.posTag().copy());
        if (real.rotationTag() != null) playerTag.put(ROTATION, real.rotationTag().copy());
    }

    /**
     * Ya no hace falta: se autenticó (la posición real está en PositionManager y el login ya lo
     * devolvió a ella), reapareció (su sitio es ahora donde reaparece) o salió (PlayerList.remove,
     * después de guardarlo).
     */
    public static void forget(ServerPlayer player) {
        hidden.remove(player.getUUID());
    }

    /** El jugador ha salido (al final de PlayerList.remove, ya guardado). */
    public static void onRemoved(ServerPlayer player) {
        forget(player);
        loadedFromFile.remove(player.getUUID());
    }

    /** Al detenerse el servidor. */
    public static void clear() {
        hidden.clear();
        loadedFromFile.clear();
    }
}
