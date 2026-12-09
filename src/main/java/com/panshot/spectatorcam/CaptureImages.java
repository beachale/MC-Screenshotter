package com.panshot.spectatorcam;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferInt;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.IntBuffer;
import javax.imageio.ImageIO;
import net.minecraft.client.texture.NativeImage;
import org.lwjgl.system.MemoryUtil;

final class CaptureImages {
    private CaptureImages() {
    }

    static final double MIN_DOWNSCALE_FACTOR = 1.0;

    private static final int[] ARGB_BAND_MASKS = {0x00FF0000, 0x0000FF00, 0x000000FF, 0xFF000000};
    private static final ColorModel ARGB_COLOR_MODEL = ColorModel.getRGBdefault();
    private static final int PNG_INITIAL_BUFFER_LIMIT = 64 * 1024 * 1024;

    static byte[] encodePngBytes(BufferedImage bufferedImage) throws IOException {
        int width = bufferedImage.getWidth();
        int height = bufferedImage.getHeight();
        try (ByteArrayOutputStream output = new ByteArrayOutputStream(initialPngBufferSize(width, height))) {
            if (!ImageIO.write(bufferedImage, "png", output)) {
                throw new IOException("No PNG image writer available.");
            }
            return output.toByteArray();
        }
    }

    private static int initialPngBufferSize(int width, int height) {
        long estimate = Math.max(1024L, ((long)width * height) / 2L);
        return (int)Math.min(estimate, PNG_INITIAL_BUFFER_LIMIT);
    }

    static BufferedImage toBufferedImage(NativeImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        return createArgbImage(width, height, image.copyPixelsArgb());
    }

    static BufferedImage createArgbImage(int width, int height) {
        return new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
    }

    private static BufferedImage createArgbImage(int width, int height, int[] pixels) {
        DataBufferInt buffer = new DataBufferInt(pixels, pixels.length);
        WritableRaster raster = Raster.createPackedRaster(buffer, width, height, width, ARGB_BAND_MASKS, null);
        return new BufferedImage(ARGB_COLOR_MODEL, raster, false, null);
    }

    private static int[] argbPixels(BufferedImage image) {
        DataBuffer buffer = image.getRaster().getDataBuffer();
        if (buffer instanceof DataBufferInt intBuffer && intBuffer.getNumBanks() == 1) {
            return intBuffer.getData();
        }

        return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
    }

    private static int[] mutableArgbPixels(BufferedImage image) {
        DataBuffer buffer = image.getRaster().getDataBuffer();
        if (buffer instanceof DataBufferInt intBuffer && intBuffer.getNumBanks() == 1) {
            return intBuffer.getData();
        }

        throw new IllegalArgumentException("Expected a mutable integer ARGB image.");
    }

    static void copyNativeImageToArgbImage(NativeImage source, BufferedImage target, int targetX, int targetY) {
        int sourceWidth = source.getWidth();
        int sourceHeight = source.getHeight();
        int targetWidth = target.getWidth();
        int[] targetPixels = mutableArgbPixels(target);
        IntBuffer sourcePixels = MemoryUtil.memIntBuffer(source.imageId(), sourceWidth * sourceHeight);

        for (int y = 0; y < sourceHeight; y++) {
            int targetOffset = (targetY + y) * targetWidth + targetX;
            sourcePixels.get(targetPixels, targetOffset, sourceWidth);
            for (int i = targetOffset; i < targetOffset + sourceWidth; i++) {
                targetPixels[i] = abgrToArgb(targetPixels[i]);
            }
        }
    }

    private static int abgrToArgb(int abgr) {
        return (abgr & 0xFF00FF00)
            | ((abgr & 0x00FF0000) >>> 16)
            | ((abgr & 0x000000FF) << 16);
    }

    static int scaledDimension(int sourceDimension, double factor) {
        if (factor <= MIN_DOWNSCALE_FACTOR) {
            return sourceDimension;
        }
        int scaled = (int)Math.round(sourceDimension / factor);
        return Math.max(1, Math.min(sourceDimension, scaled));
    }

