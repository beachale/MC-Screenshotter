package com.panshot.spectatorcam;

import java.net.URI;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.Text;

final class ClientMessages {
    private static final String MESSAGE_PREFIX = "[PanShot] ";

    private ClientMessages() {
    }

    static void send(MinecraftClient client, String message) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal(MESSAGE_PREFIX + message), false);
        }
    }

    static void sendViewerLink(MinecraftClient client, String label, String url) {
        if (client.player != null) {
            Text link = Text.literal(url).styled(style -> style
                .withUnderline(true)
                .withClickEvent(new ClickEvent.OpenUrl(URI.create(url))));
            client.player.sendMessage(Text.literal(MESSAGE_PREFIX + label + " viewer: ").append(link), false);
        }
    }
}
