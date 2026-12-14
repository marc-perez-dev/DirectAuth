package com.marcp.directauth.data;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Qué jugadores tiene guardados el mundo ({@code playerdata/<uuid>.dat}). Solo se lee: DirectAuth
 * nunca mueve ficheros de jugador entre UUIDs (ver AGENTS.md, "Online Mode and UUIDs").
 */
public final class PlayerFiles {
    private PlayerFiles() {}

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    public static Path playerDataDir(MinecraftServer server) {
        return server.getWorldPath(LevelResource.PLAYER_DATA_DIR);
    }

    /** Cuándo se guardó por última vez el jugador de esa UUID, o null si el mundo no lo tiene. Cualquier hilo. */
    public static Instant lastSaved(Path playerDataDir, String uuid) {
        try {
            return Files.getLastModifiedTime(playerDataDir.resolve(uuid + ".dat")).toInstant();
        } catch (IOException e) {
            return null;
        }
    }

    public static Instant lastSaved(MinecraftServer server, String uuid) {
        return lastSaved(playerDataDir(server), uuid);
    }

    public static String format(Instant instant) {
        return DATE.format(instant);
    }
}
