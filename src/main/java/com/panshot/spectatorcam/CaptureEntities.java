package com.panshot.spectatorcam;

import com.mojang.authlib.GameProfile;
import java.util.UUID;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.OtherClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityPose;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.player.SkinTextures;
import net.minecraft.util.math.Vec3d;

final class CaptureEntities {
    private CaptureEntities() {
    }

    static Vec3d getStandingPlayerEyePos(ClientPlayerEntity player) {
        return new Vec3d(player.getX(), player.getY() + player.getEyeHeight(EntityPose.STANDING), player.getZ());
    }

    static OtherClientPlayerEntity createRenderPlayerEntity(
        ClientWorld world,
        UUID profileId,
        int entityId,
        ClientPlayerEntity sourcePlayer
    ) {
        GameProfile sourceProfile = sourcePlayer.getGameProfile();
        GameProfile renderProfile = new GameProfile(profileId, sourceProfile.name(), sourceProfile.properties());
        OtherClientPlayerEntity renderPlayer = new OtherClientPlayerEntity(world, renderProfile) {
            @Override
            public SkinTextures getSkin() {
                return sourcePlayer.getSkin();
            }
        };
        renderPlayer.setId(entityId);
        return renderPlayer;
    }

    static void syncRenderPlayerEntityState(ClientPlayerEntity source, OtherClientPlayerEntity target) {
        target.refreshPositionAndAngles(source.getX(), source.getY(), source.getZ(), source.getYaw(), source.getPitch());
        target.setYaw(source.getYaw());
        target.setPitch(source.getPitch());
        target.lastYaw = source.lastYaw;
        target.lastPitch = source.lastPitch;
        target.lastX = source.lastX;
        target.lastY = source.lastY;
        target.lastZ = source.lastZ;
        target.setVelocity(source.getVelocity());
        target.setOnGround(source.isOnGround());
        target.setSneaking(source.isSneaking());
        target.setSprinting(source.isSprinting());
        target.setSwimming(source.isSwimming());
        target.setPose(source.getPose());
        target.setHeadYaw(source.getHeadYaw());
        target.setBodyYaw(source.getBodyYaw());
        target.lastHeadYaw = source.lastHeadYaw;
        target.lastBodyYaw = source.lastBodyYaw;
        target.setInvisible(source.isInvisible());
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            target.equipStack(slot, source.getEquippedStack(slot));
        }
        if (source.isUsingItem()) {
            target.setCurrentHand(source.getActiveHand());
        } else {
            target.clearActiveItem();
        }
    }

    static void removeEntityIfPresent(ClientWorld world, int entityId) {
        try {
            world.removeEntity(entityId, Entity.RemovalReason.DISCARDED);
        } catch (RuntimeException ignored) {
            // Best-effort cleanup.
        }
    }
}
