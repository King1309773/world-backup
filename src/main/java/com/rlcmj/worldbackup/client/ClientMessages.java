package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.config.WorldBackupConfig;
import com.rlcmj.worldbackup.core.BackupTrigger;
import net.minecraft.client.Minecraft;
import net.minecraft.util.text.TextComponentTranslation;

public final class ClientMessages {
    private ClientMessages() { }

    public static void send(String key, Object... arguments) {
        Minecraft minecraft = Minecraft.getMinecraft();
        minecraft.addScheduledTask(() -> deliver(minecraft, key, arguments));
    }

    public static void sendBackup(BackupTrigger trigger, String key, Object... arguments) {
        Minecraft minecraft = Minecraft.getMinecraft();
        minecraft.addScheduledTask(() -> {
            if (!ChatNoticePolicy.shouldSendToChat(WorldBackupConfig.chatNoticeMode,
                    WorldBackupConfig.showBackupProgress, trigger, key)) {
                return;
            }
            deliver(minecraft, key, arguments);
        });
    }

    private static void deliver(Minecraft minecraft, String key, Object... arguments) {
        if (minecraft.player == null) return;
        if ("worldbackup.error.timeout".equals(key)) {
            Object elapsed = arguments.length == 0 ? "0.0" : arguments[0];
            minecraft.player.sendMessage(new TextComponentTranslation(
                "worldbackup.message.failure", elapsed,
                new TextComponentTranslation("worldbackup.error.timeout")));
        } else {
            minecraft.player.sendMessage(new TextComponentTranslation(key, arguments));
        }
    }
}
