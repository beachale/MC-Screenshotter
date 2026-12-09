package com.panshot.spectatorcam;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import java.nio.IntBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;
import org.lwjgl.system.MemoryUtil;

final class CaptureReadback {
    private CaptureReadback() {
    }

    private static final ExecutorService READBACK_CONVERT_EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "panshot-readback-convert");
        thread.setDaemon(true);
        return thread;
    });

    static void takeScreenshotAsyncFast(MinecraftClient client, Framebuffer framebuffer, Consumer<NativeImage> consumer) {
        GpuTexture colorAttachment = framebuffer.getColorAttachment();
        if (colorAttachment == null) {
            throw new IllegalStateException("Tried to capture screenshot of an incomplete framebuffer");
        }

        int width = framebuffer.textureWidth;
        int height = framebuffer.textureHeight;
        int pixelSize = colorAttachment.getFormat().pixelSize();
        if (pixelSize != Integer.BYTES) {
            ScreenshotRecorder.takeScreenshot(framebuffer, consumer);
            return;
        }
        int pixelCount = width * height;
        int requiredBytes = pixelCount * pixelSize;
        GpuBuffer gpuBuffer = RenderSystem.getDevice().createBuffer(() -> "PanShot readback buffer", 9, requiredBytes);
        CommandEncoder commandEncoder = RenderSystem.getDevice().createCommandEncoder();
        commandEncoder.copyTextureToBuffer(colorAttachment, gpuBuffer, 0, () -> {
            GpuBuffer.MappedView mappedView;
            try {
                mappedView = commandEncoder.mapBuffer(gpuBuffer, true, false);
            } catch (RuntimeException exception) {
                gpuBuffer.close();
                throw exception;
            }

            READBACK_CONVERT_EXECUTOR.execute(() -> {
                NativeImage image = null;
                RuntimeException failure = null;
                try {
                    IntBuffer intBuffer = mappedView.data().asIntBuffer();
                    image = new NativeImage(width, height, false);
                    copyReadbackToNativeImage(intBuffer, image, width, height);
                } catch (RuntimeException exception) {
                    if (image != null) {
                        image.close();
                        image = null;
                    }
                    failure = exception;
                }
                NativeImage completedImage = image;
                RuntimeException capturedFailure = failure;
                client.execute(() -> {
                    RuntimeException unmapFailure = null;
                    try {
                        mappedView.close();
                    } catch (RuntimeException exception) {
                        unmapFailure = exception;
                    } finally {
                        gpuBuffer.close();
                    }

                    if (unmapFailure != null) {
                        if (completedImage != null) {
                            completedImage.close();
                        }
                        unmapFailure.printStackTrace();
                        ScreenshotRecorder.takeScreenshot(framebuffer, consumer);
                        return;
                    }

                    if (completedImage != null) {
                        consumer.accept(completedImage);
                    } else {
                        if (capturedFailure != null) {
                            capturedFailure.printStackTrace();
                        }
                        ScreenshotRecorder.takeScreenshot(framebuffer, consumer);
                    }
                });
            });
        }, 0);
    }

    private static void copyReadbackToNativeImage(IntBuffer readbackPixels, NativeImage image, int width, int height) {
        int[] rowPixels = new int[width];
        IntBuffer imagePixels = MemoryUtil.memIntBuffer(image.imageId(), width * height);
        for (int y = 0; y < height; y++) {
            readbackPixels.position(y * width);
            readbackPixels.get(rowPixels, 0, width);
            for (int x = 0; x < width; x++) {
                rowPixels[x] |= 0xFF000000;
            }

            imagePixels.position((height - y - 1) * width);
            imagePixels.put(rowPixels, 0, width);
        }
    }
}
