package com.swsk33.mcserversync.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;

public class ActionResultScreen extends Screen {
    public record DetailLine(String text, int color) {
    }

    private final Screen parent;
    private final int titleColor;
    private final List<DetailLine> lines;
    private final boolean showQuitButton;

    public ActionResultScreen(Screen parent, Component title, int titleColor, List<DetailLine> lines, boolean showQuitButton) {
        super(title);
        this.parent = parent;
        this.titleColor = titleColor;
        this.lines = lines != null ? lines : List.of();
        this.showQuitButton = showQuitButton;
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int buttonY = this.height - 36;

        if (showQuitButton) {
            addRenderableWidget(Button.builder(
                    Component.translatable("mc-server-sync.restart.quit"),
                    b -> Minecraft.getInstance().stop()
            ).bounds(centerX - 155, buttonY, 150, 20).build());

            addRenderableWidget(Button.builder(
                    Component.translatable("gui.ok"),
                    b -> onClose()
            ).bounds(centerX + 5, buttonY, 150, 20).build());
        } else {
            addRenderableWidget(Button.builder(
                    Component.translatable("gui.ok"),
                    b -> onClose()
            ).bounds(centerX - 75, buttonY, 150, 20).build());
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        int centerX = this.width / 2;
        int leftX = Math.max(20, centerX - 180);
        int maxWidth = Math.min(360, this.width - 40);

        graphics.centeredText(this.font, this.title, centerX, 24, titleColor);

        int y = 52;
        int maxY = this.height - 50;
        for (DetailLine line : lines) {
            if (y > maxY) {
                graphics.text(this.font, "...", leftX, y - 10, 0xFFAAAAAA);
                break;
            }
            Component comp = Component.literal(line.text());
            int height = this.font.wordWrapHeight(comp, maxWidth);
            graphics.textWithWordWrap(this.font, comp, leftX, y, maxWidth, line.color());
            y += height + 6;
        }
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().gui.setScreen(this.parent);
    }
}
