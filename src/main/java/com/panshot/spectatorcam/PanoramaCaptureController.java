package com.panshot.spectatorcam;

import com.mojang.authlib.GameProfile;
import com.panshot.spectatorcam.PerspectiveClipboard.PerspectiveReverserState;
import com.panshot.spectatorcam.mixin.MinecraftClientAccessor;
import com.panshot.spectatorcam.mixin.WindowAccessor;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.SimpleFramebuffer;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.OtherClientPlayerEntity;
import net.minecraft.client.option.Perspective;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.client.util.Window;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.Vec3d;

import static com.panshot.spectatorcam.CaptureImages.MIN_DOWNSCALE_FACTOR;
import static com.panshot.spectatorcam.SpectatorCamClient.SINGLE_CONTROLLER;

final class PanoramaCaptureController implements PanoramaWebServer.StateProvider {
    static final double DEFAULT_PANORAMA_INTERVAL_SECONDS = 10.0;

    private static final PanoramaWebServer PANORAMA_WEB_SERVER = new PanoramaWebServer();

    private static final UUID PANORAMA_PROFILE_ID = UUID.fromString("4f83f6ac-6349-4f15-9f9b-4a0e5c2623ad");
    private static final UUID PANORAMA_RENDER_PLAYER_PROFILE_ID = UUID.fromString("2a89a050-bf8c-4187-b2c3-f1f008f6422f");
    private static final int PANORAMA_RENDER_PLAYER_ENTITY_ID = Integer.MIN_VALUE + 42;
    private static final int DEFAULT_PANORAMA_RESOLUTION = 1024;
    private static final int[] CUBEMAP_LAYOUT = {
        3, 1, 4,
        5, 0, 2
    };
    private static final String CUBEMAP_FILE_NAME = "panorama_cubemap.png";
    private static final double NUDGE_EPSILON = 1.0E-6;

    private enum DownscaleStage {
        FACES("faces"),
        CUBEMAP("cubemap");

        private final String label;

        DownscaleStage(String label) {
            this.label = label;
        }

