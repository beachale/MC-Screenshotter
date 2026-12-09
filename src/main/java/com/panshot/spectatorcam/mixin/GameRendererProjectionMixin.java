package com.panshot.spectatorcam.mixin;

import com.panshot.spectatorcam.GameRendererProjection;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.GameRenderer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GameRenderer.class)
abstract class GameRendererProjectionMixin implements GameRendererProjection {
    @Shadow
    @Final
    private Camera camera;

    @Shadow
    public abstract Matrix4f getBasicProjectionMatrix(float fov);

    @Unique
    private Matrix4fc spectatorcam$captureProjection;

    @Override
    public void spectatorcam$setCaptureProjection(Matrix4fc projection) {
        spectatorcam$captureProjection = projection;
    }

    @ModifyArg(method = "renderWorld", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/render/RawProjectionMatrix;set(Lorg/joml/Matrix4f;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"))
    private Matrix4f spectatorcam$projectCapturedWorld(Matrix4f projection) {
        return spectatorcam$captureProjection == null ? projection : projection.set(spectatorcam$calibratedProjection());
    }

    @Inject(method = "getProjectionMatrix", at = @At("RETURN"), cancellable = true)
    private void spectatorcam$projectCaptureFrustum(float fov, CallbackInfoReturnable<Matrix4f> callback) {
        if (spectatorcam$captureProjection != null) {
            callback.setReturnValue(spectatorcam$calibratedProjection());
        }
    }

    @Unique
    private Matrix4f spectatorcam$calibratedProjection() {
        Matrix4f projection = new Matrix4f(spectatorcam$captureProjection);
        Matrix4f depth = getBasicProjectionMatrix(90);
        // Clip W is positive depth along the solved camera axis. Apply the
        // game's near/far mapping, then cancel its separate view rotation.
        return projection.m02(-depth.m22() * projection.m03())
            .m12(-depth.m22() * projection.m13())
            .m22(-depth.m22() * projection.m23())
            .m32(depth.m32())
            .rotate(camera.getRotation());
    }
}
