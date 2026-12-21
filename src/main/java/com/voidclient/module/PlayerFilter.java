package com.voidclient.module;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.client.network.OtherClientPlayerEntity;
import net.minecraft.client.network.PlayerListEntry;
import net.minecraft.entity.Entity;

import java.util.UUID;
import java.util.regex.Pattern;

/** แยกผู้เล่นจริงออกจาก NPC / Fake Player (ใช้ร่วมกันทั้ง Player ESP และ Tracers) */
public final class PlayerFilter {
    /** ชื่อ Java ปกติ + prefix "." หรือ "*" ของผู้เล่น Bedrock (Geyser/Floodgate) */
    private static final Pattern NAME = Pattern.compile("[.*]?[A-Za-z0-9_]{1,16}");

    public static boolean isRealPlayer(Entity e) {
        // รับเฉพาะ "ผู้เล่นคนอื่นฝั่ง client" -> ตัดตัวเอง, Armor Stand, มอบ และ entity ฝั่ง server ออก
        if (!(e instanceof OtherClientPlayerEntity p)) return false;
        if (!p.isAlive() || p.isSpectator()) return false;

        ClientPlayNetworkHandler net = MinecraftClient.getInstance().getNetworkHandler();
        if (net == null) return false;

        UUID id = p.getUuid();
        if (id.version() == 2) return false; // Citizens NPC ใช้ UUID version 2
        if (!NAME.matcher(p.getName().getString()).matches()) return false;

        PlayerListEntry entry = net.getPlayerListEntry(id);
        if (entry == null) return false;
        // NPC หลายปลั๊กอินใส่ entry แบบไม่แสดงใน Tab (listed = false)
        return !PlayerTracers.tabOnly() || net.getListedPlayerListEntries().contains(entry);
    }

    private PlayerFilter() {}
}
