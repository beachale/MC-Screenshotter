package com.panshot.spectatorcam;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.util.Locale;
import net.minecraft.client.MinecraftClient;

import static com.panshot.spectatorcam.PanoramaCaptureController.DEFAULT_PANORAMA_INTERVAL_SECONDS;
import static com.panshot.spectatorcam.SingleCaptureController.DEFAULT_SINGLE_INTERVAL_SECONDS;
import static com.panshot.spectatorcam.SpectatorCamClient.PANORAMA_CONTROLLER;
import static com.panshot.spectatorcam.SpectatorCamClient.SINGLE_CONTROLLER;

final class PerspectiveClipboard {
    private PerspectiveClipboard() {
    }

    enum PerspectiveImportMode {
        AUTO,
        SINGLE,
        PANORAMA
    }

    record PerspectiveReverserState(
        double cameraX,
        double cameraY,
        double cameraZ,
        double cameraYaw,
        double cameraPitch,
        double cameraFov,
        double cameraYawSpeed,
        int screenWidth,
        int screenHeight,
        double imageScale,
        double imageScaleY,
        double frameCenterDx,
        double frameCenterDy,
        int frameCount,
        boolean panoramaFrameNames,
        double frameIntervalSeconds
    ) {
        private boolean looksLikePanorama() {
            double size = Math.max(screenWidth, screenHeight);
            boolean squareFrame = Math.abs(screenWidth - screenHeight) <= Math.max(2.0, size * 0.02);
            boolean yawStepped = frameCount >= 2 && Math.abs(cameraYawSpeed) >= 1.0;
            return panoramaFrameNames || (yawStepped && squareFrame && Math.abs(cameraFov - 90.0) <= 5.0);
        }

        double singleIntervalSeconds() {
            return frameIntervalSeconds > 0.0 ? frameIntervalSeconds : DEFAULT_SINGLE_INTERVAL_SECONDS;
        }

        double panoramaIntervalSeconds() {
            if (frameIntervalSeconds > 0.0) {
                return frameIntervalSeconds * 6.0;
            }
            if (Math.abs(cameraYawSpeed) >= 1.0E-6) {
                return 540.0 / Math.abs(cameraYawSpeed);
            }
            return DEFAULT_PANORAMA_INTERVAL_SECONDS;
        }

        ReferenceTransform toReferenceTransform(int outputWidth, int outputHeight) {
            if (outputWidth == screenWidth && outputHeight == screenHeight) {
                return new ReferenceTransform(screenWidth, screenHeight, imageScale, imageScaleY, frameCenterDx, frameCenterDy);
            }

            double scaleX = outputWidth / (double)screenWidth;
            double scaleY = outputHeight / (double)screenHeight;
            return new ReferenceTransform(
                outputWidth,
                outputHeight,
                imageScale * scaleX,
                imageScaleY * scaleY / scaleX,
                frameCenterDx * scaleX,
                frameCenterDy * scaleY
            );
        }
    }

    record ReferenceTransform(
        int screenWidth,
        int screenHeight,
        double imageScale,
        double imageScaleY,
        double frameCenterDx,
        double frameCenterDy
    ) {
        String toJson() {
            return "{\"screenWidth\":"
                + screenWidth
                + ",\"screenHeight\":"
                + screenHeight
                + ",\"imageScale\":"
                + formatJsonDouble(imageScale)
                + ",\"imageScaleY\":"
                + formatJsonDouble(imageScaleY)
                + ",\"frameCenterDx\":"
                + formatJsonDouble(frameCenterDx)
                + ",\"frameCenterDy\":"
                + formatJsonDouble(frameCenterDy)
                + "}";
        }
    }

    private static String formatJsonDouble(double value) {
        if (!Double.isFinite(value)) {
            return "0";
        }
        return Double.toString(value);
    }

