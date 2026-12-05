package dev.payalert;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Random;

public class PayAlert implements ClientModInitializer {
    // Seconds into the animation when the impact happens, and total length
    private static final float HIT = 1.6f, END = 5.0f;

    private final ArrayDeque<PayParser.Payment> queue = new ArrayDeque<>();
    private PayParser.Payment current;
    private int tier;
    private long start;
    private boolean boomed;

    @Override
    public void onInitializeClient() {
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (overlay) return;
            ServerData server = Minecraft.getInstance().getCurrentServer();
            if (server == null || !server.ip.toLowerCase(Locale.ROOT).contains("donutsmp")) return;
            PayParser.Payment payment = PayParser.parse(message.getString());
            if (payment != null) Minecraft.getInstance().execute(() -> queue.add(payment));
        });

        // /paytest 1m, /paytest 10m, /paytest 100m, /paytest 1b
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                ClientCommandManager.literal("paytest").then(
                        ClientCommandManager.argument("amount", StringArgumentType.word()).executes(ctx -> {
                            String amount = StringArgumentType.getString(ctx, "amount").toUpperCase(Locale.ROOT);
                            queue.add(new PayParser.Payment("TestPlayer", amount));
                            return 1;
                        }))));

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

    // 0 = card only, 1 = TNT, 2 = meteor, 3 = black hole, 4 = planets
    static int tierOf(double v) {
        return v >= 1e9 ? 4 : v >= 1e8 ? 3 : v >= 1e7 ? 2 : v >= 1e6 ? 1 : 0;
    }

    private void render(GuiGraphics g, DeltaTracker delta) {
        if (current == null) {
            current = queue.poll();
            if (current == null) return;
            tier = tierOf(value(current.amount()));
            start = System.nanoTime();
            boomed = false;
            if (tier == 0) play(0);
            else if (tier == 1) sound(SimpleSoundInstance.forUI(SoundEvents.TNT_PRIMED, 1.0f));
            else if (tier == 3) sound(SimpleSoundInstance.forUI(SoundEvents.END_PORTAL_SPAWN, 0.7f));
        }

        float t = (System.nanoTime() - start) / 1e9f;
        if (t > END) {
            current = null;
            return;
        }
        if (tier > 0 && !boomed && t >= HIT) {
            boomed = true;
            play(tier);
        }

        int w = g.guiWidth(), h = g.guiHeight();
        int cx = w / 2, cy = h / 2;
        if (tier == 1) tnt(g, t, cx, cy, h);
        if (tier == 2) meteor(g, t, cx, cy, w, h);
        if (tier == 3) blackHole(g, t, cx, cy, h);
        if (tier == 4) planets(g, t, cx, cy, w, h);
        if (tier > 0 && t >= HIT) bigText(g, t - HIT, cx, cy);
        card(g, t, w);
    }

    private void play(int tier) {
        if (tier == 0) sound(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0f));
        else sound(SimpleSoundInstance.forUI(SoundEvents.GENERIC_EXPLODE, 1.25f - tier * 0.15f));
        if (tier == 4) sound(SimpleSoundInstance.forUI(SoundEvents.LIGHTNING_BOLT_THUNDER, 0.8f));
    }

    private void sound(SimpleSoundInstance instance) {
        Minecraft.getInstance().getSoundManager().play(instance);
    }

    private void tnt(GuiGraphics g, float t, int cx, int cy, int h) {
        if (t < HIT) {
            float p = Math.min(1, t / 0.8f);
            int size = h / 6;
            int x = cx - size / 2;
            int y = (int) (-size + (cy + size / 2f) * p * p) - size / 2;
            boolean white = t > 0.8f && ((int) (t * 6)) % 2 == 0;
            g.fill(x, y, x + size, y + size, white ? 0xFFFFFFFF : 0xFFD9361E);
            g.fill(x, y + size / 3, x + size, y + size * 2 / 3, 0xFFEFEFEF);
            g.drawCenteredString(Minecraft.getInstance().font, "TNT", cx, y + size / 2 - 4, 0xFF111111);
        } else {
            explosion(g, t - HIT, cx, cy, h * 0.7f, 90);
        }
    }

    private void meteor(GuiGraphics g, float t, int cx, int cy, int w, int h) {
        if (t < HIT) {
            float p = (t / HIT) * (t / HIT);
            float x = w * 1.05f + (cx - w * 1.05f) * p;
            float y = -h * 0.2f + (cy + h * 0.2f) * p;
            for (int i = 14; i > 0; i--) {
                int color = i > 7 ? 0x66FF3B00 : 0xAAFF9A00;
                circle(g, x + i * w * 0.018f, y - i * h * 0.022f, h * 0.09f * (1 - i / 18f), color);
            }
            circle(g, x, y, h * 0.1f, 0xFFFF7A00);
            circle(g, x, y, h * 0.075f, 0xFF5A3A2A);
            circle(g, x - h * 0.025f, y - h * 0.02f, h * 0.02f, 0xFF3A241A);
        } else {
            explosion(g, t - HIT, cx, cy, h * 0.95f, 160);
        }
    }

    private void blackHole(GuiGraphics g, float t, int cx, int cy, int h) {
        float grow = Math.min(1, t / HIT);
        float fade = t > END - 1 ? END - t : 1;
        float r = h * 0.18f * grow * fade;
        g.fill(0, 0, g.guiWidth(), h, argb((int) (150 * grow * fade), 0x05000A));
        circle(g, cx, cy, r * 1.35f, argb((int) (120 * fade), 0x8A2BE2));
        circle(g, cx, cy, r * 1.12f, argb((int) (220 * fade), 0xFFB347));
        circle(g, cx, cy, r, argb((int) (255 * fade), 0x000000));
        Random rnd = new Random(7);
        for (int i = 0; i < 220; i++) {
            float life = (rnd.nextFloat() + t * 0.45f) % 1f;
            float dist = r + (1 - life) * h * 0.55f;
            double a = rnd.nextFloat() * Math.PI * 2 + life * 5;
            int x = (int) (cx + Math.cos(a) * dist);
            int y = (int) (cy + Math.sin(a) * dist * 0.45f);
            g.fill(x, y, x + 2, y + 2, argb((int) (255 * life * fade), i % 3 == 0 ? 0xFFFFFF : 0xC07BFF));
        }
    }

    private void planets(GuiGraphics g, float t, int cx, int cy, int w, int h) {
        int[] colors = {0x9E9E9E, 0xE8B96B, 0x2E7DDB, 0xC1440E, 0xD8A47F, 0xE3C98B, 0x7AD7E0, 0x3F54BA};
        float[] sizes = {0.025f, 0.04f, 0.045f, 0.032f, 0.1f, 0.085f, 0.06f, 0.058f};
        if (t < HIT) {
            g.fill(0, 0, w, h, argb((int) (140 * Math.min(1, t * 2)), 0x02020C));
            float p = (t / HIT) * (t / HIT);
            for (int i = 0; i < colors.length; i++) {
                double a = i * Math.PI * 2 / colors.length + p * 2.5;
                float dist = (1 - p) * h * 0.6f;
                float x = cx + (float) Math.cos(a) * dist * 1.4f;
                float y = cy + (float) Math.sin(a) * dist * 0.75f;
                float r = h * sizes[i];
                circle(g, x, y, r, 0xFF000000 | colors[i]);
                circle(g, x - r * 0.3f, y - r * 0.3f, r * 0.35f, 0x55FFFFFF);
            }
        } else {
            for (int i = 0; i < 3; i++) {
                float s = t - HIT - i * 0.45f;
                if (s > 0) explosion(g, s, cx + (i - 1) * w / 6, cy + (i == 1 ? -h / 8 : h / 10), h * 0.9f, 110);
            }
            explosion(g, t - HIT, cx, cy, w * 0.7f, 200);
        }
    }

    private void explosion(GuiGraphics g, float s, float x, float y, float max, int sparks) {
        float p = Math.min(1, s / 1.4f);
        float out = 1 - (1 - p) * (1 - p) * (1 - p);
        int alpha = (int) (255 * (1 - p));
        if (s < 0.35f) g.fill(0, 0, g.guiWidth(), g.guiHeight(), argb((int) (170 * (1 - s / 0.35f)), 0xFFF2CC));
        if (alpha <= 0) return;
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
        if (scale <= 0.05f) return;
        g.pose().pushMatrix();
        g.pose().translate((float) cx, (float) cy);
        g.pose().scale(scale * 3, scale * 3);
        g.drawCenteredString(Minecraft.getInstance().font, current.player(), 0, -10, 0xFFFFFFFF);
        g.drawCenteredString(Minecraft.getInstance().font, "$" + current.amount(), 0, 2, 0xFF55FF55);
        g.pose().popMatrix();
    }

    private void card(GuiGraphics g, float t, int w) {
        float in = Math.min(1, t / 0.45f);
        float out = Math.max(0, (t - (END - 0.45f)) / 0.45f);
        float shown = (1 - (1 - in) * (1 - in) * (1 - in)) * (1 - out * out * out);
        int width = 160, height = 36;
        int x = (int) (w - (width + 8) * shown), y = 8;
        g.fill(x, y, x + width, y + height, 0xE6141420);
        g.fill(x, y, x + 3, y + height, 0xFF55FF55);
        g.fill(x + 3, y + height - 2, x + 3 + (int) ((width - 3) * (1 - t / END)), y + height, 0xFF55FF55);
        g.drawString(Minecraft.getInstance().font, current.player() + " paid you", x + 10, y + 8, 0xFFFFFFFF);
        g.drawString(Minecraft.getInstance().font, "$" + current.amount(), x + 10, y + 20, 0xFF55FF55);
    }

    private static int argb(int alpha, int rgb) {
        return (Math.max(0, Math.min(255, alpha)) << 24) | rgb;
    }
}
