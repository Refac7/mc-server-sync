package com.swsk33.mcserversync;

import com.swsk33.mcserversync.config.SyncConfig;
import com.swsk33.mcserversync.gui.RestartNoticeScreen;
import com.swsk33.mcserversync.sync.SyncService;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

public class McServerSyncClient implements ClientModInitializer {
    public static final String MOD_ID = "mc-server-sync";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final SyncService SYNC_SERVICE = new SyncService();
    private static volatile SyncService.SyncResult pendingRestartNotice;

    public static SyncService getSyncService() {
        return SYNC_SERVICE;
    }

    public static void notifyRestartRequired(SyncService.SyncResult result) {
        if (result != null && result.requiresRestart()) {
            pendingRestartNotice = result;
        }
    }

    @Override
    public void onInitializeClient() {
        SyncConfig config = SyncConfig.getInstance();

        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (screen instanceof TitleScreen && pendingRestartNotice != null) {
                SyncService.SyncResult notice = pendingRestartNotice;
                pendingRestartNotice = null;
                client.execute(() -> client.gui.setScreen(new RestartNoticeScreen(screen, notice)));
            }
        });

        ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
            if (config.autoSyncOnStartup) {
                LOGGER.info("Starting automatic mod sync check against {}", config.getBaseUrl());
                CompletableFuture.supplyAsync(() -> SYNC_SERVICE.runSync(config, null))
                        .thenAccept(result -> client.execute(() -> showStartupToast(client, result)));
            }
        });
    }

    private void showStartupToast(Minecraft client, SyncService.SyncResult result) {
        if (!result.success()) {
            LOGGER.warn("Startup sync finished with errors: {}", result.summary());
            return;
        }
        LOGGER.info("Startup sync check complete: {}", result.summary());
        if (result.requiresRestart()) {
            SystemToast.addOrUpdate(
                    client.gui.toastManager(),
                    SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
                    Component.translatable("mc-server-sync.toast.updated_title"),
                    Component.literal(result.summary() + " 请重启游戏以加载新模组!")
            );
            Screen current = client.gui.screen();
            if (current instanceof TitleScreen) {
                client.gui.setScreen(new RestartNoticeScreen(current, result));
            } else {
                pendingRestartNotice = result;
            }
        }
    }
}