    static int importPerspectiveClipboard(MinecraftClient client, PerspectiveImportMode mode) {
        String clipboard;
        try {
            clipboard = client.keyboard.getClipboard();
        } catch (RuntimeException exception) {
            ClientMessages.send(client, "Could not read clipboard: " + exception.getMessage());
            return 0;
        }

        if (clipboard == null || clipboard.isBlank()) {
            ClientMessages.send(client, "Clipboard is empty. Copy a PerspectiveReverser JSON state first.");
            return 0;
        }

        PerspectiveReverserState state;
        try {
            state = parsePerspectiveReverserState(clipboard);
        } catch (IllegalArgumentException exception) {
            ClientMessages.send(client, "Clipboard does not contain a usable PerspectiveReverser state: " + exception.getMessage());
            return 0;
        }

        PerspectiveImportMode resolvedMode = mode;
        if (resolvedMode == PerspectiveImportMode.AUTO) {
            resolvedMode = state.looksLikePanorama() ? PerspectiveImportMode.PANORAMA : PerspectiveImportMode.SINGLE;
        }

        if (resolvedMode == PerspectiveImportMode.PANORAMA) {
            return PANORAMA_CONTROLLER.importPerspectiveState(client, state);
        }
        return SINGLE_CONTROLLER.importPerspectiveState(client, state);
    }

    private static PerspectiveReverserState parsePerspectiveReverserState(String text) {
        JsonObject root;
        try {
            JsonElement element = JsonParser.parseString(text);
            if (!element.isJsonObject()) {
                throw new IllegalArgumentException("root value is not an object");
            }
            root = element.getAsJsonObject();
        } catch (JsonParseException exception) {
            throw new IllegalArgumentException("invalid JSON");
        }

        int screenWidth = requiredInt(root, "screenWidth");
        int screenHeight = requiredInt(root, "screenHeight");
        if (screenWidth <= 0 || screenHeight <= 0) {
            throw new IllegalArgumentException("screenWidth and screenHeight must be positive");
        }

        JsonArray frames = optionalArray(root, "frames");
        int frameCount = frames != null ? frames.size() : 0;
        boolean panoramaFrameNames = false;
        double frameIntervalSeconds = 0.0;
        double previousTime = Double.NaN;
        if (frames != null) {
            for (JsonElement frameElement : frames) {
                if (!frameElement.isJsonObject()) {
                    continue;
                }
                JsonObject frame = frameElement.getAsJsonObject();
                String name = optionalString(frame, "name", "");
                if (name.toLowerCase(Locale.ROOT).contains("panorama")) {
                    panoramaFrameNames = true;
                }
                double time = optionalDouble(frame, "time", Double.NaN);
                if (Double.isFinite(time)) {
                    if (Double.isFinite(previousTime) && frameIntervalSeconds <= 0.0) {
                        double delta = time - previousTime;
                        if (delta > 1.0E-6) {
                            frameIntervalSeconds = delta;
                        }
                    }
                    previousTime = time;
                }
            }
        }

        return new PerspectiveReverserState(
            requiredDouble(root, "cameraX"),
            requiredDouble(root, "cameraY"),
            requiredDouble(root, "cameraZ"),
            requiredDouble(root, "cameraYaw"),
            requiredDouble(root, "cameraPitch"),
            requiredDouble(root, "cameraFov"),
            optionalDouble(root, "cameraYawSpeed", 0.0),
            screenWidth,
            screenHeight,
            positiveOptionalDouble(root, "imageScale", 1.0),
            positiveOptionalDouble(root, "imageScaleY", 1.0),
            optionalDouble(root, "frameCenterDx", 0.0),
            optionalDouble(root, "frameCenterDy", 0.0),
            frameCount,
            panoramaFrameNames,
            frameIntervalSeconds
        );
    }

    private static JsonArray optionalArray(JsonObject object, String name) {
        JsonElement element = object.get(name);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : null;
    }

    private static String optionalString(JsonObject object, String name, String fallback) {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        try {
            return element.getAsString();
        } catch (RuntimeException exception) {
            return fallback;
        }
    }

    private static int requiredInt(JsonObject object, String name) {
        double value = requiredDouble(object, name);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(name + " is outside integer range");
        }
        return (int)Math.round(value);
    }

    private static double requiredDouble(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull()) {
            throw new IllegalArgumentException("missing " + name);
        }
        return finiteDouble(element, name);
    }

    private static double optionalDouble(JsonObject object, String name, double fallback) {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        try {
            return finiteDouble(element, name);
        } catch (IllegalArgumentException exception) {
            return fallback;
        }
    }

    private static double positiveOptionalDouble(JsonObject object, String name, double fallback) {
        double value = optionalDouble(object, name, fallback);
        return value > 0.0 ? value : fallback;
    }

    private static double finiteDouble(JsonElement element, String name) {
        double value;
        try {
            value = element.getAsDouble();
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException(name + " is not a number");
        }
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(name + " is not finite");
        }
        return value;
    }
}
