package com.marcp.directauth.auth;

import com.marcp.directauth.DirectAuth;
import com.marcp.directauth.qr.QrCode;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

/**
 * Enseña el QR de /2fa en un mapa que SOLO existe en el cliente del jugador: el servidor no crea
 * ni el mapa ni el objeto, y su inventario no cambia. Así no hay nada que perder si el servidor se
 * cae, ni un mapa con el secreto que se pueda tirar, guardar en un cofre o enseñar a otros. El
 * cliente lo pierde en cuanto el servidor le reenvía esa ranura (al cambiar su contenido, o con
 * {@link #hide}); /2fa lo vuelve a enseñar.
 */
public final class QrMap {
    private QrMap() {}

    // Los mapas reales se numeran desde 0: uno negativo no pisa ninguno en el cliente
    private static final int MAP_ID = -2_000_000_000;
    private static final int SIZE = 128;
    private static final byte WHITE = MapColor.SNOW.getPackedId(MapColor.Brightness.HIGH);
    private static final byte BLACK = MapColor.COLOR_BLACK.getPackedId(MapColor.Brightness.LOWEST);

    /** Pone el mapa en la mano del jugador (solo en su cliente). */
    public static void show(ServerPlayer player, String text) {
        // Corrección de errores baja: es una imagen en pantalla (nada la ensucia), y así cabe en
        // una versión más pequeña, con módulos de 2 píxeles en vez de 1
        QrCode qr = QrCode.encodeText(text, QrCode.Ecc.LOW);
        byte[] colors = render(qr);
        player.connection.send(new ClientboundMapItemDataPacket(MAP_ID, (byte) 0, true, null,
            new MapItemSavedData.MapPatch(0, 0, SIZE, SIZE, colors)));

        // 1.20.1 no tiene componentes: el id del mapa va en la etiqueta "map" (MapItem.getMapId), y
        // el nombre como nombre personalizado sin cursiva, que es como se ve el item_name de 1.21
        ItemStack map = new ItemStack(Items.FILLED_MAP);
        map.getOrCreateTag().putInt("map", MAP_ID);
        map.setHoverName(Component.literal(DirectAuth.getConfig().getLang().txtTwoFactorMapName)
            .withStyle(style -> style.withItalic(false)));
        int slot = player.getInventory().selected;
        player.connection.send(new ClientboundContainerSetSlotPacket(ClientboundContainerSetSlotPacket.PLAYER_INVENTORY, 0,
            slot, map));
        // Mientras lo mira, sin chat de jugadores que tape el mapa (MixinServerPlayerChat)
        DirectAuth.getLoginManager().startQrView(player, slot);
    }

    /**
     * true si es el mapa del QR. En creativo, el cliente envía al servidor el objeto que mueve en
     * su inventario: sin esto, el mapa pasaría a existir de verdad (MixinServerGamePacketListenerImpl).
     */
    public static boolean isQrMap(ItemStack stack) {
        Integer mapId = MapItem.getMapId(stack);
        return mapId != null && mapId == MAP_ID;
    }

    /** Devuelve al cliente lo que de verdad tiene en las ranuras de la barra rápida. */
    public static void hide(ServerPlayer player) {
        DirectAuth.getLoginManager().endQrView(player);
        for (int slot = 0; slot < 9; slot++) {
            player.connection.send(new ClientboundContainerSetSlotPacket(ClientboundContainerSetSlotPacket.PLAYER_INVENTORY, 0,
                slot, player.getInventory().getItem(slot).copy()));
        }
    }

    /** El QR centrado, con módulos de varios píxeles y un margen blanco (lo necesitan los lectores). */
    private static byte[] render(QrCode qr) {
        byte[] colors = new byte[SIZE * SIZE];
        java.util.Arrays.fill(colors, WHITE);
        // 4 módulos de margen a cada lado, como pide el estándar
        int scale = Math.max(1, SIZE / (qr.size + 8));
        int offset = (SIZE - qr.size * scale) / 2;
        for (int y = 0; y < qr.size; y++) {
            for (int x = 0; x < qr.size; x++) {
                if (!qr.getModule(x, y)) continue;
                for (int dy = 0; dy < scale; dy++) {
                    int row = (offset + y * scale + dy) * SIZE;
                    for (int dx = 0; dx < scale; dx++) {
                        colors[row + offset + x * scale + dx] = BLACK;
                    }
                }
            }
        }
        return colors;
    }
}
