package com.swsk33.mcserversync;

import com.mojang.blaze3d.platform.InputConstants;
import com.swsk33.mcserversync.config.SyncConfig;
import com.swsk33.mcserversync.gui.RestartNoticeScreen;
import com.swsk33.mcserversync.gui.SyncConfigScreen;
import com.swsk33.mcserversync.sync.SyncService;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

public class McServerSyncClient implements ClientModInitializer {
    public static final String MOD_ID = "mc-server-sync";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final SyncService SYNC_SERVICE = new SyncService();
    private static KeyMapping openConfigKey;
    private static volatile SyncService.SyncResult pendingRestartNotice;

    public static void notifyRestartRequired(SyncService.SyncResult result) {
        if (result != null && result.requiresRestart()) {
            pendingRestartNotice = result;
        }
    }

    @Override
    public void onInitializeClient() {
        SyncConfig config = SyncConfig.getInstance();

        openConfigKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.mc-server-sync.open_config",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_F8,
                KeyMapping.Category.MISC
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openConfigKey.consumeClick()) {
                client.gui.setScreen(new SyncConfigScreen(client.gui.screen(), SYNC_SERVICE));
            }
        });

        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (screen instanceof TitleScreen || screen instanceof JoinMultiplayerScreen || screen instanceof PauseScreen) {
                addConfigButton(client, screen);
            }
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

    private void addConfigButton(Minecraft client, Screen screen) {
        int btnWidth = 72;
        int btnHeight = 20;
        int x = screen.width - btnWidth - 8;
        int y = 8;

        Button btn = Button.builder(
                Component.translatable("mc-server-sync.button.open"),
                b -> client.gui.setScreen(new SyncConfigScreen(screen, SYNC_SERVICE))
        ).bounds(x, y, btnWidth, btnHeight).build();

        Screens.getWidgets(screen).add(btn);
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
