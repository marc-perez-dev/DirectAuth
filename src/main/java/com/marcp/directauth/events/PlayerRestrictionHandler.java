package com.marcp.directauth.events;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.network.JailTraffic;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundRemoveMobEffectPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.TriState;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.EntityInvulnerabilityCheckEvent;
import net.neoforged.neoforge.event.entity.EntityMountEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingHealEvent;
import net.neoforged.neoforge.event.entity.living.MobEffectEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.PlayerXpEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class PlayerRestrictionHandler {
    
    // Posición (y dimensión) en la que se mantiene quieto a cada jugador sin autenticar
    private record Anchor(ResourceKey<Level> dimension, Vec3 position) {}

    private static final Map<UUID, Anchor> anchorPositions = new ConcurrentHashMap<>();

    public static void removeAnchor(ServerPlayer player) {
        anchorPositions.remove(player.getUUID());
    }

    /** Olvida todas las anclas (al detenerse el servidor). */
    public static void clearAnchors() {
        anchorPositions.clear();
    }

    /** Levanta las restricciones de un jugador que acaba de autenticarse. */
    public static void release(ServerPlayer player) {
        removeAnchor(player);
        // Si entró escondido en el spawn, el login ya lo ha devuelto a su posición real: sus
        // guardados ya no tienen que escribirla por él
        HiddenPositions.forget(player);
        // El vehículo en el que salió, apartado mientras estaba sin autenticar (con la posición ya
        // restaurada, como en PlayerList.placeNewPlayer)
        JailedVehicles.restore(player);
        // Resincronizar HUD de efectos (limpiados al entrar en limbo)
        resyncEffectsToClient(player);
        // Pantallas y menús de otras mods aplazados, y lo que su cliente les envió en la jaula
        JailTraffic.release(player);
    }

    public static void hideEffectsFromClient(ServerPlayer player) {
        for (MobEffectInstance instance : player.getActiveEffects()) {
            player.connection.send(new ClientboundRemoveMobEffectPacket(player.getId(), instance.getEffect()));
        }
    }

    public static void resyncEffectsToClient(ServerPlayer player) {
        for (MobEffectInstance instance : player.getActiveEffects()) {
            player.connection.send(new ClientboundUpdateMobEffectPacket(player.getId(), instance, false));
        }
    }
    
    /**
     * true si la entidad es un jugador real que aún no se ha autenticado. Las FakePlayer
     * (máquinas de otros mods: deployers, miners...) nunca se autentican y no deben bloquearse.
     */
    public static boolean isRestricted(Object entity) {
        return entity instanceof ServerPlayer player
            && !(player instanceof FakePlayer)
            && DirectAuth.getLoginManager() != null
            && !DirectAuth.getLoginManager().isAuthenticated(player);
    }

    private boolean isNotAuth(Object entity) {
        return isRestricted(entity);
    }

    // --- NUEVO: Bloquear Regeneración de Salud ---
    @SubscribeEvent
    public void onEntityHeal(LivingHealEvent event) {
        if (isNotAuth(event.getEntity())) {
            event.setCanceled(true); // Nadie se cura sin contraseña
        }
    }

    // --- 1. Movimiento y Tick ---
    @SubscribeEvent
    public void onEntityTick(EntityTickEvent.Post event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            
            if (isNotAuth(player)) {
                // Solo el ancla: el timeout y el recordatorio van en onServerTick
                UUID uuid = player.getUUID();

                Anchor anchor = anchorPositions.computeIfAbsent(uuid,
                    id -> new Anchor(player.level().dimension(), player.position()));

                player.setDeltaMovement(Vec3.ZERO);
                // Volver al ancla no la pone a cero: con un hueco bajo el spawn, cada caída se
                // sumaría y lo mataría al tocar el suelo fuera de la jaula. La que traía está en su
                // StoredLocation.
                player.resetFallDistance();

                Vec3 pos = anchor.position();
                if (player.level().dimension() != anchor.dimension()) {
                    // Cambió de dimensión (portal, respawn...): devolverlo a la dimensión del ancla
                    ServerLevel anchorLevel = player.getServer().getLevel(anchor.dimension());
                    if (anchorLevel != null) {
                        player.teleportTo(anchorLevel, pos.x, pos.y, pos.z, player.getYRot(), player.getXRot());
                    }
                } else if (player.position().distanceToSqr(pos) > 2.25) {
                    player.teleportTo(pos.x, pos.y, pos.z);
                }
                
                // Removed player.clearFire() as fire ticks will be restored on authentication.
            } 
            else if (anchorPositions.containsKey(player.getUUID())) {
                anchorPositions.remove(player.getUUID());
            }
        }
    }

    /**
     * Timeout y recordatorio de todos los jugadores en la jaula, con el tick del servidor: un
     * jugador muerto sale del nivel tras la animación de muerte y deja de recibir EntityTickEvent
     * hasta que pulsa "Reaparecer", y aun así tiene que expulsarse (si no, cualquiera podría
     * quedarse en la pantalla de muerte de una cuenta ajena).
     */
    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        int ticks = server.getTickCount();
        // Verificar Timeout (Kick) cada 20 ticks (1 segundo) para no saturar
        if (ticks % 20 != 0) return;
        // Expulsar a un jugador lo quita de la lista: solo se copian ellos, normalmente ninguno
        List<ServerPlayer> jailed = null;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (isNotAuth(player)) {
                if (jailed == null) jailed = new ArrayList<>();
                jailed.add(player);
            }
        }
        if (jailed == null) return;
        for (ServerPlayer player : jailed) {
            if (player.hasDisconnected()) continue;
            if (DirectAuth.getLoginManager().hasTimedOut(player)) {
                player.connection.disconnect(Component.literal(DirectAuth.getConfig().getLang().msgTimeout));
            } else if (ticks % 100 == 0) {
                sendReminder(player);
            }
        }
    }

    private static void sendReminder(ServerPlayer player) {
        // Con la contraseña ya acertada, solo le falta el código de la app
        // ... o activar la verificación en dos pasos que exige twoFactor "everyone"
        String reminder = DirectAuth.getLoginManager().isAwaitingCode(player)
            ? DirectAuth.getConfig().getLang().msgTwoFactorReminder
            : DirectAuth.getLoginManager().isSetupRequired(player)
                ? DirectAuth.getConfig().getLang().msgTwoFactorSetupReminder
                : DirectAuth.getConfig().getLang().msgAuthReminder;
        player.displayClientMessage(Component.literal(reminder), true);
    }

    // --- (El resto de eventos se mantienen igual que en tu código original) ---
    
    @SubscribeEvent
    public void onBlockBreak(BlockEvent.BreakEvent event) {
        if (isNotAuth(event.getPlayer())) event.setCanceled(true);
    }

    @SubscribeEvent
    public void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (isNotAuth(event.getEntity())) event.setCanceled(true);
    }
    @SubscribeEvent
    public void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (isNotAuth(event.getEntity())) event.setCanceled(true);
    }
    @SubscribeEvent
    public void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (isNotAuth(event.getEntity())) event.setCanceled(true);
    }
    @SubscribeEvent
    public void onInteractEntity(PlayerInteractEvent.EntityInteract event) {
        if (isNotAuth(event.getEntity())) event.setCanceled(true);
    }
    @SubscribeEvent
    public void onInteractEntitySpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        // INTERACT_AT: lo usan p. ej. los armor stands para cambiar equipo
        if (isNotAuth(event.getEntity())) event.setCanceled(true);
    }
    @SubscribeEvent
    public void onMount(EntityMountEvent event) {
        if (event.isMounting() && isNotAuth(event.getEntityMounting())) event.setCanceled(true);
    }
    @SubscribeEvent
    public void onItemPickup(ItemEntityPickupEvent.Pre event) {
        if (isNotAuth(event.getPlayer())) event.setCanPickup(TriState.FALSE);
    }
    @SubscribeEvent
    public void onXpPickup(PlayerXpEvent.PickupXp event) {
        if (isNotAuth(event.getEntity())) event.setCanceled(true);
    }
    @SubscribeEvent
    public void onAttackEntity(AttackEntityEvent event) {
        if (isNotAuth(event.getEntity())) event.setCanceled(true);
    }
    /**
     * Un golpe se rechaza entero, antes de que la armadura pierda durabilidad: LivingEntity.hurt
     * devuelve false, así que el atacante tampoco le deja fuego ni efectos (ni retroceso).
     */
    @SubscribeEvent
    public void onHit(EntityInvulnerabilityCheckEvent event) {
        if (isNotAuth(event.getEntity())) event.setInvulnerable(true);
    }
    @SubscribeEvent
    public void onDamage(LivingDamageEvent.Pre event) {
        // Respaldo, por si otra mod hace daño sin pasar por la comprobación de arriba
        if (isNotAuth(event.getEntity())) event.setNewDamage(0);
    }
    /**
     * Los efectos dañinos que llegan sin golpe (pociones arrojadizas, nubes) tampoco se le quedan.
     * Los que ya tenía no pasan por aquí: se cargan con el jugador.
     */
    @SubscribeEvent
    public void onHarmfulEffect(MobEffectEvent.Applicable event) {
        if (event.getEffectInstance() != null
                && event.getEffectInstance().getEffect().value().getCategory() == MobEffectCategory.HARMFUL
                && isNotAuth(event.getEntity())) {
            event.setResult(MobEffectEvent.Applicable.Result.DO_NOT_APPLY);
        }
    }
    @SubscribeEvent
    public void onChat(ServerChatEvent event) {
        // Respaldo: el chat de un jugador en la jaula ya se descarta al llegar (JailPackets.dropChat).
        // Los comandos no pasan por aquí (van por CommandEvent), así que todo el chat se bloquea
        if (isNotAuth(event.getPlayer())) {
            event.setCanceled(true);
            event.getPlayer().sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgUseCommands));
        }
    }
    @SubscribeEvent
    public void onCommand(CommandEvent event) {
        if (event.getParseResults().getContext().getSource().getEntity() instanceof ServerPlayer player) {
            if (isNotAuth(player)) {
                String input = event.getParseResults().getReader().getString();
                String[] parts = input.trim().split(" ");
                String cmd = parts.length > 0 ? parts[0] : "";
                
                if (!cmd.equalsIgnoreCase("register") && 
                    !cmd.equalsIgnoreCase("login") &&
                    !cmd.equalsIgnoreCase("2fa") &&
                    !cmd.equalsIgnoreCase("online")) {
                    event.setCanceled(true);
                    player.sendSystemMessage(Component.literal(DirectAuth.getConfig().getLang().msgUseCommands));
                }
            }
        }
    }
}