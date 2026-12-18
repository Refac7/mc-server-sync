package com.swsk33.mcserversync;

import com.swsk33.mcserversync.config.SyncConfig;
import com.swsk33.mcserversync.sync.PendingRemovalManager;
import com.swsk33.mcserversync.sync.SyncService;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

/**
 * Runs at the earliest Fabric preLaunch stage (before Minecraft window/resources load)
 * so mod sync runs in parallel with game startup and usually completes before TitleScreen appears.
 * Must not reference any net.minecraft.* classes.
 */
public class McServerSyncPreLaunch implements PreLaunchEntrypoint {
    private static final Logger LOGGER = LoggerFactory.getLogger("mc-server-sync");
    private static final SyncService SYNC_SERVICE = new SyncService();
    private static volatile CompletableFuture<SyncService.SyncResult> startupSyncFuture;

    public static SyncService getSyncService() {
        return SYNC_SERVICE;
    }

    public static CompletableFuture<SyncService.SyncResult> getStartupSyncFuture() {
        return startupSyncFuture;
    }

    @Override
    public void onPreLaunch() {
        PendingRemovalManager.processPendingNow();
        SyncConfig config = SyncConfig.getInstance();
        if (config.autoSyncOnStartup) {
            LOGGER.info("PreLaunch: starting early automatic mod sync check against {}", config.getBaseUrl());
            startupSyncFuture = CompletableFuture.supplyAsync(() -> SYNC_SERVICE.runSync(config, null));
        }
    }
}
