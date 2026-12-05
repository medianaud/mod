package dev.payalert;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.Holder;
import net.minecraft.sounds.SoundEvent;
import org.lwjgl.glfw.GLFW;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.Properties;
import java.util.concurrent.CompletionStage;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Random;

public class PayAlert implements ClientModInitializer {
    // Tiers: 0 card only, 1 = 100M, 2 = 1B, 3 = 10B, 4 = 100B, 5 = 1T
    private static final float[] HITS = {0f, 3.2f, 3.0f, 3.2f, 3.5f, 5.0f};
    private static final float[] ENDS = {4f, 7f, 7f, 7.5f, 8f, 11f};
    private static final int[] SMALL = {0, 0, 0, 16, 0, 24};
    private float hit, end = 4f;
    private int smallPlayed, echoes;

    // total received per player, saved between restarts
    private final Map<String, Double> totals = new LinkedHashMap<>();

    // settings
    private static final String[] CHAOS = {"1x", "10x", "100x", "1000x"};
    private int chaos = 0;
    private float volume = 1f;
    private boolean jailOn = true, chatOn = true;
    private KeyMapping menuKey;

    // live
    private boolean liveOn;
    private double liveTotal;
    private long liveStart;
    private WebSocket socket;
    private boolean connecting;
    private final ArrayDeque<String> chat = new ArrayDeque<>();
    private long chatAt, jailUntil, roseAt, galaxyAt, heartsAt, bannerAt;
    private int likeCount;
    private String banner = "", jailBy = "", roseBy = "", galaxyBy = "";

    // auction
    private ItemStack auctionItem;
    private double minBid;
    private long auctionEnd, soldAt;
    private final Map<String, Double> bids = new LinkedHashMap<>();

    // wheel
    private long wheelStart;
    private float wheelTarget;
    private boolean wheelWin;
    private boolean openAuctionMenu, openMainMenu;
    private boolean effectsOn = true;

    private final ArrayDeque<PayParser.Payment> queue = new ArrayDeque<>();
    private PayParser.Payment current;
    private int tier;
    private long start;
    private boolean boomed;

