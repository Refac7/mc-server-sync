package com.swsk33.mcserversync.gui;

import com.swsk33.mcserversync.McServerSyncClient;
import com.swsk33.mcserversync.config.SyncConfig;
import com.swsk33.mcserversync.sync.SyncService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class SyncConfigScreen extends Screen {
    private final Screen parent;
    private final SyncConfig config;
    private final SyncService syncService;

    private int activeTab = 0; // 0 = Basic & Sync, 1 = API & Advanced
    private String statusMessage = "";
    private int statusColor = 0xFFAAAAAA;
    private volatile boolean busy = false;

    // Draft values preserved across tab switches & resize
    private String draftHost;
    private String draftPort;
    private boolean draftOnlyBothSide;
    private SyncConfig.SyncSourceMode draftSyncSourceMode;
    private boolean draftOnlyBothSideClient;
    private boolean draftRemoveExtra;
    private boolean draftSoftRemove;
    private boolean draftAutoSync;
    private SyncConfig.UnknownSidePolicy draftUnknownPolicy;
    private SyncConfig.ApiPriority draftApiPriority;
    private String draftCfKey;
    private String draftConcurrency;
    private String draftIgnoreNames;
    private String draftModFolder;

    private EditBox hostBox;
    private EditBox portBox;
    private EditBox cfKeyBox;
    private EditBox concurrencyBox;
    private EditBox ignoreNamesBox;
    private EditBox modFolderBox;

    private Button tabBasicBtn;
    private Button tabAdvancedBtn;
    private Button testConnBtn;
    private Button syncNowBtn;

    public SyncConfigScreen(Screen parent, SyncService syncService) {
        super(Component.translatable("mc-server-sync.screen.title"));
        this.parent = parent;
        this.config = SyncConfig.getInstance();
        this.syncService = syncService;
        loadDraftFromConfig();
    }

    private void loadDraftFromConfig() {
        this.draftHost = config.serverHost;
        this.draftPort = String.valueOf(config.serverPort);
        this.draftOnlyBothSide = config.onlySyncBothSideMods;
        this.draftSyncSourceMode = config.syncSourceMode;
        this.draftOnlyBothSideClient = config.onlySyncBothSideClientMods;
        this.draftRemoveExtra = config.removeExtraClientMods;
        this.draftSoftRemove = config.softRemove;
        this.draftAutoSync = config.autoSyncOnStartup;
        this.draftUnknownPolicy = config.unknownSidePolicy;
        this.draftApiPriority = config.apiPriority;
        this.draftCfKey = config.curseForgeApiKey;
        this.draftConcurrency = String.valueOf(config.fetchConcurrency);
        this.draftIgnoreNames = String.join(", ", config.ignoreFileNames);
        this.draftModFolder = config.modFolder;
    }

    private void captureCurrentEditBoxes() {
        if (hostBox != null) draftHost = hostBox.getValue();
        if (portBox != null) draftPort = portBox.getValue();
        if (cfKeyBox != null) draftCfKey = cfKeyBox.getValue();
        if (concurrencyBox != null) draftConcurrency = concurrencyBox.getValue();
        if (ignoreNamesBox != null) draftIgnoreNames = ignoreNamesBox.getValue();
        if (modFolderBox != null) draftModFolder = modFolderBox.getValue();
    }

    @Override
    protected void init() {
        clearWidgets();
        hostBox = null;
        portBox = null;
        cfKeyBox = null;
        concurrencyBox = null;
        ignoreNamesBox = null;
        modFolderBox = null;

        int centerX = this.width / 2;
        int tabWidth = 130;
        tabBasicBtn = addRenderableWidget(Button.builder(
                Component.translatable("mc-server-sync.tab.basic"),
                b -> switchTab(0)
        ).bounds(centerX - tabWidth - 4, 28, tabWidth, 20).build());
        tabAdvancedBtn = addRenderableWidget(Button.builder(
                Component.translatable("mc-server-sync.tab.advanced"),
                b -> switchTab(1)
        ).bounds(centerX + 4, 28, tabWidth, 20).build());

        tabBasicBtn.active = (activeTab != 0);
        tabAdvancedBtn.active = (activeTab != 1);

        int colLeft = centerX - 155;
        int colRight = centerX + 5;
        int fieldWidth = 150;
        int startY = 62;
        int rowStep = 26;

        if (activeTab == 0) {
            hostBox = new EditBox(this.font, colLeft, startY, fieldWidth, 20, Component.literal("Host"));
            hostBox.setMaxLength(255);
            hostBox.setValue(draftHost);
            addRenderableWidget(hostBox);

            portBox = new EditBox(this.font, colRight, startY, fieldWidth, 20, Component.literal("Port"));
            portBox.setMaxLength(6);
            portBox.setValue(draftPort);
            addRenderableWidget(portBox);

            int y = startY + rowStep + 6;
            addRenderableWidget(CycleButton.onOffBuilder(draftOnlyBothSide)
                    .create(colLeft, y, fieldWidth, 20,
                            Component.translatable("mc-server-sync.option.only_both"),
                            (btn, val) -> draftOnlyBothSide = val));

            addRenderableWidget(CycleButton.<SyncConfig.SyncSourceMode>builder(
                            v -> Component.translatable("mc-server-sync.source." + v.name().toLowerCase()),
                            draftSyncSourceMode)
                    .withValues(SyncConfig.SyncSourceMode.values())
                    .create(colRight, y, fieldWidth, 20,
                            Component.translatable("mc-server-sync.option.sync_source"),
                            (btn, val) -> draftSyncSourceMode = val));

            y += rowStep;
            addRenderableWidget(CycleButton.onOffBuilder(draftRemoveExtra)
                    .create(colLeft, y, fieldWidth, 20,
                            Component.translatable("mc-server-sync.option.remove_extra"),
                            (btn, val) -> draftRemoveExtra = val));

            addRenderableWidget(CycleButton.onOffBuilder(draftSoftRemove)
                    .create(colRight, y, fieldWidth, 20,
                            Component.translatable("mc-server-sync.option.soft_remove"),
                            (btn, val) -> draftSoftRemove = val));

            y += rowStep;
            addRenderableWidget(CycleButton.onOffBuilder(draftOnlyBothSideClient)
                    .create(colLeft, y, fieldWidth, 20,
                            Component.translatable("mc-server-sync.option.only_both_client"),
                            (btn, val) -> draftOnlyBothSideClient = val));

            addRenderableWidget(CycleButton.onOffBuilder(draftAutoSync)
                    .create(colRight, y, fieldWidth, 20,
                            Component.translatable("mc-server-sync.option.auto_sync"),
                            (btn, val) -> draftAutoSync = val));
        } else {
            addRenderableWidget(CycleButton.<SyncConfig.UnknownSidePolicy>builder(
                            v -> Component.translatable("mc-server-sync.policy." + v.name().toLowerCase()),
                            draftUnknownPolicy)
                    .withValues(SyncConfig.UnknownSidePolicy.values())
                    .create(colLeft, startY, fieldWidth, 20,
                            Component.translatable("mc-server-sync.option.unknown_policy"),
                            (btn, val) -> draftUnknownPolicy = val));

            addRenderableWidget(CycleButton.<SyncConfig.ApiPriority>builder(
                            v -> Component.translatable("mc-server-sync.api." + v.name().toLowerCase()),
                            draftApiPriority)
                    .withValues(SyncConfig.ApiPriority.values())
                    .create(colRight, startY, fieldWidth, 20,
                            Component.translatable("mc-server-sync.option.api_priority"),
                            (btn, val) -> draftApiPriority = val));

            int y = startY + rowStep + 10;
            cfKeyBox = new EditBox(this.font, colLeft, y, 220, 20, Component.literal("CurseForge API Key"));
            cfKeyBox.setMaxLength(256);
            cfKeyBox.setValue(draftCfKey);
            addRenderableWidget(cfKeyBox);

            concurrencyBox = new EditBox(this.font, colLeft + 230, y, 80, 20, Component.literal("Concurrency"));
            concurrencyBox.setMaxLength(3);
            concurrencyBox.setValue(draftConcurrency);
            addRenderableWidget(concurrencyBox);

            y += rowStep + 10;
            ignoreNamesBox = new EditBox(this.font, colLeft, y, 310, 20, Component.literal("Ignore File Names"));
            ignoreNamesBox.setMaxLength(1024);
            ignoreNamesBox.setValue(draftIgnoreNames);
            addRenderableWidget(ignoreNamesBox);

            y += rowStep + 10;
            modFolderBox = new EditBox(this.font, colLeft, y, 310, 20, Component.literal("Mod Folder"));
            modFolderBox.setMaxLength(512);
            modFolderBox.setValue(draftModFolder);
            addRenderableWidget(modFolderBox);
        }

        // Bottom action bar
        int bottomY = this.height - 52;
        testConnBtn = addRenderableWidget(Button.builder(
                Component.translatable("mc-server-sync.action.test_connection"),
                b -> onTestConnection()
        ).bounds(centerX - 155, bottomY, 100, 20).build());

        syncNowBtn = addRenderableWidget(Button.builder(
                Component.translatable("mc-server-sync.action.sync_now"),
                b -> onSyncNow()
        ).bounds(centerX - 50, bottomY, 100, 20).build());

        addRenderableWidget(Button.builder(
                Component.translatable("mc-server-sync.action.reset"),
                b -> onResetDefaults()
        ).bounds(centerX + 55, bottomY, 100, 20).build());

        int saveY = this.height - 28;
        addRenderableWidget(Button.builder(
                Component.translatable("mc-server-sync.action.save_done"),
                b -> {
                    applyDraftToConfig();
                    config.save();
                    onClose();
                }
        ).bounds(centerX - 155, saveY, 150, 20).build());

        addRenderableWidget(Button.builder(
                Component.translatable("gui.cancel"),
                b -> onClose()
        ).bounds(centerX + 5, saveY, 150, 20).build());

        updateBusyState();
    }

    private void switchTab(int newTab) {
        captureCurrentEditBoxes();
        this.activeTab = newTab;
        init();
    }

    private void applyDraftToConfig() {
        captureCurrentEditBoxes();
        config.serverHost = draftHost != null ? draftHost.trim() : "127.0.0.1";
        try {
            config.serverPort = Integer.parseInt(draftPort.trim());
        } catch (NumberFormatException ignored) {
            config.serverPort = 25566;
        }
        config.onlySyncBothSideMods = draftOnlyBothSide;
        config.syncSourceMode = draftSyncSourceMode;
        config.onlySyncBothSideClientMods = draftOnlyBothSideClient;
        config.removeExtraClientMods = draftRemoveExtra;
        config.softRemove = draftSoftRemove;
        config.autoSyncOnStartup = draftAutoSync;
        config.unknownSidePolicy = draftUnknownPolicy;
        config.apiPriority = draftApiPriority;
        config.curseForgeApiKey = draftCfKey != null ? draftCfKey.trim() : "";
        try {
            config.fetchConcurrency = Integer.parseInt(draftConcurrency.trim());
        } catch (NumberFormatException ignored) {
            config.fetchConcurrency = 3;
        }

        List<String> ignores = new ArrayList<>();
        if (draftIgnoreNames != null && !draftIgnoreNames.isBlank()) {
            for (String part : draftIgnoreNames.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    ignores.add(trimmed);
                }
            }
        }
        config.ignoreFileNames = ignores;
        config.modFolder = draftModFolder != null ? draftModFolder.trim() : "";
        config.sanitize();
    }

    private void onResetDefaults() {
        config.resetDefaults();
        loadDraftFromConfig();
        statusMessage = Component.translatable("mc-server-sync.status.reset").getString();
        statusColor = 0xFF55FF55;
        init();
    }

    private void onTestConnection() {
        if (busy) return;
        applyDraftToConfig();
        config.save();
        busy = true;
        updateBusyState();
        statusMessage = Component.translatable("mc-server-sync.status.testing").getString();
        statusColor = 0xFFFFFF55;

        CompletableFuture.supplyAsync(() -> syncService.pingServer(config))
                .thenAccept(res -> Minecraft.getInstance().execute(() -> {
                    busy = false;
                    updateBusyState();
                    List<ActionResultScreen.DetailLine> lines = new ArrayList<>();
                    lines.add(new ActionResultScreen.DetailLine("目标服务器: " + config.getBaseUrl(), 0xFFCCCCCC));
                    if (res.success()) {
                        statusMessage = "连接成功: " + res.message();
                        statusColor = 0xFF55FF55;
                        lines.add(new ActionResultScreen.DetailLine("连接状态: 成功 (" + res.message() + ")", 0xFF55FF55));
                        lines.add(new ActionResultScreen.DetailLine("同步服务端响应正常，可以执行模组同步。", 0xFFFFFFFF));
                        Minecraft.getInstance().gui.setScreen(new ActionResultScreen(
                                this,
                                Component.literal("连接测试成功"),
                                0xFF55FF55,
                                lines,
                                false
                        ));
                    } else {
                        statusMessage = "连接失败: " + res.message();
                        statusColor = 0xFFFF5555;
                        lines.add(new ActionResultScreen.DetailLine("连接状态: 失败", 0xFFFF5555));
                        lines.add(new ActionResultScreen.DetailLine("错误信息: " + res.message(), 0xFFFFAAAA));
                        lines.add(new ActionResultScreen.DetailLine("请检查服务端是否运行、地址/端口是否正确以及防火墙设置。", 0xFFCCCCCC));
                        Minecraft.getInstance().gui.setScreen(new ActionResultScreen(
                                this,
                                Component.literal("连接测试失败"),
                                0xFFFF5555,
                                lines,
                                false
                        ));
                    }
                }));
    }

    private void onSyncNow() {
        if (busy) return;
        applyDraftToConfig();
        config.save();
        busy = true;
        updateBusyState();
        statusMessage = "正在准备同步...";
        statusColor = 0xFFFFFF55;

        CompletableFuture.supplyAsync(() -> syncService.runSync(config, msg ->
                Minecraft.getInstance().execute(() -> statusMessage = msg)
        )).thenAccept(res -> Minecraft.getInstance().execute(() -> {
            busy = false;
            updateBusyState();
            List<ActionResultScreen.DetailLine> lines = new ArrayList<>();
            lines.add(new ActionResultScreen.DetailLine("目标服务器: " + config.getBaseUrl(), 0xFFCCCCCC));
            lines.add(new ActionResultScreen.DetailLine("本地模组目录: " + config.resolveModFolder(), 0xFFCCCCCC));
            lines.add(new ActionResultScreen.DetailLine("新增模组 (" + res.addedMods().size() + "): "
                    + (res.addedMods().isEmpty() ? "无" : String.join(", ", res.addedMods())), 0xFF55FF55));
            lines.add(new ActionResultScreen.DetailLine("更新模组 (" + res.updatedMods().size() + "): "
                    + (res.updatedMods().isEmpty() ? "无" : String.join(", ", res.updatedMods())), 0xFFFFFF55));
            lines.add(new ActionResultScreen.DetailLine("跳过非双端模组: " + res.skippedServerOnlyCount() + " 个", 0xFFAAAAAA));
            lines.add(new ActionResultScreen.DetailLine("保留本地多余模组: " + res.keptExtraCount() + " 个", 0xFFAAAAAA));
            lines.add(new ActionResultScreen.DetailLine("移除本地多余模组 (" + res.removedMods().size() + "): "
                    + (res.removedMods().isEmpty() ? "无" : String.join(", ", res.removedMods())), 0xFFFFFF55));
            if (res.deferredMods() != null && !res.deferredMods().isEmpty()) {
                lines.add(new ActionResultScreen.DetailLine("退出后自动清理 (" + res.deferredMods().size() + "): "
                        + String.join(", ", res.deferredMods()) + " (当前被游戏占用，退出游戏后将自动处理)", 0xFFFFAA00));
            }

            if (res.errors() != null && !res.errors().isEmpty()) {
                lines.add(new ActionResultScreen.DetailLine("错误详情:", 0xFFFF5555));
                for (String err : res.errors()) {
                    lines.add(new ActionResultScreen.DetailLine("- " + err, 0xFFFFAAAA));
                }
            }

            if (res.success()) {
                statusMessage = res.summary() + (res.requiresRestart() ? " (请重启游戏以生效!)" : "");
                statusColor = 0xFF55FF55;
                if (res.requiresRestart()) {
                    McServerSyncClient.notifyRestartRequired(res);
                    lines.add(new ActionResultScreen.DetailLine("模组列表已变更，需要重启 Minecraft 才能生效！", 0xFFFFAA00));
                } else {
                    lines.add(new ActionResultScreen.DetailLine("所有必需模组已处于最新状态，无需重启。", 0xFF55FF55));
                }
                Minecraft.getInstance().gui.setScreen(new ActionResultScreen(
                        this,
                        Component.literal("模组同步完成"),
                        0xFF55FF55,
                        lines,
                        res.requiresRestart()
                ));
            } else {
                statusMessage = res.summary();
                statusColor = 0xFFFF5555;
                Minecraft.getInstance().gui.setScreen(new ActionResultScreen(
                        this,
                        Component.literal("模组同步失败"),
                        0xFFFF5555,
                        lines,
                        false
                ));
            }
        }));
    }

    private void updateBusyState() {
        if (testConnBtn != null) testConnBtn.active = !busy;
        if (syncNowBtn != null) syncNowBtn.active = !busy;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        int centerX = this.width / 2;
        int colLeft = centerX - 155;
        int colRight = centerX + 5;

        graphics.centeredText(this.font, this.title, centerX, 10, 0xFFFFFFFF);

        if (activeTab == 0) {
            graphics.text(this.font, Component.translatable("mc-server-sync.label.host"), colLeft, 52, 0xFFCCCCCC);
            graphics.text(this.font, Component.translatable("mc-server-sync.label.port"), colRight, 52, 0xFFCCCCCC);
        } else {
            graphics.text(this.font, Component.translatable("mc-server-sync.label.cf_key"), colLeft, 88, 0xFFCCCCCC);
            graphics.text(this.font, Component.translatable("mc-server-sync.label.concurrency"), colLeft + 230, 88, 0xFFCCCCCC);
            graphics.text(this.font, Component.translatable("mc-server-sync.label.ignore_names"), colLeft, 124, 0xFFCCCCCC);
            graphics.text(this.font, Component.translatable("mc-server-sync.label.mod_folder"), colLeft, 160, 0xFFCCCCCC);
        }

        if (statusMessage != null && !statusMessage.isEmpty()) {
            graphics.centeredText(this.font, statusMessage, centerX, this.height - 68, statusColor);
        }
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().gui.setScreen(this.parent);
    }
}
