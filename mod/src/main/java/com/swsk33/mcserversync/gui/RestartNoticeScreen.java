package com.swsk33.mcserversync.gui;

import com.swsk33.mcserversync.sync.SyncService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class RestartNoticeScreen extends Screen {
    private final Screen parent;
    private final SyncService.SyncResult syncResult;

    public RestartNoticeScreen(Screen parent, SyncService.SyncResult syncResult) {
        super(Component.translatable("mc-server-sync.restart.title"));
        this.parent = parent;
        this.syncResult = syncResult;
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int buttonY = this.height / 2 + 34;

        addRenderableWidget(Button.builder(
                Component.translatable("mc-server-sync.restart.quit"),
                b -> Minecraft.getInstance().stop()
        ).bounds(centerX - 155, buttonY, 150, 20).build());

        addRenderableWidget(Button.builder(
                Component.translatable("mc-server-sync.restart.later"),
                b -> onClose()
        ).bounds(centerX + 5, buttonY, 150, 20).build());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        int centerX = this.width / 2;
        int centerY = this.height / 2;

        graphics.centeredText(this.font, this.title, centerX, centerY - 52, 0xFFFFAA00);

        Component body = Component.translatable("mc-server-sync.restart.body");
        graphics.textWithWordWrap(this.font, body, centerX - 150, centerY - 28, 300, 0xFFFFFFFF);

        if (syncResult != null && syncResult.summary() != null && !syncResult.summary().isEmpty()) {
            graphics.textWithWordWrap(
                    this.font,
                    Component.literal(syncResult.summary()),
                    centerX - 150,
                    centerY + 2,
                    300,
                    0xFF55FF55
            );
        }
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().gui.setScreen(this.parent);
    }
}
