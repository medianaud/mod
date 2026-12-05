package dev.payalert;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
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
    private float topShown;

    // auction
    private ItemStack auctionItem;
    private double minBid;
    private long auctionEnd, soldAt;
    private final Map<String, Double> bids = new LinkedHashMap<>();

    // wheel
    private long wheelStart;
    private float wheelTarget;
    private boolean wheelWin;
    private boolean openAuctionMenu;

    private final ArrayDeque<PayParser.Payment> queue = new ArrayDeque<>();
    private PayParser.Payment current;
    private int tier;
    private long start;
    private boolean boomed;

    @Override
    public void onInitializeClient() {
        load();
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
            dispatcher.register(ClientCommandManager.literal("auction")
                    .then(ClientCommandManager.literal("hand").executes(ctx -> {
                        openAuctionMenu = true;
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("stop").executes(ctx -> {
                        if (auctionItem != null && soldAt == 0) finishAuction();
                        return 1;
                    })));
            dispatcher.register(ClientCommandManager.literal("wheel").executes(ctx -> {
                spin();
                return 1;
            }));
        });

        // the menu opens one tick later, after the chat box has closed
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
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
        topHud(g);
    }

    private void effects(GuiGraphics g) {
        if (current == null) {
            current = queue.poll();
            if (current == null) return;
            tier = tierOf(value(current.amount()));
            start = System.nanoTime();
            boomed = false;
            hit = HITS[tier];
            end = ENDS[tier];
            smallPlayed = 0;
            echoes = 0;
            if (tier == 0) play(0);
            else sound(SimpleSoundInstance.forUI(SoundEvents.END_PORTAL_SPAWN, 0.7f));
        }

        float t = (System.nanoTime() - start) / 1e9f;
        if (t > end) {
            current = null;
            return;
        }
        // sounds for the small impacts, the main hit and the echoes after it
        if (smallPlayed < SMALL[tier] && t >= smallTime(smallPlayed)) {
            smallPlayed++;
            sound(SimpleSoundInstance.forUI(SoundEvents.GENERIC_EXPLODE, 1.1f + smallPlayed % 3 * 0.2f));
        }
        if (tier > 0 && !boomed && t >= hit) {
            boomed = true;
            play(tier);
        }
        if (boomed && echoes < tier * 2 && t >= hit + 0.3f * (echoes + 1)) {
            echoes++;
            sound(SimpleSoundInstance.forUI(SoundEvents.GENERIC_EXPLODE, 0.6f + echoes % 4 * 0.2f));
        }

        int w = g.guiWidth(), h = g.guiHeight();
        int cx = w / 2, cy = h / 2;
        if (tier > 0) {
            float after = t - hit;
            float shake = after > 0 ? Math.max(0, 1 - after / 2f) * (4 + tier * 4) : t / hit * tier;
            g.pose().pushMatrix();
            g.pose().translate((float) Math.sin(t * 71) * shake, (float) Math.cos(t * 53) * shake);
            if (tier == 1) blackHole(g, t, cx, cy, w, h);
            if (tier == 2) planets(g, t, cx, cy, w, h);
            if (tier == 3) meteors(g, t, cx, cy, w, h);
            if (tier == 4) supernova(g, t, cx, cy, w, h);
            if (tier == 5) universe(g, t, cx, cy, w, h);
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
        if (tier == 0) sound(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0f));
        else sound(SimpleSoundInstance.forUI(SoundEvents.GENERIC_EXPLODE, 1.25f - tier * 0.15f));
        if (tier >= 2) sound(SimpleSoundInstance.forUI(SoundEvents.LIGHTNING_BOLT_THUNDER, 0.8f));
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
        sound(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.6f));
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

    private void topHud(GuiGraphics g) {
        Minecraft client = Minecraft.getInstance();
        boolean held = client.screen == null && client.options.keyShift.isDown();
        topShown += ((held ? 1 : 0) - topShown) * 0.15f;
        if (topShown < 0.02f) return;
        List<Map.Entry<String, Double>> list = ranked(totals);
        int rows = Math.min(5, list.size());
        int x = (int) (-160 + 168 * topShown), y = 40;
        g.fill(x, y, x + 150, y + 24 + Math.max(1, rows) * 13, 0xE0141420);
        g.fill(x, y, x + 150, y + 2, 0xFFFFD700);
        g.drawString(client.font, "Top donators", x + 8, y + 8, 0xFFFFD700);
        if (rows == 0) g.drawString(client.font, "Nobody yet", x + 8, y + 22, 0xFFAAAAAA);
        for (int i = 0; i < rows; i++) {
            String line = (i + 1) + ". " + list.get(i).getKey() + "  " + money(list.get(i).getValue());
            g.drawString(client.font, line, x + 8, y + 22 + i * 13, 0xFFFFFFFF);
        }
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