    static BufferedImage resizeBufferedImage(
        BufferedImage source,
        int targetWidth,
        int targetHeight,
        DownscaleInterpolation interpolation
    ) {
        if (source.getWidth() == targetWidth && source.getHeight() == targetHeight) {
            return source;
        }

        return switch (interpolation) {
            case NEAREST -> drawResizedImage(source, targetWidth, targetHeight, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            case BILINEAR -> drawResizedImage(source, targetWidth, targetHeight, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            case BICUBIC -> drawResizedImage(source, targetWidth, targetHeight, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            case BOX -> resizeBoxAveraging(source, targetWidth, targetHeight);
            case SUPERSAMPLE -> resizeSupersample(source, targetWidth, targetHeight);
        };
    }

    private static BufferedImage drawResizedImage(BufferedImage source, int targetWidth, int targetHeight, Object interpolationHint) {
        BufferedImage output = createArgbImage(targetWidth, targetHeight);
        Graphics2D graphics = output.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, interpolationHint);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.setRenderingHint(RenderingHints.KEY_ALPHA_INTERPOLATION, RenderingHints.VALUE_ALPHA_INTERPOLATION_QUALITY);
            graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        } finally {
            graphics.dispose();
        }
        return output;
    }

    private static BufferedImage resizeSupersample(BufferedImage source, int targetWidth, int targetHeight) {
        if (targetWidth >= source.getWidth() || targetHeight >= source.getHeight()) {
            return drawResizedImage(source, targetWidth, targetHeight, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        }

        BufferedImage current = source;
        boolean currentOwned = false;
        while (current.getWidth() / 2 >= targetWidth && current.getHeight() / 2 >= targetHeight) {
            int nextWidth = Math.max(targetWidth, current.getWidth() / 2);
            int nextHeight = Math.max(targetHeight, current.getHeight() / 2);
            BufferedImage next = drawResizedImage(current, nextWidth, nextHeight, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            if (currentOwned) {
                current.flush();
            }
            current = next;
            currentOwned = true;
        }

        if (current.getWidth() != targetWidth || current.getHeight() != targetHeight) {
            BufferedImage next = drawResizedImage(current, targetWidth, targetHeight, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            if (currentOwned) {
                current.flush();
            }
            current = next;
        }

        return current;
    }

    private static BufferedImage resizeBoxAveraging(BufferedImage source, int targetWidth, int targetHeight) {
        if (targetWidth >= source.getWidth() || targetHeight >= source.getHeight()) {
            return drawResizedImage(source, targetWidth, targetHeight, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        }

        int sourceWidth = source.getWidth();
        int sourceHeight = source.getHeight();
        int[] sourcePixels = argbPixels(source);
        int[] outputPixels = new int[targetWidth * targetHeight];

        double scaleX = (double)sourceWidth / targetWidth;
        double scaleY = (double)sourceHeight / targetHeight;

        for (int y = 0; y < targetHeight; y++) {
            double srcY0 = y * scaleY;
            double srcY1 = srcY0 + scaleY;
            int minY = (int)Math.floor(srcY0);
            int maxY = (int)Math.ceil(srcY1);
            int outputRow = y * targetWidth;

            for (int x = 0; x < targetWidth; x++) {
                double srcX0 = x * scaleX;
                double srcX1 = srcX0 + scaleX;
                int minX = (int)Math.floor(srcX0);
                int maxX = (int)Math.ceil(srcX1);

                double weightSum = 0.0;
                double alphaSum = 0.0;
                double redSum = 0.0;
                double greenSum = 0.0;
                double blueSum = 0.0;

                for (int srcY = minY; srcY < maxY; srcY++) {
                    if (srcY < 0 || srcY >= sourceHeight) {
                        continue;
                    }
                    double yCoverage = pixelCoverage(srcY, srcY0, srcY1);
                    if (yCoverage <= 0.0) {
                        continue;
                    }

                    int sourceRow = srcY * sourceWidth;
                    for (int srcX = minX; srcX < maxX; srcX++) {
                        if (srcX < 0 || srcX >= sourceWidth) {
                            continue;
                        }
                        double xCoverage = pixelCoverage(srcX, srcX0, srcX1);
                        double weight = xCoverage * yCoverage;
                        if (weight <= 0.0) {
                            continue;
                        }

                        int argb = sourcePixels[sourceRow + srcX];
                        int alpha = (argb >>> 24) & 0xFF;
                        int red = (argb >>> 16) & 0xFF;
                        int green = (argb >>> 8) & 0xFF;
                        int blue = argb & 0xFF;

                        weightSum += weight;
                        alphaSum += alpha * weight;
                        redSum += red * weight;
                        greenSum += green * weight;
                        blueSum += blue * weight;
                    }
                }

                if (weightSum <= 0.0) {
                    outputPixels[outputRow + x] = 0xFF000000;
                    continue;
                }

                int alpha = (int)Math.round(alphaSum / weightSum);
                int red = (int)Math.round(redSum / weightSum);
                int green = (int)Math.round(greenSum / weightSum);
                int blue = (int)Math.round(blueSum / weightSum);

                outputPixels[outputRow + x] =
                    ((alpha & 0xFF) << 24)
                        | ((red & 0xFF) << 16)
                        | ((green & 0xFF) << 8)
                        | (blue & 0xFF);
            }
        }

        return createArgbImage(targetWidth, targetHeight, outputPixels);
    }

    private static double pixelCoverage(int pixelIndex, double min, double max) {
        double pixelMin = pixelIndex;
        double pixelMax = pixelIndex + 1.0;
        return Math.max(0.0, Math.min(pixelMax, max) - Math.max(pixelMin, min));
    }
}
