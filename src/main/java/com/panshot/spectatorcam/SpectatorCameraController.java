package com.panshot.spectatorcam;

import com.mojang.authlib.GameProfile;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.OtherClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityPose;
import net.minecraft.util.math.Vec3d;

final class SpectatorCameraController {
    private static final UUID CAMERA_PROFILE_ID = UUID.fromString("f0d6643c-af19-4e1e-948d-a5d2d7e2f27b");

    private boolean enabled;
    private OtherClientPlayerEntity cameraEntity;
    private ClientWorld cameraWorld;

    boolean isCameraEntity(Entity entity) {
        return entity == cameraEntity;
    }

    void tick(MinecraftClient client) {
        if (!enabled) {
            return;
        }

        if (client.player == null || client.world == null) {
            disable(client, false);
            return;
        }

        if (cameraEntity == null || cameraWorld != client.world) {
            createOrResetCamera(client.world, client.player);
        }

        keepCameraStanding();

        if (client.getCameraEntity() != cameraEntity) {
            client.setCameraEntity(cameraEntity);
        }
    }

    int toggle(MinecraftClient client) {
        return enabled ? disable(client, true) : enable(client);
    }

    private int enable(MinecraftClient client) {
        if (client.player == null || client.world == null) {
            ClientMessages.send(client, "Join a world first.");
            return 0;
        }

        createOrResetCamera(client.world, client.player);
        enabled = true;
        client.setCameraEntity(cameraEntity);
        ClientMessages.send(client, "Enabled.");
        return 1;
    }

    private int disable(MinecraftClient client, boolean notify) {
        enabled = false;
        cameraEntity = null;
        cameraWorld = null;

        if (client.player != null) {
            client.setCameraEntity(client.player);
        } else {
            client.setCameraEntity(null);
        }

        if (notify) {
            ClientMessages.send(client, "Disabled.");
        }
        return 1;
    }

    private int teleport(MinecraftClient client, double x, double y, double z) {
        if (!ensureActive(client)) {
            return 0;
        }

        teleportInternal(x, y, z, cameraEntity.getYaw(), cameraEntity.getPitch());
        ClientMessages.send(client, String.format(Locale.ROOT, "Camera teleported to %.2f %.2f %.2f.", x, y, z));
        return 1;
    }

    private int printPosition(MinecraftClient client) {
        if (!ensureActive(client)) {
            return 0;
        }

        ClientMessages.send(client, String.format(
            Locale.ROOT,
            "Camera at %.2f %.2f %.2f (yaw %.1f, pitch %.1f).",
            cameraEntity.getX(),
            cameraEntity.getY(),
            cameraEntity.getZ(),
            cameraEntity.getYaw(),
            cameraEntity.getPitch()
        ));
        return 1;
    }

    private boolean ensureActive(MinecraftClient client) {
        if (!enabled || cameraEntity == null) {
            ClientMessages.send(client, "Enable camera first with /panshot.");
            return false;
        }

        if (client.player == null || client.world == null) {
            ClientMessages.send(client, "Join a world first.");
            return false;
        }

        if (cameraWorld != client.world) {
            createOrResetCamera(client.world, client.player);
            client.setCameraEntity(cameraEntity);
        }
        return true;
    }

    private void createOrResetCamera(ClientWorld world, ClientPlayerEntity player) {
        if (cameraEntity == null || cameraWorld != world) {
            GameProfile profile = new GameProfile(CAMERA_PROFILE_ID, "spectator_camera");
            cameraEntity = new OtherClientPlayerEntity(world, profile);
            cameraWorld = world;
        }

        cameraEntity.noClip = true;
        cameraEntity.setNoGravity(true);
        keepCameraStanding();
        teleportInternal(player.getX(), player.getY(), player.getZ(), player.getYaw(), player.getPitch());
    }

    private void keepCameraStanding() {
        cameraEntity.setSneaking(false);
        cameraEntity.setPose(EntityPose.STANDING);
    }

    private void teleportInternal(double x, double y, double z, float yaw, float pitch) {
        cameraEntity.refreshPositionAndAngles(x, y, z, yaw, pitch);
        cameraEntity.setVelocity(Vec3d.ZERO);
    }
}
