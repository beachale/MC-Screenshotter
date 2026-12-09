package com.panshot.spectatorcam;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.entity.Entity;

public final class SpectatorCamClient implements ClientModInitializer {

    static final PanoramaCaptureController PANORAMA_CONTROLLER = new PanoramaCaptureController();
    static final SingleCaptureController SINGLE_CONTROLLER = new SingleCaptureController();
    static final SpectatorCameraController CAMERA_CONTROLLER = new SpectatorCameraController();

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            CAMERA_CONTROLLER.tick(client);
            PANORAMA_CONTROLLER.tick(client);
            SINGLE_CONTROLLER.tick(client);
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> PanShotCommands.register(dispatcher));
    }

    public static boolean isPanShotCameraEntity(Entity entity) {
        return entity != null
            && (CAMERA_CONTROLLER.isCameraEntity(entity)
                || PANORAMA_CONTROLLER.isCameraEntity(entity)
                || SINGLE_CONTROLLER.isCameraEntity(entity));
    }
}
