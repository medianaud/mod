package dev.payalert;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;

import java.util.Locale;

public class PayAlert implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            // overlay = action bar text; skipped so one payment doesn't alert twice
            if (overlay) return;

            Minecraft client = Minecraft.getInstance();
            ServerData server = client.getCurrentServer();
            if (server == null || !server.ip.toLowerCase(Locale.ROOT).contains("donutsmp")) return;

            PayParser.Payment payment = PayParser.parse(message.getString());
            if (payment == null) return;

            client.execute(() -> {
                SystemToast.add(client.getToastManager(), new SystemToast.SystemToastId(),
                        Component.literal("You got paid!"),
                        Component.literal(payment.player() + " sent $" + payment.amount()));
                client.getSoundManager().play(
                        SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0f));
            });
        });
    }
}