    @Override
    public void onInitializeClient() {
        load();
        loadSettings();
        menuKey = KeyBindingHelper.registerKeyBinding(new KeyMapping("key.donutpayalert.menu",
                InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyMapping.Category.MISC));
        ClientTickEvents.START_CLIENT_TICK.register(this::jailTick);
        liveCommands();
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (overlay) return;
            ServerData server = Minecraft.getInstance().getCurrentServer();
            if (server == null || !server.ip.toLowerCase(Locale.ROOT).contains("donutsmp")) return;
            PayParser.Payment payment = PayParser.parse(message.getString());
            if (payment != null) Minecraft.getInstance().execute(() -> received(payment, false));
        });

        // /paytest 1m, /paytest 10m, /paytest 100m, /paytest 1b
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                ClientCommandManager.literal("paytest").then(
                        ClientCommandManager.argument("amount", StringArgumentType.word()).executes(ctx -> {
                            String amount = StringArgumentType.getString(ctx, "amount").toUpperCase(Locale.ROOT);
                            received(new PayParser.Payment("TestPlayer", amount), true);
                            return 1;
                        }))));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            dispatcher.register(ClientCommandManager.literal("a")
                    .then(ClientCommandManager.literal("hand").executes(ctx -> {
                        openAuctionMenu = true;
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("stop").executes(ctx -> {
                        if (auctionItem != null && soldAt == 0) finishAuction();
                        return 1;
                    })));
            dispatcher.register(ClientCommandManager.literal("payalert").executes(ctx -> {
                openMainMenu = true;
                return 1;
            }));
            dispatcher.register(ClientCommandManager.literal("w").executes(ctx -> {
                spin();
                return 1;
            }));
        });

        // the menu opens one tick later, after the chat box has closed
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (menuKey.consumeClick()) openMainMenu = true;
            if (openMainMenu && client.screen == null) {
                openMainMenu = false;
                client.setScreen(new MainMenu());
            }
            if (openAuctionMenu && client.screen == null && client.player != null) {
                openAuctionMenu = false;
                ItemStack held = client.player.getMainHandItem();
                if (held.isEmpty()) say("Hold an item first.");
                else client.setScreen(new AuctionMenu(held.copy()));
            }
            if (auctionItem != null && soldAt == 0 && System.currentTimeMillis() >= auctionEnd) finishAuction();
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("donutpayalert", "effects"), this::render);
    }

    static double value(String amount) {
        String s = amount.replace(",", "").toUpperCase(Locale.ROOT);
        double mult = 1;
        if (s.endsWith("K")) mult = 1e3;
        else if (s.endsWith("M")) mult = 1e6;
        else if (s.endsWith("B")) mult = 1e9;
        else if (s.endsWith("T")) mult = 1e12;
        if (mult > 1) s = s.substring(0, s.length() - 1);
        try {
            return Double.parseDouble(s) * mult;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // effects start at 100M
    static int tierOf(double v) {
        return v >= 1e12 ? 5 : v >= 1e11 ? 4 : v >= 1e10 ? 3 : v >= 1e9 ? 2 : v >= 1e8 ? 1 : 0;
    }

    private void render(GuiGraphics g, DeltaTracker delta) {
        auctionHud(g);
        effects(g);
        wheelHud(g);
        liveHud(g);
    }

    private void effects(GuiGraphics g) {
        if (current == null) {
            current = queue.poll();
            if (current == null) return;
            tier = effectsOn ? tierOf(value(current.amount())) : 0;
            start = System.nanoTime();
            boomed = false;
            hit = HITS[tier];
            end = ENDS[tier];
            smallPlayed = 0;
            echoes = 0;
            if (tier == 0) play(0);
            else beep(SoundEvents.END_PORTAL_SPAWN, 0.7f);
        }

        float t = (System.nanoTime() - start) / 1e9f;
        if (t > end) {
            current = null;
            return;
        }
        // sounds for the small impacts, the main hit and the echoes after it
        if (smallPlayed < SMALL[tier] && t >= smallTime(smallPlayed)) {
            smallPlayed++;
            beep(SoundEvents.GENERIC_EXPLODE, 1.1f + smallPlayed % 3 * 0.2f);
        }
        if (tier > 0 && !boomed && t >= hit) {
            boomed = true;
            play(tier);
        }
        if (boomed && echoes < tier * 2 && t >= hit + 0.3f * (echoes + 1)) {
            echoes++;
            beep(SoundEvents.GENERIC_EXPLODE, 0.6f + echoes % 4 * 0.2f);
        }

        int w = g.guiWidth(), h = g.guiHeight();
        int cx = w / 2, cy = h / 2;
        if (tier > 0) {
            float after = t - hit;
            float shake = after > 0 ? Math.max(0, 1 - after / 2f) * (4 + tier * 4) : t / hit * tier;
            shake *= 1 + chaos * 0.5f;
            g.pose().pushMatrix();
            g.pose().translate((float) Math.sin(t * 71) * shake, (float) Math.cos(t * 53) * shake);
            if (tier == 1) blackHole(g, t, cx, cy, w, h);
            if (tier == 2) planets(g, t, cx, cy, w, h);
            if (tier == 3) meteors(g, t, cx, cy, w, h);
            if (tier == 4) supernova(g, t, cx, cy, w, h);
            if (tier == 5) universe(g, t, cx, cy, w, h);
            // extra explosions from the chaos setting, capped so the game does not freeze
            int extra = chaos * chaos * 3;
            Random more = new Random(77);
            for (int i = 0; i < extra; i++) {
                float s = t - 0.3f - i * (end - 2f) / extra;
                float x = w * more.nextFloat(), y = h * more.nextFloat();
                if (s > 0) explosion(g, s, x, y, h * 0.3f, 25, false);
            }
            if (after > 0) aftermath(g, after, cx, cy, w, h);
            g.pose().popMatrix();
            if (after > 0) bigText(g, after, cx, cy);
        }
        card(g, t, w);
    }

    private float smallTime(int i) {
        return 0.5f + i * (hit - 0.6f) / SMALL[tier];
    }

    private void play(int tier) {
        if (tier == 0) beep(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0f);
        else beep(SoundEvents.GENERIC_EXPLODE, 1.25f - tier * 0.15f);
        if (tier >= 2) beep(SoundEvents.LIGHTNING_BOLT_THUNDER, 0.8f);
    }

    private void sound(SimpleSoundInstance instance) {
        Minecraft.getInstance().getSoundManager().play(instance);
    }

    private void supernova(GuiGraphics g, float t, int cx, int cy, int w, int h) {
        g.fill(-40, -40, w + 40, h + 40, argb((int) (210 * Math.min(1, t)), 0x08020F));
        if (t < hit) {
            float p = t / hit;
            for (int i = 0; i < 24; i++) {
                g.pose().pushMatrix();
                g.pose().translate((float) cx, (float) cy);
                g.pose().rotate(i * 0.2618f + t * (0.5f + p * 2));
                g.fill(0, -2, (int) (w * 0.6f * p), 2, 0x77FFD27F);
                g.pose().popMatrix();
            }
            float r = h * (0.05f + 0.22f * p) * (1 + 0.06f * (float) Math.sin(t * 20));
            circle(g, cx, cy, r * 1.5f, 0x55FF7A00);
            circle(g, cx, cy, r, 0xFFFFB347);
            circle(g, cx, cy, r * 0.6f, 0xFFFFF6D0);
        } else {
            Random rnd = new Random(41);
            for (int i = 0; i < 14; i++) {
                float s = t - hit - i * 0.2f;
                if (s > 0) explosion(g, s, w * rnd.nextFloat(), h * rnd.nextFloat(), h * 0.5f, 60 + i, false);
            }
            explosion(g, t - hit, cx, cy, w, 450, true);
        }
    }

    private void universe(GuiGraphics g, float t, int cx, int cy, int w, int h) {
        if (t < hit) {
            planets(g, t, cx, cy, w, h);
            float r = h * 0.22f * (t / hit);
            circle(g, cx, cy, r * 1.35f, 0x998A2BE2);
            circle(g, cx, cy, r * 1.12f, 0xEEFFB347);
            circle(g, cx, cy, r, 0xFF000000);
            Random rnd = new Random(23);
            for (int i = 0; i < SMALL[tier]; i++) {
                float x = w * rnd.nextFloat(), y = h * rnd.nextFloat();
                float s = t - smallTime(i);
                if (s > 0) explosion(g, s, x, y, h * 0.25f, 30 + i, false);
                else if (s > -0.6f) meteor(g, 1 + s / 0.6f, x, y, h * 0.04f, w, h);
            }
        } else {
            supernova(g, t, cx, cy, w, h);
            float s = t - hit - 2f;
            if (s > 0) explosion(g, s, cx, cy, w, 350, false);
        }
    }

    private void meteors(GuiGraphics g, float t, int cx, int cy, int w, int h) {
        g.fill(-40, -40, w + 40, h + 40, argb((int) (90 * Math.min(1, t)), 0x3A0800));
        Random rnd = new Random(23);
        for (int i = 0; i < SMALL[tier]; i++) {
            float x = w * (0.05f + rnd.nextFloat() * 0.9f), y = h * (0.35f + rnd.nextFloat() * 0.6f);
            float s = t - smallTime(i);
            if (s > 0) explosion(g, s, x, y, h * 0.28f, 30 + i, false);
            else if (s > -0.6f) meteor(g, 1 + s / 0.6f, x, y, h * 0.04f, w, h);
        }
        if (t < hit) meteor(g, (t / hit) * (t / hit), cx, cy, h * 0.17f, w, h);
        else explosion(g, t - hit, cx, cy, h * 1.2f, 260, true);
    }

    private void meteor(GuiGraphics g, float p, float tx, float ty, float r, int w, int h) {
        float x = tx + (1 - p) * w * 0.55f;
        float y = ty - (1 - p) * (ty + h * 0.25f);
        for (int i = 12; i > 0; i--) {
            int color = i > 6 ? 0x66FF2A00 : 0xBBFF9A00;
            circle(g, x + i * r * 0.35f, y - i * r * 0.45f, r * (1 - i / 16f), color);
        }
        circle(g, x, y, r, 0xFFFF7A00);
        circle(g, x, y, r * 0.75f, 0xFF4A2E22);
        circle(g, x - r * 0.25f, y - r * 0.2f, r * 0.22f, 0xFF2A1810);
    }

    private void blackHole(GuiGraphics g, float t, int cx, int cy, int w, int h) {
        if (t >= hit) {
            explosion(g, t - hit, cx, cy, w * 0.8f, 300, true);
            return;
        }
        float grow = Math.min(1, t / 1.2f);
        float collapse = Math.min(1, (hit - t) / 0.35f);
        float r = h * (0.14f + 0.12f * t / hit) * grow * collapse;
        g.fill(-40, -40, w + 40, h + 40, argb((int) (200 * grow), 0x05000A));
        circle(g, cx, cy, r * 1.6f, 0x448A2BE2);
        circle(g, cx, cy, r * 1.3f, 0x998A2BE2);
        circle(g, cx, cy, r * 1.1f, 0xEEFFB347);
        circle(g, cx, cy, r, 0xFF000000);
        Random rnd = new Random(7);
        for (int i = 0; i < 450; i++) {
            float life = (rnd.nextFloat() + t * (0.4f + t * 0.12f)) % 1f;
            float dist = r + (1 - life) * w * 0.55f;
            double a = rnd.nextFloat() * Math.PI * 2 + life * 7 + t;
            int x = (int) (cx + Math.cos(a) * dist);
            int y = (int) (cy + Math.sin(a) * dist * 0.5f);
            g.fill(x, y, x + 2, y + 2, argb((int) (255 * life), i % 3 == 0 ? 0xFFFFFF : 0xC07BFF));
        }
        // blocks getting sucked in
        int[] blocks = {0xFF5D9B3A, 0xFF8A5A32, 0xFF8F8F8F, 0xFF5CE0E6, 0xFFF2D13D, 0xFFD9361E};
        for (int i = 0; i < 36; i++) {
            float life = (rnd.nextFloat() + t * 0.55f) % 1f;
            float dist = (1 - life) * w * 0.6f;
            double a = rnd.nextFloat() * Math.PI * 2 + life * 5;
            int size = (int) (h * 0.03f * (1 - life)) + 1;
            g.pose().pushMatrix();
            g.pose().translate(cx + (float) Math.cos(a) * dist, cy + (float) Math.sin(a) * dist * 0.6f);
            g.pose().rotate(life * 12);
            g.fill(-size, -size, size, size, blocks[i % blocks.length]);
            g.pose().popMatrix();
        }
    }

    private void planets(GuiGraphics g, float t, int cx, int cy, int w, int h) {
        int[] colors = {0x9E9E9E, 0xE8B96B, 0x2E7DDB, 0xC1440E, 0xD8A47F, 0xE3C98B, 0x7AD7E0, 0x3F54BA};
        float[] sizes = {0.035f, 0.055f, 0.065f, 0.045f, 0.14f, 0.12f, 0.085f, 0.08f};
        g.fill(-40, -40, w + 40, h + 40, argb((int) (210 * Math.min(1, t * 2)), 0x02020C));
        Random rnd = new Random(99);
        for (int i = 0; i < 200; i++) {
            int x = rnd.nextInt(w), y = rnd.nextInt(h);
            g.fill(x, y, x + 1, y + 1, 0xCCFFFFFF);
        }
        if (t < hit) {
            float p = (float) Math.pow(t / hit, 2.5);
            for (int i = 0; i < colors.length; i++) {
                double a = i * Math.PI * 2 / colors.length + t * 0.8 + p * 4;
                float dist = (1 - p) * h * 0.65f;
                float x = cx + (float) Math.cos(a) * dist * 1.4f;
                float y = cy + (float) Math.sin(a) * dist * 0.75f;
                float r = h * sizes[i];
                circle(g, x, y, r, 0xFF000000 | colors[i]);
                circle(g, x - r * 0.3f, y - r * 0.3f, r * 0.35f, 0x55FFFFFF);
            }
        } else {
            for (int i = 0; i < 9; i++) {
                float s = t - hit - 0.2f - i * 0.25f;
                if (s > 0) explosion(g, s, w * rnd.nextFloat(), h * rnd.nextFloat(), h * 0.55f, 70 + i, false);
            }
            explosion(g, t - hit, cx, cy, w * 0.85f, 350, true);
            // chunks of planet flying out
            float s = t - hit;
            for (int i = 0; i < 40; i++) {
                double a = rnd.nextFloat() * Math.PI * 2;
                float d = s * w * (0.12f + rnd.nextFloat() * 0.3f);
                circle(g, cx + (float) Math.cos(a) * d, cy + (float) Math.sin(a) * d,
                        h * 0.01f + rnd.nextInt(6), 0xFF000000 | colors[i % colors.length]);
            }
        }
    }

    // shockwave rings and money rain, shared by every big effect
    private void aftermath(GuiGraphics g, float s, int cx, int cy, int w, int h) {
        for (int k = 0; k < tier + 1; k++) {
            float p = (s - k * 0.22f) / 1.1f;
            if (p <= 0 || p >= 1) continue;
            float radius = p * w * 0.7f;
            for (int i = 0; i < 180; i++) {
                double a = i * Math.PI / 90;
                int x = (int) (cx + Math.cos(a) * radius), y = (int) (cy + Math.sin(a) * radius * 0.65f);
                g.fill(x - 2, y - 2, x + 3, y + 3, argb((int) (230 * (1 - p)), 0xFFFFFF));
            }
        }
        Random rnd = new Random(5);
        int fade = (int) (255 * Math.min(1, Math.max(0, (end - hit - s) / 0.8f)));
        if (fade < 8) return;
        for (int i = 0; i < 25 * tier; i++) {
            int x = rnd.nextInt(w);
            float speed = h * (0.35f + rnd.nextFloat() * 0.6f);
            int y = (int) (-rnd.nextFloat() * h + s * speed);
            if (y < -10 || y > h) continue;
            g.drawString(Minecraft.getInstance().font, "$", x + (int) (Math.sin(s * 4 + i) * 6), y,
                    argb(fade, i % 4 == 0 ? 0xFFD700 : 0x55FF55));
        }
    }

    private void explosion(GuiGraphics g, float s, float x, float y, float max, int sparks, boolean flash) {
        float p = Math.min(1, s / 1.4f);
        float out = 1 - (1 - p) * (1 - p) * (1 - p);
        int alpha = (int) (255 * (1 - p));
        if (flash && s < 0.35f) g.fill(0, 0, g.guiWidth(), g.guiHeight(), argb((int) (170 * (1 - s / 0.35f)), 0xFFF2CC));
        if (alpha <= 0) return;
        circle(g, x, y - p * max * 0.15f, max * 0.45f * out, argb(alpha / 2, 0x333333));
        circle(g, x, y, max * 0.55f * out, argb(alpha / 2, 0xFF4500));
        circle(g, x, y, max * 0.38f * out, argb(alpha * 2 / 3, 0xFFA500));
        circle(g, x, y, max * 0.2f * out, argb(alpha, 0xFFF4B0));
        Random rnd = new Random(sparks);
        for (int i = 0; i < sparks; i++) {
            double a = rnd.nextFloat() * Math.PI * 2;
            float d = max * out * (0.2f + rnd.nextFloat() * 0.8f);
            int px = (int) (x + Math.cos(a) * d);
            int py = (int) (y + Math.sin(a) * d + p * p * max * 0.25f);
            int size = 2 + rnd.nextInt(4);
            g.fill(px, py, px + size, py + size, argb(alpha, i % 2 == 0 ? 0xFFD23F : 0xFF5A1F));
        }
    }

    private void circle(GuiGraphics g, float x, float y, float r, int color) {
        int radius = (int) r;
        for (int dy = -radius; dy < radius; dy += 2) {
            float mid = dy + 1;
            int half = (int) Math.sqrt(Math.max(0, radius * radius - mid * mid));
            g.fill((int) x - half, (int) y + dy, (int) x + half, (int) y + dy + 2, color);
        }
    }

    private void bigText(GuiGraphics g, float s, int cx, int cy) {
        float p = Math.min(1, s / 0.4f);
        float q = p - 1;
        float scale = 1 + 2.7f * q * q * q + 1.7f * q * q; // slight overshoot
        scale *= 1 + 0.08f * (float) Math.sin(s * 12);
        if (scale <= 0.05f) return;
        g.pose().pushMatrix();
        g.pose().translate((float) cx, (float) cy);
        g.pose().rotate((float) Math.sin(s * 9) * 0.07f);
        g.pose().scale(scale * 3, scale * 3);
        g.drawCenteredString(Minecraft.getInstance().font, current.player(), 0, -10, 0xFFFFFFFF);
        g.drawCenteredString(Minecraft.getInstance().font, "$" + current.amount(), 0, 2, 0xFF55FF55);
        g.pose().popMatrix();
    }

    private void card(GuiGraphics g, float t, int w) {
        float in = Math.min(1, t / 0.45f);
        float out = Math.max(0, (t - (end - 0.45f)) / 0.45f);
        float shown = (1 - (1 - in) * (1 - in) * (1 - in)) * (1 - out * out * out);
        int width = 160, height = 36;
        int x = (int) (w - (width + 8) * shown), y = 8;
        g.fill(x, y, x + width, y + height, 0xE6141420);
        g.fill(x, y, x + 3, y + height, 0xFF55FF55);
        g.fill(x + 3, y + height - 2, x + 3 + (int) ((width - 3) * (1 - t / end)), y + height, 0xFF55FF55);
        g.drawString(Minecraft.getInstance().font, current.player() + " paid you", x + 10, y + 8, 0xFFFFFFFF);
        g.drawString(Minecraft.getInstance().font, "$" + current.amount(), x + 10, y + 20, 0xFF55FF55);
    }

    // ---- payments, leaderboard, auction ----

    private void received(PayParser.Payment p, boolean test) {
        queue.add(p);
        double v = value(p.amount());
        if (liveOn) liveTotal += v; // test payments count here so you can try the counter
        if (!test) {
            totals.merge(p.player(), v, Double::sum);
            save();
        }
        if (auctionItem != null && soldAt == 0) {
            // a player's payments add up; they count once the total reaches the minimum
            bids.merge(p.player(), v, Double::sum);
        }
    }

    private Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("donutpayalert-top.txt");
    }

    private void load() {
        try {
            if (!Files.exists(file())) return;
            for (String line : Files.readAllLines(file())) {
                String[] parts = line.split("=", 2);
                if (parts.length == 2) totals.put(parts[0], Double.parseDouble(parts[1]));
            }
        } catch (IOException | NumberFormatException e) {
            System.err.println("[donutpayalert] could not load top list: " + e);
        }
    }

    private void save() {
        try {
            List<String> lines = new ArrayList<>();
            totals.forEach((name, v) -> lines.add(name + "=" + v));
            Files.write(file(), lines);
        } catch (IOException e) {
            System.err.println("[donutpayalert] could not save top list: " + e);
        }
    }

    static String money(double v) {
        String[] units = {"", "K", "M", "B", "T"};
        int i = 0;
        while (v >= 1000 && i < units.length - 1) {
            v /= 1000;
            i++;
        }
        String n = String.format(Locale.ROOT, "%.2f", v).replaceAll("\\.?0+$", "");
        return "$" + n + units[i];
    }

    private static List<Map.Entry<String, Double>> ranked(Map<String, Double> map) {
        List<Map.Entry<String, Double>> list = new ArrayList<>(map.entrySet());
        list.sort((x, y) -> Double.compare(y.getValue(), x.getValue()));
        return list;
    }

    private void say(String text) {
        if (Minecraft.getInstance().player != null) {
            Minecraft.getInstance().player.displayClientMessage(Component.literal("[PayAlert] " + text), false);
        }
    }

    private Map.Entry<String, Double> winner() {
        List<Map.Entry<String, Double>> list = ranked(bids);
        return list.isEmpty() || list.get(0).getValue() < minBid ? null : list.get(0);
    }

    private void finishAuction() {
        soldAt = System.currentTimeMillis();
        Map.Entry<String, Double> win = winner();
        say(win == null ? "Auction over, nobody reached the minimum."
                : "SOLD to " + win.getKey() + " for " + money(win.getValue()) + ". Hand the item over yourself.");
        for (Map.Entry<String, Double> e : ranked(bids)) {
            if (win == null || !e.getKey().equals(win.getKey())) {
                say("Refund " + e.getKey() + ": " + money(e.getValue()));
            }
        }
        beep(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.6f);
    }

    private void auctionHud(GuiGraphics g) {
        if (auctionItem == null) return;
        long now = System.currentTimeMillis();
        if (soldAt != 0 && now - soldAt > 8000) {
            auctionItem = null;
            return;
        }
        var font = Minecraft.getInstance().font;
        int cx = g.guiWidth() / 2, cy = g.guiHeight() / 2;
        float bob = (float) Math.sin(now % 100000 / 400.0) * 5;
        Map.Entry<String, Double> win = winner();
        long left = Math.max(0, (auctionEnd - now + 999) / 1000);

        g.fill(cx - 95, cy - 108, cx + 95, cy - 56, 0xD0141420);
        g.fill(cx - 95, cy - 108, cx + 95, cy - 106, 0xFFFFD700);
        g.drawCenteredString(font, auctionItem.getHoverName().getString() + " x" + auctionItem.getCount(), cx, cy - 101, 0xFFFFFFFF);
        String top = win == null ? "No bids yet (min " + money(minBid) + ")"
                : (soldAt != 0 ? "SOLD: " : "Top: ") + win.getKey() + " " + money(win.getValue());
        g.drawCenteredString(font, top, cx, cy - 87, 0xFF55FF55);
        String time = soldAt != 0 ? "Auction over" : String.format(Locale.ROOT, "Time left %d:%02d", left / 60, left % 60);
        g.drawCenteredString(font, time, cx, cy - 73, 0xFFFFD700);

        circle(g, cx, cy - 28 + bob, 24, 0x33FFD700);
        g.pose().pushMatrix();
        g.pose().translate((float) cx, cy - 28 + bob);
        g.pose().scale(2.5f, 2.5f);
        g.renderItem(auctionItem, -8, -8);
        g.pose().popMatrix();
    }

    // ---- 50/50 wheel ----

    private void spin() {
        if (wheelStart != 0 && System.currentTimeMillis() - wheelStart < 7000) return;
        Random rnd = new java.security.SecureRandom();
        wheelWin = rnd.nextBoolean(); // fair: exactly 50/50
        // degrees: 270 puts 2x under the pointer, 90 puts 0x there
        wheelTarget = 360 * 6 + (wheelWin ? 270 : 90) + rnd.nextInt(141) - 70;
        wheelStart = System.currentTimeMillis();
    }

    private void wheelHud(GuiGraphics g) {
        if (wheelStart == 0) return;
        float t = (System.currentTimeMillis() - wheelStart) / 1000f;
        if (t > 7) {
            wheelStart = 0;
            return;
        }
        var font = Minecraft.getInstance().font;
        int cx = g.guiWidth() / 2, cy = g.guiHeight() / 2;
        int r = g.guiHeight() / 4;
        float p = Math.min(1, t / 5f);
        float angle = wheelTarget * (1 - (1 - p) * (1 - p) * (1 - p));

        circle(g, cx, cy, r + 5, 0xFFFFD700);
        g.pose().pushMatrix();
        g.pose().translate((float) cx, (float) cy);
        g.pose().rotate((float) Math.toRadians(angle));
        for (int dy = -r; dy < r; dy++) {
            int half = (int) Math.sqrt(r * r - dy * dy);
            g.fill(-half, dy, 0, dy + 1, 0xFFD93636);
            g.fill(0, dy, half, dy + 1, 0xFF2EAD4B);
        }
        g.drawCenteredString(font, "2x", r / 2, -4, 0xFFFFFFFF);
        g.drawCenteredString(font, "0x", -r / 2, -4, 0xFFFFFFFF);
        g.pose().popMatrix();
        for (int i = 0; i < 12; i++) {
            g.fill(cx - (12 - i) / 2 - 1, cy - r - 10 + i, cx + (12 - i) / 2 + 1, cy - r - 9 + i, 0xFFFFFFFF);
        }
        if (p >= 1) {
            g.pose().pushMatrix();
            g.pose().translate((float) cx, (float) (cy + r + 16));
            g.pose().scale(3, 3);
            g.drawCenteredString(font, wheelWin ? "2x WIN" : "0x LOSE", 0, 0, wheelWin ? 0xFF55FF55 : 0xFFFF5555);
            g.pose().popMatrix();
        }
    }

    // ---- main menu (Right Shift or /payalert) ----

    private record Zone(int x, int y, int w, int h, Runnable action) {}

    private class MainMenu extends Screen {
        private final String[] tabs = {"Leaderboard", "Wheel", "Auction", "Live", "Settings"};
        private final List<Zone> zones = new ArrayList<>();
        private final long opened = System.currentTimeMillis();
        private int tab;
        private float marker;

        MainMenu() {
            super(Component.literal("Pay Alert"));
        }

        @Override
        public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
            zones.clear();
            float p = Math.min(1, (System.currentTimeMillis() - opened) / 280f);
            int slide = (int) (90 * (1 - p) * (1 - p) * (1 - p));
            int x = width / 2 - 150, y = height / 2 - 100 + slide;
            rounded(g, x, y, 300, 200, 0xF20F1117);
            rounded(g, x + 6, y + 6, 80, 188, 0xFF191C26);
            marker += (tab - marker) * 0.25f;
            rounded(g, x + 10, (int) (y + 12 + marker * 24), 72, 20, 0xFF5865F2);
            for (int i = 0; i < tabs.length; i++) {
                int index = i, ty = y + 12 + i * 24;
                g.drawString(font, tabs[i], x + 15, ty + 6, 0xFFFFFFFF);
                zones.add(new Zone(x + 10, ty, 72, 20, () -> tab = index));
            }
            int left = x + 98, top = y + 14;
            g.drawString(font, tabs[tab], left, top, 0xFF8EA1FF);
            if (tab == 0) {
                List<Map.Entry<String, Double>> list = ranked(totals);
                if (list.isEmpty()) g.drawString(font, "Nobody has paid yet", left, top + 20, 0xFFAAAAAA);
                for (int i = 0; i < Math.min(8, list.size()); i++) {
                    g.drawString(font, (i + 1) + ". " + list.get(i).getKey(), left, top + 20 + i * 14, 0xFFFFFFFF);
                    g.drawString(font, money(list.get(i).getValue()), left + 130, top + 20 + i * 14, 0xFF55FF55);
                }
                button(g, mouseX, mouseY, left, y + 170, 190, "Reset list", () -> {
                    totals.clear();
                    save();
                });
            } else if (tab == 1) {
                g.drawString(font, "Fair 50/50: 2x or 0x", left, top + 20, 0xFFAAAAAA);
                button(g, mouseX, mouseY, left, top + 40, 190, "Spin", () -> {
                    onClose();
                    spin();
                });
            } else if (tab == 2) {
                button(g, mouseX, mouseY, left, top + 20, 190, "Auction item in hand", this::auction);
                button(g, mouseX, mouseY, left, top + 46, 190, "Stop auction", () -> {
                    if (auctionItem != null && soldAt == 0) finishAuction();
                });
                int row = 0;
                for (Map.Entry<String, Double> e : ranked(bids)) {
                    if (row >= 6) break;
                    g.drawString(font, e.getKey() + "  " + money(e.getValue()), left, top + 76 + row++ * 12, 0xFFFFFFFF);
                }
            } else if (tab == 3) {
                String state = socket != null ? "TikTok: connected" : connecting ? "TikTok: connecting" : "TikTok: not linked";
                g.drawString(font, state, left, top + 16, socket != null ? 0xFF55FF55 : 0xFFAAAAAA);
                button(g, mouseX, mouseY, left, top + 30, 190, socket != null ? "Unlink TikTok" : "Link TikTok", () -> {
                    if (socket != null) unlink();
                    else link();
                });
                button(g, mouseX, mouseY, left, top + 54, 190,
                        liveOn ? "End live (" + money(liveTotal) + ")" : "Start live", () -> {
                    if (liveOn) liveEnd();
                    else liveStartNow();
                });
                button(g, mouseX, mouseY, left, top + 84, 93, "Test Galaxy", () -> test("galaxy"));
                button(g, mouseX, mouseY, left + 97, top + 84, 93, "Test Doughnut", () -> test("doughnut"));
                button(g, mouseX, mouseY, left, top + 108, 93, "Test Rose", () -> test("rose"));
                button(g, mouseX, mouseY, left + 97, top + 108, 93, "Test 100 likes", () -> {
                    onClose();
                    likes("Tester", 100);
                });
            } else {
                button(g, mouseX, mouseY, left, top + 18, 190, "Chaos: " + CHAOS[chaos], () -> {
                    chaos = (chaos + 1) % CHAOS.length;
                    saveSettings();
                });
                button(g, mouseX, mouseY, left, top + 42, 44, "-", () -> volume(-0.1f));
                g.drawCenteredString(font, "Volume " + Math.round(volume * 100) + "%", left + 95, top + 48, 0xFFFFFFFF);
                button(g, mouseX, mouseY, left + 146, top + 42, 44, "+", () -> volume(0.1f));
                button(g, mouseX, mouseY, left, top + 66, 190, "Payment effects: " + (effectsOn ? "ON" : "OFF"), () -> {
                    effectsOn = !effectsOn;
                    saveSettings();
                });
                button(g, mouseX, mouseY, left, top + 90, 190, "Doughnut jail: " + (jailOn ? "ON" : "OFF"), () -> {
                    jailOn = !jailOn;
                    if (!jailOn) jailUntil = 0;
                    saveSettings();
                });
                button(g, mouseX, mouseY, left, top + 114, 190, "Live chat on screen: " + (chatOn ? "ON" : "OFF"), () -> {
                    chatOn = !chatOn;
                    saveSettings();
                });
                button(g, mouseX, mouseY, left, top + 144, 190, "Test 1T effect", () -> {
                    onClose();
                    received(new PayParser.Payment("TestPlayer", "1T"), true);
                });
            }
            super.render(g, mouseX, mouseY, partialTick);
        }

        private void button(GuiGraphics g, int mx, int my, int x, int y, int w, String label, Runnable action) {
            boolean hover = mx >= x && mx < x + w && my >= y && my < y + 20;
            rounded(g, x, y, w, 20, hover ? 0xFF3C4270 : 0xFF232736);
            g.drawCenteredString(font, label, x + w / 2, y + 6, 0xFFFFFFFF);
            zones.add(new Zone(x, y, w, 20, action));
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            for (Zone z : new ArrayList<>(zones)) {
                if (event.x() >= z.x() && event.x() < z.x() + z.w() && event.y() >= z.y() && event.y() < z.y() + z.h()) {
                    beep(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.8f);
                    z.action().run();
                    return true;
                }
            }
            return super.mouseClicked(event, doubleClick);
        }

        private void test(String gift) {
            onClose();
            gift("Tester", gift, 1);
        }

        private void auction() {
            Minecraft client = Minecraft.getInstance();
            if (client.player == null) return;
            ItemStack held = client.player.getMainHandItem();
            if (held.isEmpty()) {
                onClose();
                say("Hold an item first.");
            } else {
                client.setScreen(new AuctionMenu(held.copy()));
            }
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }
    }

    private static void rounded(GuiGraphics g, int x, int y, int w, int h, int color) {
        g.fill(x + 3, y, x + w - 3, y + h, color);
        g.fill(x, y + 3, x + 3, y + h - 3, color);
        g.fill(x + w - 3, y + 3, x + w, y + h - 3, color);
        g.fill(x + 1, y + 1, x + 3, y + 3, color);
        g.fill(x + w - 3, y + 1, x + w - 1, y + 3, color);
        g.fill(x + 1, y + h - 3, x + 3, y + h - 1, color);
        g.fill(x + w - 3, y + h - 3, x + w - 1, y + h - 1, color);
    }

    // ---- settings ----

    private void volume(float step) {
        volume = Math.max(0, Math.min(1, Math.round((volume + step) * 10) / 10f));
        saveSettings();
    }

    private void beep(SoundEvent event, float pitch) {
        if (volume > 0) sound(SimpleSoundInstance.forUI(event, pitch, volume));
    }

    private void beep(Holder<SoundEvent> event, float pitch) {
        beep(event.value(), pitch);
    }

    private Path settingsFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("donutpayalert.properties");
    }

    private void loadSettings() {
        if (!Files.exists(settingsFile())) return;
        try (var in = Files.newInputStream(settingsFile())) {
            Properties p = new Properties();
            p.load(in);
            chaos = Math.floorMod(Integer.parseInt(p.getProperty("chaos", "0")), CHAOS.length);
            volume = Float.parseFloat(p.getProperty("volume", "1"));
            effectsOn = Boolean.parseBoolean(p.getProperty("effects", "true"));
            jailOn = Boolean.parseBoolean(p.getProperty("jail", "true"));
            chatOn = Boolean.parseBoolean(p.getProperty("chat", "true"));
        } catch (IOException | NumberFormatException e) {
            System.err.println("[donutpayalert] could not load settings: " + e);
        }
    }

    private void saveSettings() {
        Properties p = new Properties();
        p.setProperty("chaos", "" + chaos);
        p.setProperty("volume", "" + volume);
        p.setProperty("effects", "" + effectsOn);
        p.setProperty("jail", "" + jailOn);
        p.setProperty("chat", "" + chatOn);
        try (var out = Files.newOutputStream(settingsFile())) {
            p.store(out, "Donut Pay Alert");
        } catch (IOException e) {
            System.err.println("[donutpayalert] could not save settings: " + e);
        }
    }

    // ---- TikTok LIVE (through the TikFinity desktop app on this computer) ----

    private void liveCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            dispatcher.register(ClientCommandManager.literal("live")
                    .then(ClientCommandManager.literal("start").executes(ctx -> {
                        liveStartNow();
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("end").executes(ctx -> {
                        liveEnd();
                        return 1;
                    })));
            dispatcher.register(ClientCommandManager.literal("linklive")
                    .then(ClientCommandManager.literal("tiktok").executes(ctx -> {
                        link();
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        unlink();
                        return 1;
                    })));
            dispatcher.register(ClientCommandManager.literal("texttest")
                    .then(ClientCommandManager.argument("message", StringArgumentType.greedyString()).executes(ctx -> {
                        addChat("Tester", StringArgumentType.getString(ctx, "message"));
                        return 1;
                    })));
            dispatcher.register(ClientCommandManager.literal("gifttest")
                    .then(ClientCommandManager.argument("gift", StringArgumentType.greedyString()).executes(ctx -> {
                        gift("Tester", StringArgumentType.getString(ctx, "gift"), 1);
                        return 1;
                    })));
            dispatcher.register(ClientCommandManager.literal("liketest").executes(ctx -> {
                likes("Tester", 100);
                return 1;
            }));
        });
    }

    private void liveStartNow() {
        liveOn = true;
        liveTotal = 0;
        likeCount = 0;
        liveStart = System.currentTimeMillis();
        say("Live started.");
    }

    private void liveEnd() {
        if (!liveOn) return;
        liveOn = false;
        say("Live ended. You got " + money(liveTotal) + " this live.");
    }

    private void link() {
        if (socket != null || connecting) return;
        connecting = true;
        say("Connecting to TikFinity...");
        HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create("ws://localhost:21213/"), new Listener())
                .whenComplete((ws, error) -> Minecraft.getInstance().execute(() -> {
                    connecting = false;
                    if (error != null) {
                        say("Could not connect. Open the TikFinity desktop app, connect your TikTok there, then try again.");
                    } else {
                        socket = ws;
                        say("TikTok linked.");
                    }
                }));
    }

    private void unlink() {
        if (socket != null) socket.abort();
        socket = null;
        say("TikTok unlinked.");
    }

    private class Listener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String text = buffer.toString();
                buffer.setLength(0);
                Minecraft.getInstance().execute(() -> handle(text));
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            Minecraft.getInstance().execute(() -> socket = null);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            Minecraft.getInstance().execute(() -> socket = null);
        }
    }

    private void handle(String text) {
        try {
            JsonObject root = JsonParser.parseString(text).getAsJsonObject();
            String event = string(root, "event");
            if (!root.has("data") || !root.get("data").isJsonObject()) return;
            JsonObject data = root.getAsJsonObject("data");
            String name = string(data, "nickname");
            if (name.isEmpty()) name = string(data, "uniqueId");
            if (event.equals("chat")) {
                addChat(name, string(data, "comment"));
            } else if (event.equals("like")) {
                likes(name, number(data, "likeCount", 1));
            } else if (event.equals("gift")) {
                // streak gifts send many updates; only react when the streak ends
                boolean streaking = number(data, "giftType", 0) == 1
                        && data.has("repeatEnd") && !data.get("repeatEnd").getAsBoolean();
                if (!streaking) gift(name, string(data, "giftName"), number(data, "repeatCount", 1));
            }
        } catch (RuntimeException e) {
            System.err.println("[donutpayalert] unreadable live event: " + e);
        }
    }

    private static String string(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static int number(JsonObject o, String key, int fallback) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : fallback;
    }

    private static String clip(String s, int max) {
        String clean = s.replace("§", "");
        return clean.length() > max ? clean.substring(0, max) + "..." : clean;
    }

    private void addChat(String name, String message) {
        chat.add(clip(name, 16) + ": " + clip(message, 60));
        while (chat.size() > 7) chat.poll();
        chatAt = System.currentTimeMillis();
    }

    private void likes(String name, int count) {
        int before = likeCount / 100;
        likeCount += count;
        if (likeCount / 100 > before) {
            heartsAt = System.currentTimeMillis();
            banner(clip(name, 16) + " pushed likes to " + likeCount);
            beep(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.4f);
        }
    }

    private void banner(String text) {
        banner = text;
        bannerAt = System.currentTimeMillis();
    }

    private void gift(String name, String gift, int count) {
        String who = clip(name, 16);
        String g = gift.toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        banner(who + " sent " + clip(gift, 24) + (count > 1 ? " x" + count : ""));
        if (g.contains("galaxy")) {
            galaxyAt = now;
            galaxyBy = who;
            beep(SoundEvents.END_PORTAL_SPAWN, 1.0f);
        } else if (g.contains("doughnut") || g.contains("donut")) {
            if (jailOn) {
                jailUntil = now + 10000;
                jailBy = who;
            }
            beep(SoundEvents.LIGHTNING_BOLT_THUNDER, 0.6f);
        } else if (g.equals("rose")) {
            roseAt = now;
            roseBy = who;
            beep(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.8f);
        } else {
            beep(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0f);
        }
    }

    // while jailed, movement, jumping and clicking do nothing
    private void jailTick(Minecraft client) {
        if (System.currentTimeMillis() >= jailUntil) return;
        KeyMapping[] keys = {client.options.keyUp, client.options.keyDown, client.options.keyLeft,
                client.options.keyRight, client.options.keyJump, client.options.keySprint,
                client.options.keyAttack, client.options.keyUse};
        for (KeyMapping key : keys) {
            key.setDown(false);
            while (key.consumeClick()) {
                // throw away queued clicks
            }
        }
    }

    private void liveHud(GuiGraphics g) {
        var font = Minecraft.getInstance().font;
        long now = System.currentTimeMillis();
        int w = g.guiWidth(), h = g.guiHeight(), cx = w / 2, cy = h / 2;

        float age = (now - galaxyAt) / 1000f;
        if (age < 7) {
            float fade = Math.min(1, Math.min(age, 7 - age));
            g.fill(0, 0, w, h, argb((int) (190 * fade), 0x07031A));
            Random rnd = new Random(3);
            for (int i = 0; i < 700; i++) {
                float d = rnd.nextFloat();
                double a = (i % 4) * Math.PI / 2 + d * 5 + age * 0.9 + rnd.nextFloat() * 0.5;
                int x = (int) (cx + Math.cos(a) * d * w * 0.48f);
                int y = (int) (cy + Math.sin(a) * d * h * 0.42f);
                int color = i % 3 == 0 ? 0xFFFFFF : i % 3 == 1 ? 0xB58CFF : 0x6FC8FF;
                g.fill(x, y, x + 1 + i % 3, y + 1 + i % 3, argb((int) (255 * fade), color));
            }
            circle(g, cx, cy, h * 0.1f, argb((int) (120 * fade), 0xB58CFF));
            circle(g, cx, cy, h * 0.045f, argb((int) (255 * fade), 0xFFF4D6));
            g.drawCenteredString(font, galaxyBy + " sent a GALAXY", cx, h / 6, 0xFFFFFFFF);
        }

        age = (now - roseAt) / 1000f;
        if (age < 5) {
            int y = (int) (h - Math.min(1, age * 2) * h * 0.55f);
            g.fill(cx - 2, y, cx + 2, y + h / 3, 0xFF2E8B3D);
            circle(g, cx - 14, y + h / 8, 9, 0xFF3BA64C);
            circle(g, cx + 14, y + h / 6, 9, 0xFF3BA64C);
            circle(g, cx, y, h * 0.11f, 0xFF8F0E25);
            circle(g, cx - 4, y - 3, h * 0.082f, 0xFFC4152F);
            circle(g, cx + 3, y - 1, h * 0.055f, 0xFFE8354D);
            circle(g, cx - 1, y - 2, h * 0.028f, 0xFF9E0F28);
            g.drawCenteredString(font, roseBy + " sent a rose", cx, y - h / 8 - 12, 0xFFFFB6C1);
        }

        age = (now - heartsAt) / 1000f;
        if (age < 3) {
            Random rnd = new Random(8);
            for (int i = 0; i < 45; i++) {
                int x = rnd.nextInt(w);
                int y = (int) (h + rnd.nextInt(h / 2 + 1) - age * h * 0.6f);
                circle(g, x - 3, y, 4, 0xDDFF3B6B);
                circle(g, x + 3, y, 4, 0xDDFF3B6B);
                for (int row = 0; row < 7; row++) {
                    g.fill(x - 6 + row, y + 1 + row, x + 6 - row, y + 2 + row, 0xDDFF3B6B);
                }
            }
        }

        if (chatOn && !chat.isEmpty() && now - chatAt < 15000) {
            int y = h - 60 - chat.size() * 12;
            for (String line : chat) {
                g.fill(w - 190, y - 2, w - 4, y + 10, 0x99000000);
                g.drawString(font, font.plainSubstrByWidth(line, 180), w - 186, y, 0xFFFFFFFF);
                y += 12;
            }
        }

        if (now - bannerAt < 4000) {
            int half = font.width(banner) / 2 + 10;
            rounded(g, cx - half, 34, half * 2, 18, 0xE05865F2);
            g.drawCenteredString(font, banner, cx, 39, 0xFFFFFFFF);
        }

        if (liveOn) {
            long sec = (now - liveStart) / 1000;
            String text = String.format(Locale.ROOT, "LIVE %d:%02d  |  %s  |  %d likes",
                    sec / 60, sec % 60, money(liveTotal), likeCount);
            int half = font.width(text) / 2 + 10;
            rounded(g, cx - half, 6, half * 2, 18, 0xE0101218);
            g.drawCenteredString(font, text, cx, 11, 0xFFFF6B6B);
        }

        if (now < jailUntil) {
            for (int x = w / 18; x < w; x += w / 9) {
                g.fill(x, 0, x + 9, h, 0xFF55585E);
                g.fill(x + 2, 0, x + 4, h, 0xFF9DA1A8);
            }
            g.fill(0, h / 5, w, h / 5 + 8, 0xFF45484E);
            g.fill(0, h * 4 / 5, w, h * 4 / 5 + 8, 0xFF45484E);
            rounded(g, cx - 90, cy - 20, 180, 38, 0xF0101010);
            g.drawCenteredString(font, "JAILED by " + jailBy, cx, cy - 12, 0xFFFF5555);
            g.drawCenteredString(font, "Free in " + ((jailUntil - now + 999) / 1000) + "s", cx, cy + 4, 0xFFFFFFFF);
        }
    }

    // ---- auction setup menu ----

    private class AuctionMenu extends Screen {
        private final ItemStack item;
        private EditBox minBox, timeBox;
        private Button startButton, cancelButton;
        private String error = "";
        private long opened;

        AuctionMenu(ItemStack item) {
            super(Component.literal("Auction"));
            this.item = item;
        }

        @Override
        protected void init() {
            int cx = width / 2, cy = height / 2;
            minBox = new EditBox(font, cx - 70, cy - 22, 140, 18, Component.literal("Minimum bid"));
            minBox.setValue("100M");
            timeBox = new EditBox(font, cx - 70, cy + 14, 140, 18, Component.literal("Minutes"));
            timeBox.setValue("5");
            startButton = Button.builder(Component.literal("Start auction"), b -> start())
                    .bounds(cx - 70, cy + 44, 90, 20).build();
            cancelButton = Button.builder(Component.literal("Cancel"), b -> onClose())
                    .bounds(cx + 24, cy + 44, 46, 20).build();
            addRenderableWidget(minBox);
            addRenderableWidget(timeBox);
            addRenderableWidget(startButton);
            addRenderableWidget(cancelButton);
            if (opened == 0) opened = System.currentTimeMillis();
        }

        private void start() {
            double min = value(minBox.getValue().trim().replace("$", ""));
            double minutes;
            try {
                minutes = Double.parseDouble(timeBox.getValue().trim().replace(',', '.'));
            } catch (NumberFormatException e) {
                minutes = 0;
            }
            if (!(min > 0) || !(minutes > 0 && minutes <= 1440)) {
                error = "Use a bid like 100M and minutes like 5";
                return;
            }
            minBid = min;
            auctionItem = item;
            bids.clear();
            soldAt = 0;
            auctionEnd = System.currentTimeMillis() + (long) (minutes * 60000);
            onClose();
        }

        @Override
        public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
            float p = Math.min(1, (System.currentTimeMillis() - opened) / 300f);
            int slide = (int) (60 * (1 - p) * (1 - p) * (1 - p));
            int cx = width / 2, cy = height / 2 + slide;
            minBox.setY(cy - 22);
            timeBox.setY(cy + 14);
            startButton.setY(cy + 44);
            cancelButton.setY(cy + 44);
            g.fill(cx - 90, cy - 70, cx + 90, cy + 76, 0xF0141420);
            g.fill(cx - 90, cy - 70, cx + 90, cy - 68, 0xFFFFD700);
            g.renderItem(item, cx - 8, cy - 62);
            g.drawCenteredString(font, item.getHoverName().getString(), cx, cy - 44, 0xFFFFFFFF);
            g.drawString(font, "Minimum bid", cx - 70, cy - 33, 0xFFAAAAAA);
            g.drawString(font, "Time (minutes)", cx - 70, cy + 3, 0xFFAAAAAA);
            g.drawCenteredString(font, error, cx, cy + 82, 0xFFFF5555);
            super.render(g, mouseX, mouseY, partialTick);
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }
    }

    private static int argb(int alpha, int rgb) {
        return (Math.max(0, Math.min(255, alpha)) << 24) | rgb;
    }
}