        private static DownscaleStage parse(String token) {
            String normalized = token.toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "faces", "face", "pre", "before", "before_stitch", "prestitch" -> FACES;
                case "cubemap", "cube", "post", "after", "after_stitch", "poststitch" -> CUBEMAP;
                default -> null;
            };
        }
    }

    private volatile boolean running;
    private long tickCounter;
    private long intervalTicks;
    private long nextCycleTick;
    private long cycleStartTick;
    private int completedCycles;
    private int activeFaceIndex = -1;
    private boolean cycleInProgress;
    private int facesScheduledInCycle;
    private int pendingFaceCaptures;
    private long captureSessionId;
    private Vec3d origin = Vec3d.ZERO;
    private float baseYaw;
    private float basePitch;
    private OtherClientPlayerEntity panoramaEntity;
    private ClientWorld panoramaWorld;
    private OtherClientPlayerEntity panoramaRenderPlayerEntity;
    private ClientWorld panoramaRenderPlayerWorld;
    private Framebuffer vanillaMainFramebuffer;
    private SimpleFramebuffer panoramaRenderFramebuffer;
    private final NativeImage[] capturedFaces = new NativeImage[6];
    private volatile byte[] latestCubemapBytes;
    private volatile long latestCubemapTimestamp;
    private volatile PanoramaFollowTarget followTarget;
    private volatile boolean exportToDisk;
    private volatile boolean preciseCaptureMode;
    private volatile boolean renderPlayerEnabled;
    private volatile double captureNudgeDistance;
    private volatile int panoramaResolution = DEFAULT_PANORAMA_RESOLUTION;
    private int cyclePanoramaResolution = DEFAULT_PANORAMA_RESOLUTION;
    private volatile double downscaleFactor = MIN_DOWNSCALE_FACTOR;
    private volatile DownscaleStage downscaleStage = DownscaleStage.CUBEMAP;
    private volatile DownscaleInterpolation downscaleInterpolation = DownscaleInterpolation.BICUBIC;
    private final ExecutorService stitchExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "panshot-stitch");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean stitchInFlight = new AtomicBoolean(false);
    private long lastSkippedStitchMessageTick = Long.MIN_VALUE;

    void tick(MinecraftClient client) {
        if (!running) {
            return;
        }
        tickCounter++;

        if (client.player == null || client.world == null) {
            stopInternal(client, false, "Panorama capture stopped because no world is loaded.");
            return;
        }
        updateFollowTarget(client.player);

        if (panoramaEntity == null || panoramaWorld != client.world) {
            ensurePanoramaEntity(client.world);
        }

        if (!cycleInProgress && tickCounter < nextCycleTick) {
            return;
        }

        try {
            if (!cycleInProgress) {
                startCycle();
            }

            // 1.21.10 screenshot readback is async; avoid overlapping reads against the same render target.
            if (pendingFaceCaptures > 0) {
                return;
            }

            if (facesScheduledInCycle >= 6) {
                return;
            }

            if (!preciseCaptureMode && tickCounter < faceDueTick(facesScheduledInCycle)) {
                return;
            }

            schedulePanoramaFace(client, facesScheduledInCycle);
        } catch (Exception exception) {
            stopInternal(client, false, null);
            ClientMessages.send(client, "Panorama capture failed: " + exception.getMessage());
        }
    }

    int startAtPlayer(MinecraftClient client, double intervalSeconds) {
        if (client.player == null) {
            ClientMessages.send(client, "Join a world first.");
            return 0;
        }

        Vec3d eyePos = CaptureEntities.getStandingPlayerEyePos(client.player);
        return startAt(client, intervalSeconds, eyePos.x, eyePos.y, eyePos.z, client.player.getYaw(), 0.0f);
    }

    int startAt(MinecraftClient client, double intervalSeconds, double x, double y, double z, float yaw, float pitch) {
        if (client.player == null || client.world == null) {
            ClientMessages.send(client, "Join a world first.");
            return 0;
        }

        SINGLE_CONTROLLER.stop(client, false);
        origin = new Vec3d(x, y, z);
        baseYaw = yaw;
        basePitch = clampPitch(pitch);
        updateFollowTarget(client.player);
        intervalTicks = Math.max(1L, Math.round(intervalSeconds * 20.0));
        captureSessionId++;
        running = true;
        completedCycles = 0;
        cycleInProgress = false;
        facesScheduledInCycle = 0;
        pendingFaceCaptures = 0;
        activeFaceIndex = -1;
        clearCapturedFaces();
        cyclePanoramaResolution = panoramaResolution;
        nextCycleTick = tickCounter;
        cycleStartTick = tickCounter;
        ensurePanoramaEntity(client.world);
        ensureFramebuffers(client, cyclePanoramaResolution);
        vanillaMainFramebuffer = ((MinecraftClientAccessor)client).spectatorcam$getFramebuffer();

        try {
            String viewerUrl = PANORAMA_WEB_SERVER.ensureStarted(this);
            ClientMessages.sendViewerLink(client, "Panorama", viewerUrl);
        } catch (IOException exception) {
            ClientMessages.send(client, "Panorama viewer failed to start: " + exception.getMessage());
        }

        ClientMessages.send(client, String.format(
            Locale.ROOT,
            "Panorama capture started at %.3f %.3f %.3f every %.2f seconds (yaw %.1f, pitch %.1f, resolution %s, mode %s, downscale %s, nudge %s).",
            x,
            y,
            z,
            intervalTicks / 20.0,
            baseYaw,
            basePitch,
            describeActiveResolution(),
            preciseCaptureMode ? "precise" : "smooth",
            describeDownscale(),
            describeCaptureNudge()
        ));
        return 1;
    }

    int importPerspectiveState(MinecraftClient client, PerspectiveReverserState state) {
        int importedResolution = clampResolution(Math.min(state.screenWidth(), state.screenHeight()));
        panoramaResolution = importedResolution;
        if (Math.abs(state.cameraYawSpeed()) >= 1.0E-6) {
            preciseCaptureMode = false;
        }

        int result = startAt(
            client,
            Math.max(0.1, state.panoramaIntervalSeconds()),
            state.cameraX(),
            state.cameraY(),
            state.cameraZ(),
            (float)state.cameraYaw(),
            (float)state.cameraPitch()
        );
        if (result > 0) {
            ClientMessages.send(client, String.format(
                Locale.ROOT,
                "Imported PerspectiveReverser panorama from clipboard (%dx%d faces, fov %.1f).",
                importedResolution,
                importedResolution,
                state.cameraFov()
            ));
        }
        return result;
    }

    int stop(MinecraftClient client, boolean notify) {
        if (!running) {
            if (notify) {
                ClientMessages.send(client, "Panorama capture is not running.");
            }
            return 0;
        }

        stopInternal(client, notify, null);
        return 1;
    }

    int status(MinecraftClient client) {
        if (!running) {
            ClientMessages.send(client, "Panorama capture is not running.");
            return 1;
        }

        if (!preciseCaptureMode && cycleInProgress && activeFaceIndex >= 0) {
            ClientMessages.send(client, String.format(
                Locale.ROOT,
                "Running: capturing face %d/6 at %.3f %.3f %.3f (yaw %.1f, pitch %.1f, resolution %s, mode %s, downscale %s, nudge %s).",
                activeFaceIndex + 1,
                origin.x,
                origin.y,
                origin.z,
                baseYaw,
                basePitch,
                describeActiveResolution(),
                preciseCaptureMode ? "precise" : "smooth",
                describeDownscale(),
                describeCaptureNudge()
            ));
            return 1;
        }

        double seconds = Math.max(0.0, (nextCycleTick - tickCounter) / 20.0);
        ClientMessages.send(client, String.format(
            Locale.ROOT,
            "Running: next cycle in %.2f seconds from %.3f %.3f %.3f (yaw %.1f, pitch %.1f, resolution %s, mode %s, downscale %s, nudge %s).",
            seconds,
            origin.x,
            origin.y,
            origin.z,
            baseYaw,
            basePitch,
            describeActiveResolution(),
            preciseCaptureMode ? "precise" : "smooth",
            describeDownscale(),
            describeCaptureNudge()
        ));
        return 1;
    }

    private void startCycle() {
        cycleInProgress = true;
        cycleStartTick = tickCounter;
        facesScheduledInCycle = 0;
        pendingFaceCaptures = 0;
        activeFaceIndex = preciseCaptureMode ? -1 : 0;
        cyclePanoramaResolution = panoramaResolution;
        clearCapturedFaces();
    }

    private long faceDueTick(int faceIndex) {
        return cycleStartTick + (intervalTicks * faceIndex) / 6L;
    }

    private void schedulePanoramaFace(MinecraftClient client, int index) {
        long sessionId = captureSessionId;
        pendingFaceCaptures++;
        facesScheduledInCycle++;
        activeFaceIndex = facesScheduledInCycle >= 6 ? -1 : facesScheduledInCycle;

        try (RenderContext context = beginPanoramaRender(client)) {
            renderPanoramaFace(client, index, sessionId);
        } catch (Exception exception) {
            pendingFaceCaptures = Math.max(0, pendingFaceCaptures - 1);
            throw exception;
        }
    }

    int exportStatus(MinecraftClient client) {
        ClientMessages.send(client, "Panorama export is " + (exportToDisk ? "on" : "off") + ".");
        return 1;
    }

    int setExportEnabled(MinecraftClient client, boolean enabled) {
        exportToDisk = enabled;
        ClientMessages.send(client, "Panorama export " + (enabled ? "enabled" : "disabled") + ".");
        return 1;
    }

    int modeStatus(MinecraftClient client) {
        ClientMessages.send(client, "Panorama mode is " + (preciseCaptureMode ? "precise" : "smooth") + ".");
        return 1;
    }

    int setPreciseCaptureMode(MinecraftClient client, boolean precise) {
        preciseCaptureMode = precise;
        captureSessionId++;
        cycleInProgress = false;
        facesScheduledInCycle = 0;
        pendingFaceCaptures = 0;
        cycleStartTick = 0L;
        activeFaceIndex = -1;
        clearCapturedFaces();
        ClientMessages.send(client, "Panorama mode set to " + (precise ? "precise" : "smooth") + ".");
        return 1;
    }

    int renderPlayerStatus(MinecraftClient client) {
        ClientMessages.send(client, "Panorama renderplayer is " + (renderPlayerEnabled ? "on" : "off") + ".");
        return 1;
    }

    int setRenderPlayerEnabled(MinecraftClient client, boolean enabled) {
        renderPlayerEnabled = enabled;
        if (client.world != null && !enabled) {
            CaptureEntities.removeEntityIfPresent(client.world, PANORAMA_RENDER_PLAYER_ENTITY_ID);
        }
        panoramaRenderPlayerEntity = null;
        panoramaRenderPlayerWorld = null;
        ClientMessages.send(client, "Panorama renderplayer " + (enabled ? "enabled" : "disabled") + ".");
        return 1;
    }

    int captureNudgeStatus(MinecraftClient client) {
        ClientMessages.send(client, "Panorama nudge is " + describeCaptureNudge() + ".");
        return 1;
    }

    int disableCaptureNudge(MinecraftClient client) {
        captureNudgeDistance = 0.0;
        ClientMessages.send(client, "Panorama nudge disabled.");
        return 1;
    }

    int setCaptureNudge(MinecraftClient client, double distance) {
        captureNudgeDistance = distance;
        ClientMessages.send(client, "Panorama nudge set to " + describeCaptureNudge() + ".");
        return 1;
    }

    int resolutionStatus(MinecraftClient client) {
        ClientMessages.send(client, "Panorama resolution is " + describeConfiguredResolution() + ".");
        return 1;
    }

    int setResolution(MinecraftClient client, int size) {
        panoramaResolution = clampResolution(size);
        if (running) {
            ClientMessages.send(client, "Panorama resolution set to " + describeConfiguredResolution() + " (applies next cycle).");
        } else {
            ClientMessages.send(client, "Panorama resolution set to " + describeConfiguredResolution() + ".");
        }
        return 1;
    }

    int downscaleStatus(MinecraftClient client) {
        ClientMessages.send(client, "Panorama downscale is " + describeDownscale() + ".");
        return 1;
    }

    int disableDownscale(MinecraftClient client) {
        downscaleFactor = MIN_DOWNSCALE_FACTOR;
        ClientMessages.send(client, "Panorama downscale disabled.");
        return 1;
    }

    int setDownscale(MinecraftClient client, double factor, String stageToken, String interpolationToken) {
        DownscaleStage resolvedStage = downscaleStage;
        if (stageToken != null) {
            resolvedStage = DownscaleStage.parse(stageToken);
            if (resolvedStage == null) {
                ClientMessages.send(client, "Unknown downscale stage '" + stageToken + "'. Use: faces or cubemap.");
                return 0;
            }
        }

        DownscaleInterpolation resolvedInterpolation = downscaleInterpolation;
        if (interpolationToken != null) {
            resolvedInterpolation = DownscaleInterpolation.parse(interpolationToken);
            if (resolvedInterpolation == null) {
                ClientMessages.send(client, "Unknown interpolation '" + interpolationToken + "'. Use: nearest, bilinear, bicubic, cubic, box, supersample.");
                return 0;
            }
        }

        downscaleFactor = Math.max(MIN_DOWNSCALE_FACTOR, factor);
        downscaleStage = resolvedStage;
        downscaleInterpolation = resolvedInterpolation;
        ClientMessages.send(client, "Panorama downscale set to " + describeDownscale() + ".");
        return 1;
    }

    private String describeDownscale() {
        double factor = downscaleFactor;
        if (factor <= MIN_DOWNSCALE_FACTOR) {
            return "off";
        }

        return String.format(
            Locale.ROOT,
            "%.2fx (%s, %s)",
            factor,
            downscaleStage.label,
            downscaleInterpolation.label
        );
    }

    private String describeCaptureNudge() {
        double nudge = captureNudgeDistance;
        if (Math.abs(nudge) <= NUDGE_EPSILON) {
            return "off";
        }

        return String.format(Locale.ROOT, "%+.4f blocks", nudge);
    }

    private String describeConfiguredResolution() {
        return panoramaResolution + "x" + panoramaResolution;
    }

    private String describeActiveResolution() {
        return cyclePanoramaResolution + "x" + cyclePanoramaResolution;
    }

    private int clampResolution(int size) {
        return Math.max(16, Math.min(8192, size));
    }

    private RenderContext beginPanoramaRender(MinecraftClient client) {
        int faceResolution = cyclePanoramaResolution;
        ensureFramebuffers(client, faceResolution);

        MinecraftClientAccessor clientAccessor = (MinecraftClientAccessor)client;
        Framebuffer currentFramebuffer = clientAccessor.spectatorcam$getFramebuffer();
        if (vanillaMainFramebuffer == null || vanillaMainFramebuffer == panoramaRenderFramebuffer) {
            vanillaMainFramebuffer = currentFramebuffer;
        }
        Framebuffer mainFramebuffer = currentFramebuffer == panoramaRenderFramebuffer && vanillaMainFramebuffer != null
            ? vanillaMainFramebuffer
            : currentFramebuffer;
        Entity previousCameraEntity = client.getCameraEntity();
        Perspective previousPerspective = client.options.getPerspective();
        int previousFov = client.options.getFov().getValue();
        boolean previousPanoramaMode = client.gameRenderer.isRenderingPanorama();
        Window window = client.getWindow();
        WindowAccessor windowAccessor = (WindowAccessor)(Object)window;
        int previousWindowWidth = window.getWidth();
        int previousWindowHeight = window.getHeight();
        int previousFramebufferWidth = window.getFramebufferWidth();
        int previousFramebufferHeight = window.getFramebufferHeight();
        ClientWorld renderPlayerWorld = null;
        boolean renderPlayerAdded = false;

        try {
            windowAccessor.spectatorcam$setWidth(faceResolution);
            windowAccessor.spectatorcam$setHeight(faceResolution);
            window.setFramebufferWidth(faceResolution);
            window.setFramebufferHeight(faceResolution);

            if (renderPlayerEnabled && client.player != null && client.world != null) {
                CaptureEntities.removeEntityIfPresent(client.world, PANORAMA_RENDER_PLAYER_ENTITY_ID);
                OtherClientPlayerEntity renderPlayer = ensureRenderPlayerEntity(client.world, client.player);
                CaptureEntities.syncRenderPlayerEntityState(client.player, renderPlayer);
                client.world.addEntity(renderPlayer);
                renderPlayerWorld = client.world;
                renderPlayerAdded = true;
            }

            clientAccessor.spectatorcam$setFramebuffer(panoramaRenderFramebuffer);
            client.setCameraEntity(panoramaEntity);
            client.options.setPerspective(Perspective.FIRST_PERSON);
            client.options.getFov().setValue(90);
            client.gameRenderer.setRenderingPanorama(true);

            return new RenderContext(
                client,
                clientAccessor,
                mainFramebuffer,
                previousCameraEntity,
                previousPerspective,
                previousFov,
                previousPanoramaMode,
                window,
                windowAccessor,
                previousWindowWidth,
                previousWindowHeight,
                previousFramebufferWidth,
                previousFramebufferHeight,
                renderPlayerWorld,
                renderPlayerAdded
            );
        } catch (RuntimeException exception) {
            try {
                clientAccessor.spectatorcam$setFramebuffer(mainFramebuffer);
            } catch (RuntimeException ignored) {
                // Best-effort rollback.
            }
            try {
                windowAccessor.spectatorcam$setWidth(previousWindowWidth);
                windowAccessor.spectatorcam$setHeight(previousWindowHeight);
                window.setFramebufferWidth(previousFramebufferWidth);
                window.setFramebufferHeight(previousFramebufferHeight);
            } catch (RuntimeException ignored) {
                // Best-effort rollback.
            }
            try {
                client.options.getFov().setValue(previousFov);
                client.options.setPerspective(previousPerspective);
                if (previousCameraEntity != null) {
                    client.setCameraEntity(previousCameraEntity);
                } else if (client.player != null) {
                    client.setCameraEntity(client.player);
                } else {
                    client.setCameraEntity(null);
                }
            } catch (RuntimeException ignored) {
                // Best-effort rollback.
            }
            try {
                client.gameRenderer.setRenderingPanorama(previousPanoramaMode);
            } catch (RuntimeException ignored) {
                // Best-effort rollback.
            }
            if (renderPlayerAdded && renderPlayerWorld != null) {
                CaptureEntities.removeEntityIfPresent(renderPlayerWorld, PANORAMA_RENDER_PLAYER_ENTITY_ID);
            }
            throw exception;
        }
    }

    private void renderPanoramaFace(MinecraftClient client, int index, long sessionId) {
        positionPanoramaEntity(yawForIndex(index), pitchForIndex(index));
        client.gameRenderer.renderWorld(RenderTickCounter.ONE);

        CaptureReadback.takeScreenshotAsyncFast(client, panoramaRenderFramebuffer, image -> onPanoramaFaceCaptured(client, sessionId, index, image));
    }

    private void onPanoramaFaceCaptured(MinecraftClient client, long sessionId, int index, NativeImage image) {
        boolean activeSession = sessionId == captureSessionId;
        try {
            if (!activeSession || !running) {
                image.close();
                return;
            }

            if (capturedFaces[index] != null) {
                capturedFaces[index].close();
            }
            capturedFaces[index] = image;
        } finally {
            if (activeSession) {
                pendingFaceCaptures = Math.max(0, pendingFaceCaptures - 1);
            }
        }

        if (!cycleInProgress || facesScheduledInCycle < 6 || pendingFaceCaptures > 0) {
            return;
        }

        cycleInProgress = false;
        activeFaceIndex = -1;
        completedCycles++;
        nextCycleTick = Math.max(tickCounter + 1L, cycleStartTick + intervalTicks);
        submitStitchJob(client, detachCapturedFaces());
    }

    private final class RenderContext implements AutoCloseable {
        private final MinecraftClient client;
        private final MinecraftClientAccessor clientAccessor;
        private final Framebuffer mainFramebuffer;
        private final Entity previousCameraEntity;
        private final Perspective previousPerspective;
        private final int previousFov;
        private final boolean previousPanoramaMode;
        private final Window window;
        private final WindowAccessor windowAccessor;
        private final int previousWindowWidth;
        private final int previousWindowHeight;
        private final int previousFramebufferWidth;
        private final int previousFramebufferHeight;
        private final ClientWorld renderPlayerWorld;
        private final boolean renderPlayerAdded;

        private RenderContext(
            MinecraftClient client,
            MinecraftClientAccessor clientAccessor,
            Framebuffer mainFramebuffer,
            Entity previousCameraEntity,
            Perspective previousPerspective,
            int previousFov,
            boolean previousPanoramaMode,
            Window window,
            WindowAccessor windowAccessor,
            int previousWindowWidth,
            int previousWindowHeight,
            int previousFramebufferWidth,
            int previousFramebufferHeight,
            ClientWorld renderPlayerWorld,
            boolean renderPlayerAdded
        ) {
            this.client = client;
            this.clientAccessor = clientAccessor;
            this.mainFramebuffer = mainFramebuffer;
            this.previousCameraEntity = previousCameraEntity;
            this.previousPerspective = previousPerspective;
            this.previousFov = previousFov;
            this.previousPanoramaMode = previousPanoramaMode;
            this.window = window;
            this.windowAccessor = windowAccessor;
            this.previousWindowWidth = previousWindowWidth;
            this.previousWindowHeight = previousWindowHeight;
            this.previousFramebufferWidth = previousFramebufferWidth;
            this.previousFramebufferHeight = previousFramebufferHeight;
            this.renderPlayerWorld = renderPlayerWorld;
            this.renderPlayerAdded = renderPlayerAdded;
        }

        @Override
        public void close() {
            client.gameRenderer.setRenderingPanorama(previousPanoramaMode);
            windowAccessor.spectatorcam$setWidth(previousWindowWidth);
            windowAccessor.spectatorcam$setHeight(previousWindowHeight);
            window.setFramebufferWidth(previousFramebufferWidth);
            window.setFramebufferHeight(previousFramebufferHeight);
            client.options.getFov().setValue(previousFov);
            client.options.setPerspective(previousPerspective);
            if (previousCameraEntity != null) {
                client.setCameraEntity(previousCameraEntity);
            } else if (client.player != null) {
                client.setCameraEntity(client.player);
            } else {
                client.setCameraEntity(null);
            }
            clientAccessor.spectatorcam$setFramebuffer(mainFramebuffer);
            if (renderPlayerAdded && renderPlayerWorld != null) {
                CaptureEntities.removeEntityIfPresent(renderPlayerWorld, PANORAMA_RENDER_PLAYER_ENTITY_ID);
            }
        }
    }

    private void submitStitchJob(MinecraftClient client, NativeImage[] faces) {
        if (!stitchInFlight.compareAndSet(false, true)) {
            closeFaces(faces);
            if (tickCounter - lastSkippedStitchMessageTick >= 100L) {
                lastSkippedStitchMessageTick = tickCounter;
                ClientMessages.send(client, "Skipped one panorama stitch to keep frame time stable.");
            }
            return;
        }

        stitchExecutor.execute(() -> {
            try {
                byte[] stitchedBytes = stitchCubemapBytes(faces);
                long modifiedTime = System.currentTimeMillis();
                boolean exportSnapshot = exportToDisk;
                Path exportPath = null;
                if (exportSnapshot) {
                    Path screenshotsDir = client.runDirectory.toPath().resolve(ScreenshotRecorder.SCREENSHOTS_DIRECTORY);
                    Files.createDirectories(screenshotsDir);
                    exportPath = screenshotsDir.resolve(CUBEMAP_FILE_NAME);
                    Files.write(exportPath, stitchedBytes);
                }

                latestCubemapBytes = stitchedBytes;
                latestCubemapTimestamp = modifiedTime;
            } catch (Exception exception) {
                client.execute(() -> ClientMessages.send(client, "Panorama stitch failed: " + exception.getMessage()));
            } finally {
                closeFaces(faces);
                stitchInFlight.set(false);
            }
        });
    }

    private byte[] stitchCubemapBytes(NativeImage[] faces) throws IOException {
        double factor = downscaleFactor;
        DownscaleStage stage = downscaleStage;
        DownscaleInterpolation interpolation = downscaleInterpolation;
        int sourceFaceSize = faces[0].getWidth();
        int stitchedFaceSize = sourceFaceSize;
        if (factor > MIN_DOWNSCALE_FACTOR && stage == DownscaleStage.FACES) {
            stitchedFaceSize = CaptureImages.scaledDimension(sourceFaceSize, factor);
        }

        BufferedImage stitched = CaptureImages.createArgbImage(stitchedFaceSize * 3, stitchedFaceSize * 2);
        try {
            if (stitchedFaceSize == sourceFaceSize) {
                copyFacesIntoCubemap(faces, stitched, stitchedFaceSize);
            } else {
                drawResizedFacesIntoCubemap(faces, stitched, stitchedFaceSize, interpolation);
            }

            BufferedImage output = stitched;
            if (factor > MIN_DOWNSCALE_FACTOR && stage == DownscaleStage.CUBEMAP) {
                int targetWidth = CaptureImages.scaledDimension(stitched.getWidth(), factor);
                int targetHeight = CaptureImages.scaledDimension(stitched.getHeight(), factor);
                output = CaptureImages.resizeBufferedImage(stitched, targetWidth, targetHeight, interpolation);
            }

            try {
                return CaptureImages.encodePngBytes(output);
            } finally {
                if (output != stitched) {
                    output.flush();
                }
            }
        } finally {
            stitched.flush();
        }
    }

    private void copyFacesIntoCubemap(NativeImage[] faces, BufferedImage stitched, int faceSize) {
        for (int row = 0; row < 2; row++) {
            for (int col = 0; col < 3; col++) {
                int faceIndex = CUBEMAP_LAYOUT[row * 3 + col];
                try {
                    CaptureImages.copyNativeImageToArgbImage(faces[faceIndex], stitched, col * faceSize, row * faceSize);
                } finally {
                    closeFace(faces, faceIndex);
                }
            }
        }
    }

    private void drawResizedFacesIntoCubemap(
        NativeImage[] faces,
        BufferedImage stitched,
        int faceSize,
        DownscaleInterpolation interpolation
    ) {
        Graphics2D stitchedGraphics = stitched.createGraphics();
        try {
            for (int row = 0; row < 2; row++) {
                for (int col = 0; col < 3; col++) {
                    int faceIndex = CUBEMAP_LAYOUT[row * 3 + col];
                    try {
                        BufferedImage face = CaptureImages.toBufferedImage(faces[faceIndex]);
                        try {
                            BufferedImage sourceForDraw = CaptureImages.resizeBufferedImage(face, faceSize, faceSize, interpolation);
                            try {
                                stitchedGraphics.drawImage(
                                    sourceForDraw,
                                    col * faceSize,
                                    row * faceSize,
                                    null
                                );
                            } finally {
                                if (sourceForDraw != face) {
                                    sourceForDraw.flush();
                                }
                            }
                        } finally {
                            face.flush();
                        }
                    } finally {
                        closeFace(faces, faceIndex);
                    }
                }
            }
        } finally {
            stitchedGraphics.dispose();
        }
    }

    private NativeImage[] detachCapturedFaces() {
        for (int i = 0; i < capturedFaces.length; i++) {
            if (capturedFaces[i] == null) {
                throw new IllegalStateException("Missing captured face " + i);
            }
        }

        NativeImage[] cycleFaces = new NativeImage[capturedFaces.length];
        for (int i = 0; i < capturedFaces.length; i++) {
            cycleFaces[i] = capturedFaces[i];
            capturedFaces[i] = null;
        }
        return cycleFaces;
    }

    private float yawForIndex(int index) {
        return switch (index) {
            case 0, 4, 5 -> baseYaw;
            case 1 -> baseYaw + 90.0f;
            case 2 -> baseYaw + 180.0f;
            case 3 -> baseYaw + 270.0f;
            default -> throw new IllegalArgumentException("Unsupported panorama face index: " + index);
        };
    }

    private float pitchForIndex(int index) {
        return switch (index) {
            case 0, 1, 2, 3 -> basePitch;
            case 4 -> clampPitch(basePitch - 90.0f);
            case 5 -> clampPitch(basePitch + 90.0f);
            default -> throw new IllegalArgumentException("Unsupported panorama face index: " + index);
        };
    }

    private float clampPitch(float pitch) {
        return Math.max(-90.0f, Math.min(90.0f, pitch));
    }

    private void ensurePanoramaEntity(ClientWorld world) {
        if (panoramaEntity != null && panoramaWorld == world) {
            return;
        }

        panoramaEntity = new OtherClientPlayerEntity(world, new GameProfile(PANORAMA_PROFILE_ID, "panorama_camera"));
        panoramaEntity.noClip = true;
        panoramaEntity.setNoGravity(true);
        panoramaWorld = world;
    }

    private OtherClientPlayerEntity ensureRenderPlayerEntity(ClientWorld world, ClientPlayerEntity sourcePlayer) {
        if (panoramaRenderPlayerEntity != null && panoramaRenderPlayerWorld == world) {
            return panoramaRenderPlayerEntity;
        }
        panoramaRenderPlayerEntity = CaptureEntities.createRenderPlayerEntity(
            world,
            PANORAMA_RENDER_PLAYER_PROFILE_ID,
            PANORAMA_RENDER_PLAYER_ENTITY_ID,
            sourcePlayer
        );
        panoramaRenderPlayerWorld = world;
        return panoramaRenderPlayerEntity;
    }

    private void ensureFramebuffers(MinecraftClient client, int resolution) {
        if (panoramaRenderFramebuffer == null
            || panoramaRenderFramebuffer.textureWidth != resolution
            || panoramaRenderFramebuffer.textureHeight != resolution) {
            if (panoramaRenderFramebuffer != null) {
                panoramaRenderFramebuffer.delete();
            }
            panoramaRenderFramebuffer = new SimpleFramebuffer("panshot-panorama", resolution, resolution, true);
        }
    }

    private void positionPanoramaEntity(float yaw, float pitch) {
        Vec3d captureOrigin = applyDirectionalNudge(origin, yaw, pitch, captureNudgeDistance);
        // `origin.y` is treated as camera eye Y; convert to entity base Y for vanilla camera math.
        double entityY = captureOrigin.y - panoramaEntity.getStandingEyeHeight();
        panoramaEntity.refreshPositionAndAngles(captureOrigin.x, entityY, captureOrigin.z, yaw, pitch);
        panoramaEntity.setYaw(yaw);
        panoramaEntity.setPitch(pitch);
        panoramaEntity.lastYaw = yaw;
        panoramaEntity.lastPitch = pitch;
        panoramaEntity.lastX = captureOrigin.x;
        panoramaEntity.lastY = entityY;
        panoramaEntity.lastZ = captureOrigin.z;
        panoramaEntity.setVelocity(Vec3d.ZERO);
        panoramaEntity.setHeadYaw(yaw);
        panoramaEntity.setBodyYaw(yaw);
        panoramaEntity.lastHeadYaw = yaw;
        panoramaEntity.lastBodyYaw = yaw;
    }

    private static Vec3d applyDirectionalNudge(Vec3d position, float yaw, float pitch, double distance) {
        if (Math.abs(distance) <= NUDGE_EPSILON) {
            return position;
        }

        Vec3d direction = directionFromYawPitch(yaw, pitch);
        return position.add(direction.multiply(distance));
    }

    private static Vec3d directionFromYawPitch(float yaw, float pitch) {
        double yawRadians = Math.toRadians(yaw);
        double pitchRadians = Math.toRadians(pitch);
        double pitchCos = Math.cos(pitchRadians);
        double x = -Math.sin(yawRadians) * pitchCos;
        double y = -Math.sin(pitchRadians);
        double z = Math.cos(yawRadians) * pitchCos;
        return new Vec3d(x, y, z);
    }

    private void updateFollowTarget(ClientPlayerEntity player) {
        followTarget = PanoramaFollowTarget.from(
            origin,
            baseYaw,
            basePitch,
            new Vec3d(player.getX(), player.getEyeY(), player.getZ())
        );
    }

    private void stopInternal(MinecraftClient client, boolean notify, String reason) {
        captureSessionId++;
        running = false;
        intervalTicks = 0L;
        nextCycleTick = 0L;
        cycleStartTick = 0L;
        completedCycles = 0;
        cycleInProgress = false;
        facesScheduledInCycle = 0;
        pendingFaceCaptures = 0;
        activeFaceIndex = -1;
        followTarget = null;
        clearCapturedFaces();
        panoramaEntity = null;
        panoramaWorld = null;
        panoramaRenderPlayerEntity = null;
        panoramaRenderPlayerWorld = null;
        if (vanillaMainFramebuffer != null) {
            try {
                ((MinecraftClientAccessor)client).spectatorcam$setFramebuffer(vanillaMainFramebuffer);
            } catch (RuntimeException ignored) {
                // Best-effort rollback.
            }
        }

        if (panoramaRenderFramebuffer != null) {
            panoramaRenderFramebuffer.delete();
            panoramaRenderFramebuffer = null;
        }

        if (reason != null) {
            ClientMessages.send(client, reason);
        } else if (notify) {
            ClientMessages.send(client, "Panorama capture stopped.");
        }
    }

    boolean isCameraEntity(Entity entity) {
        return entity == panoramaEntity;
    }

    private void clearCapturedFaces() {
        for (int i = 0; i < capturedFaces.length; i++) {
            if (capturedFaces[i] != null) {
                capturedFaces[i].close();
                capturedFaces[i] = null;
            }
        }
    }

    private void closeFaces(NativeImage[] faces) {
        for (int i = 0; i < faces.length; i++) {
            closeFace(faces, i);
        }
    }

    private void closeFace(NativeImage[] faces, int index) {
        if (faces[index] != null) {
            faces[index].close();
            faces[index] = null;
        }
    }

    @Override
    public boolean isPanoramaRunning() {
        return running;
    }

    @Override
    public byte[] getLatestCubemapBytes() {
        return latestCubemapBytes;
    }

    @Override
    public long getLatestCubemapTimestamp() {
        return latestCubemapTimestamp;
    }

    @Override
    public String getFollowTargetJson() {
        PanoramaFollowTarget target = followTarget;
        return target == null ? null : target.toJson();
    }
}
