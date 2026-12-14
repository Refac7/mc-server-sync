package com.swsk33.mcserversync.compat;

import com.swsk33.mcserversync.McServerSyncClient;
import com.swsk33.mcserversync.gui.SyncConfigScreen;
import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

public class ModMenuIntegration implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return parent -> new SyncConfigScreen(parent, McServerSyncClient.getSyncService());
    }
}
