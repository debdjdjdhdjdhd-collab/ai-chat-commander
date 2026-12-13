package com.chaos.aibot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.GameMenuScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

import java.nio.file.Files;
import java.nio.file.Path;

public class AiBotClient implements ClientModInitializer {

    static final String DEFAULT_SKIN = "Claude-AI";
    static String currentSkin = DEFAULT_SKIN;

    private static final int SIZE = 24;

    @Override
    public void onInitializeClient() {
        loadSkin();

        // World join hote hi saved skin server ko bhejo
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> sendSkin());

        // Main menu (title screen) aur pause menu (Esc) dono par bot avatar button
        ScreenEvents.AFTER_INIT.register((client, screen, w, h) -> {
            if (!(screen instanceof TitleScreen) && !(screen instanceof GameMenuScreen)) return;

            int bx = 8;
            int by = h / 2 - SIZE / 2;

            ButtonWidget btn = ButtonWidget.builder(Text.empty(),
                    b -> client.setScreen(new SkinScreen(screen)))
                .dimensions(bx, by, SIZE, SIZE)
                .tooltip(Tooltip.of(Text.literal("Bot skin: " + currentSkin + " (click to change)")))
                .build();
            Screens.getButtons(screen).add(btn);

            ScreenEvents.afterRender(screen).register((s, ctx, mx, my, delta) -> drawRobot(ctx, bx, by));
        });
    }

    // ---------- skin save / load / send ----------

    private static Path skinFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("aibot-skin.txt");
    }

    private static void loadSkin() {
        try {
            Path p = skinFile();
            if (Files.exists(p)) {
                String s = Files.readString(p).trim();
                if (!s.isEmpty()) currentSkin = s;
            }
        } catch (Exception ignored) { }
    }

    private static void saveSkin() {
        try {
            Files.writeString(skinFile(), currentSkin);
        } catch (Exception ignored) { }
    }

    static void sendSkin() {
        try {
            if (ClientPlayNetworking.canSend(AiBot.SkinPayload.ID)) {
                ClientPlayNetworking.send(new AiBot.SkinPayload(currentSkin));
            }
        } catch (Exception ignored) { }
    }

    /** Chhota pixel-art robot, koi texture file nahi chahiye. */
    private static void drawRobot(DrawContext c, int bx, int by) {
        int x = bx + 4, y = by + 4;
        c.fill(x + 7, y,      x + 9,  y + 2,  0xFFB0B0B0); // antenna
        c.fill(x + 2, y + 2,  x + 14, y + 12, 0xFFD97757); // head
        c.fill(x + 4, y + 5,  x + 7,  y + 8,  0xFFFFFFFF); // left eye
        c.fill(x + 9, y + 5,  x + 12, y + 8,  0xFFFFFFFF); // right eye
        c.fill(x + 5, y + 6,  x + 6,  y + 7,  0xFF000000);
        c.fill(x + 10, y + 6, x + 11, y + 7,  0xFF000000);
        c.fill(x + 5, y + 10, x + 11, y + 11, 0xFF3A2A22); // mouth
        c.fill(x + 4, y + 12, x + 12, y + 15, 0xFF8A8A8A); // body
    }

    /** Skin name likhne wali screen. */
    static class SkinScreen extends Screen {
        private final Screen parent;
        private TextFieldWidget field;

        SkinScreen(Screen parent) {
            super(Text.literal("Bot Skin"));
            this.parent = parent;
        }

        @Override
        protected void init() {
            int cx = this.width / 2;
            int cy = this.height / 2;

            field = new TextFieldWidget(this.textRenderer, cx - 100, cy - 10, 200, 20, Text.literal("Skin name"));
            field.setMaxLength(32);
            field.setText(currentSkin);
            this.addDrawableChild(field);
            this.setInitialFocus(field);

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Save"), b -> save())
                .dimensions(cx - 100, cy + 18, 98, 20).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Default (" + DEFAULT_SKIN + ")"), b -> {
                field.setText(DEFAULT_SKIN);
                save();
            }).dimensions(cx + 2, cy + 18, 98, 20).build());
        }

        private void save() {
            String name = field.getText().trim();
            if (name.isEmpty()) name = DEFAULT_SKIN;
            currentSkin = name;
            saveSkin();      // main menu se bhi save ho jata hai
            sendSkin();      // agar world ke andar ho to turant bot ka skin badlo
            MinecraftClient.getInstance().setScreen(parent);
        }

        @Override
        public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
            super.render(ctx, mouseX, mouseY, delta);
            ctx.drawCenteredTextWithShadow(this.textRenderer, Text.literal("Bot ka skin (Minecraft username)"),
                this.width / 2, this.height / 2 - 30, 0xFFFFFFFF);
        }

        @Override
        public void close() {
            MinecraftClient.getInstance().setScreen(parent);
        }
    }
}
