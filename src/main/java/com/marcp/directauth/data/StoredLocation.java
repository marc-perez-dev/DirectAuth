package com.marcp.directauth.data;

import com.marcp.directauth.mixin.ServerPlayerAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

public class StoredLocation {
    public String dimension;
    public double x, y, z;
    public float yRot, xRot;

    // Nuevos campos para el estado del jugador
    public float health;
    public int foodLevel;
    public float saturation;
    public int fireTicks;
    // Lo que llevaba caído (0 en ficheros de versiones anteriores, que no lo guardaban)
    public float fallDistance;
    // Reapareció en la jaula sin haberse identificado (murió antes de salir): su sitio no son estas
    // coordenadas (el spawn del mundo), sino su cama o su nexo, que no se tocan hasta que se
    // identifica. Una versión anterior no lo conoce y lo deja en las coordenadas.
    public boolean respawned;

    public StoredLocation(String dimension, double x, double y, double z, float yRot, float xRot,
                          float health, int foodLevel, float saturation, int fireTicks) {
        this.dimension = dimension;
        this.x = x;
        this.y = y;
        this.z = z;
        this.yRot = yRot;
        this.xRot = xRot;
        this.health = health;
        this.foodLevel = foodLevel;
        this.saturation = saturation;
        this.fireTicks = fireTicks;
    }

    public static StoredLocation fromPlayer(ServerPlayer player) {
        return fromPlayerAt(player, player.level().dimension().location().toString(),
            player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot());
    }

    /** El estado del jugador con otra posición (la real de un jugador escondido en el spawn, ver HiddenPositions). */
    public static StoredLocation fromPlayerAt(ServerPlayer player, String dimension, double x, double y, double z, float yRot, float xRot) {
        StoredLocation location = new StoredLocation(
            dimension, x, y, z, yRot, xRot,
            player.getHealth(),           // Guardar Vida
            player.getFoodData().getFoodLevel(), // Guardar Hambre
            player.getFoodData().getSaturationLevel(),
            player.getRemainingFireTicks() // Guardar Fuego
        );
        location.fallDistance = player.fallDistance;
        return location;
    }

    /** Un jugador que acaba de reaparecer en la jaula (ver {@link #respawned}). */
    public static StoredLocation respawnedInJail(ServerPlayer player) {
        StoredLocation location = fromPlayer(player);
        location.respawned = true;
        return location;
    }

    /** Lleva al jugador, ya autenticado, a su sitio: esta posición o, si reapareció en la jaula, su punto de reaparición. */
    public void restore(ServerPlayer player) {
        if (this.respawned) {
            sendToRespawnPoint(player);
        } else {
            teleportPlayer(player);
        }
    }

    /**
     * Con las reglas de vanilla (misma búsqueda que PlayerList.respawn en 1.20.1): el nexo necesita
     * carga y la gasta, y una cama o un nexo que ya no existe manda al spawn del mundo.
     */
    private static void sendToRespawnPoint(ServerPlayer player) {
        BlockPos respawnPos = player.getRespawnPosition();
        float respawnAngle = player.getRespawnAngle();
        ServerLevel respawnLevel = player.getServer().getLevel(player.getRespawnDimension());
        Optional<Vec3> respawn = respawnLevel != null && respawnPos != null
            ? Player.findRespawnPositionAndUseSpawnBlock(respawnLevel, respawnPos, respawnAngle, player.isRespawnForced(), false)
            : Optional.empty();
        if (respawn.isPresent()) {
            Vec3 pos = respawn.get();
            BlockState block = respawnLevel.getBlockState(respawnPos);
            float yRot = respawnAngle;
            if (block.is(BlockTags.BEDS) || block.is(Blocks.RESPAWN_ANCHOR)) {
                // Mirando hacia la cama / nexo, como vanilla
                Vec3 towards = Vec3.atBottomCenterOf(respawnPos).subtract(pos).normalize();
                yRot = (float) Mth.wrapDegrees(Mth.atan2(towards.z, towards.x) * (180F / Math.PI) - 90.0D);
            }
            player.teleportTo(respawnLevel, pos.x, pos.y, pos.z, yRot, 0.0F);
        } else {
            if (respawnLevel != null && respawnPos != null) {
                player.connection.send(new ClientboundGameEventPacket(ClientboundGameEventPacket.NO_RESPAWN_BLOCK_AVAILABLE, 0.0F));
            }
            // Spawn del mundo con la colocación de vanilla (radio de spawn, sin colisiones).
            // fudgeSpawnLocation solo mueve la entidad: primero se pasa al Overworld y al
            // final se teletransporta para sincronizar al cliente.
            ServerLevel overworld = player.getServer().overworld();
            if (player.level() != overworld) {
                BlockPos spawnPos = overworld.getSharedSpawnPos();
                player.teleportTo(overworld, spawnPos.getX() + 0.5, spawnPos.getY(), spawnPos.getZ() + 0.5, 0, 0);
            }
            ((ServerPlayerAccessor) player).callFudgeSpawnLocation(overworld);
            player.teleportTo(overworld, player.getX(), player.getY(), player.getZ(), 0, 0);
        }
    }

    private void teleportPlayer(ServerPlayer player) {
        ResourceKey<Level> dimKey = ResourceKey.create(Registries.DIMENSION, new ResourceLocation(this.dimension));
        ServerLevel targetLevel = player.getServer().getLevel(dimKey);

        if (targetLevel != null) {
            // 1. Restaurar posición
            player.teleportTo(targetLevel, this.x, this.y, this.z, this.yRot, this.xRot);

            // 2. Restaurar estado vital (Evita el exploit de regeneración)
            // Solo aplicamos si la salud es mayor a 0 para evitar bucles de muerte extraños,
            // aunque si murió debería haber respawneado limpio.
            if (this.health > 0) {
                player.setHealth(this.health);
            }
            player.getFoodData().setFoodLevel(this.foodLevel);
            player.getFoodData().setSaturation(this.saturation);

            // 3. Restaurar fuego (si se estaba quemando, se seguirá quemando; si no, el fuego que
            // le haya prendido algo en la jaula no se queda)
            player.setRemainingFireTicks(this.fireTicks);

            // 4. Restaurar la caída (si salió cayendo, sigue cayendo desde donde empezó)
            player.fallDistance = this.fallDistance;
        }
    }
}
