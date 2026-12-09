package com.panshot.spectatorcam;

import com.mojang.authlib.GameProfile;
import com.panshot.spectatorcam.PerspectiveClipboard.PerspectiveReverserState;
import com.panshot.spectatorcam.PerspectiveClipboard.ReferenceTransform;
import com.panshot.spectatorcam.mixin.GameRendererAccessor;
import com.panshot.spectatorcam.mixin.MinecraftClientAccessor;
import com.panshot.spectatorcam.mixin.WindowAccessor;
import java.awt.image.BufferedImage;
import java.io.IOException;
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
import net.minecraft.client.util.Window;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import static com.panshot.spectatorcam.CaptureImages.MIN_DOWNSCALE_FACTOR;
import static com.panshot.spectatorcam.SpectatorCamClient.PANORAMA_CONTROLLER;

final class SingleCaptureController implements SinglePreviewWebServer.StateProvider {
    static final double DEFAULT_SINGLE_INTERVAL_SECONDS = 1.0;

    private static final int DEFAULT_JPEG_COMPRESSION_AMOUNT = 25;
    private static final int DEFAULT_VIDEO_COMPRESSION_AMOUNT = 70;
    private static final int DEFAULT_OLD_YT_COMPRESSION_AMOUNT = 70;
    private static final int VIDEO_TRANSPORT_JPEG_COMPRESSION_AMOUNT = 10;

    private static final SinglePreviewWebServer SINGLE_WEB_SERVER = new SinglePreviewWebServer();

    private enum SingleDownscaleStage {
        IMAGE;

        private static SingleDownscaleStage parse(String token) {
            String normalized = token.toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "image", "single", "frame", "faces", "face", "cubemap", "cube",
                    "pre", "post", "before", "after", "before_stitch", "after_stitch",
                    "prestitch", "poststitch" -> IMAGE;
                default -> null;
            };
        }
    }

    private enum SingleCompressionMode {
        OFF,
        JPEG,
        VIDEO,
        OLD_YT
    }

    private static final UUID SINGLE_PROFILE_ID = UUID.fromString("d5d2f96a-8f54-4f75-92f1-a4051512e53b");
    private static final UUID SINGLE_RENDER_PLAYER_PROFILE_ID = UUID.fromString("fb3c2f64-a8d6-4a65-b5fb-c6d58f2ce6ca");
    private static final int SINGLE_RENDER_PLAYER_ENTITY_ID = Integer.MIN_VALUE + 43;
    private static final int DEFAULT_SINGLE_WIDTH = 1024;
    private static final int DEFAULT_SINGLE_HEIGHT = 1024;
    private static final int MIN_SINGLE_DIMENSION = 64;
    private static final int MAX_SINGLE_DIMENSION = 4096;
    private static final double DEFAULT_SINGLE_FOV = 90.0;
    private static final int VANILLA_SINGLE_FOV_BASE = 90;

    private volatile boolean running;
    private long tickCounter;
    private long intervalTicks;
    private long nextCaptureTick;
    private int completedCaptures;
    private boolean capturePending;
    private long captureSessionId;
    private Vec3d origin = Vec3d.ZERO;
    private float yaw;
    private float pitch;
    private OtherClientPlayerEntity singleEntity;
    private ClientWorld singleWorld;
    private OtherClientPlayerEntity singleRenderPlayerEntity;
    private ClientWorld singleRenderPlayerWorld;
    private SimpleFramebuffer singleRenderFramebuffer;
    private int captureWidth = DEFAULT_SINGLE_WIDTH;
    private int captureHeight = DEFAULT_SINGLE_HEIGHT;
    private double captureFov = DEFAULT_SINGLE_FOV;
    private volatile ReferenceTransform referenceTransform;
    private volatile CoordsFinderProject coordsFinderProject;
    private int coordsFinderDirection;
    private volatile double downscaleFactor = MIN_DOWNSCALE_FACTOR;
    private volatile DownscaleInterpolation downscaleInterpolation = DownscaleInterpolation.BICUBIC;
    private volatile SingleCompressionMode compressionMode = SingleCompressionMode.OFF;
    private volatile int jpegCompressionAmount = DEFAULT_JPEG_COMPRESSION_AMOUNT;
    private volatile int videoCompressionAmount = DEFAULT_VIDEO_COMPRESSION_AMOUNT;
    private volatile int oldYtCompressionAmount = DEFAULT_OLD_YT_COMPRESSION_AMOUNT;
    private volatile boolean renderPlayerEnabled;
    private volatile byte[] latestImageBytes;
    private volatile long latestImageTimestamp;
    private final VideoCompressionFilter videoCompressionFilter = new VideoCompressionFilter();
    private final ExecutorService encodeExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "panshot-single-encode");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean encodeInFlight = new AtomicBoolean(false);
    private long lastSkippedEncodeMessageTick = Long.MIN_VALUE;

    void tick(MinecraftClient client) {
        if (!running) {
            return;
        }
        tickCounter++;

        if (client.player == null || client.world == null) {
            stopInternal(client, false, "Single preview stopped because no world is loaded.");
            return;
        }

        if (singleEntity == null || singleWorld != client.world) {
            ensureSingleEntity(client.world);
        }

        if (capturePending || tickCounter < nextCaptureTick) {
            return;
        }

        try {
            long sessionId = captureSessionId;
            capturePending = true;
            nextCaptureTick = tickCounter + intervalTicks;
            captureSingleFrame(client, sessionId);
        } catch (Exception exception) {
            stopInternal(client, false, null);
            ClientMessages.send(client, "Single preview capture failed: " + exception.getMessage());
        }
    }

    int startAtPlayer(MinecraftClient client, double intervalSeconds) {
        if (client.player == null) {
            ClientMessages.send(client, "Join a world first.");
            return 0;
        }

        Vec3d eyePos = CaptureEntities.getStandingPlayerEyePos(client.player);
        return startAt(client, intervalSeconds, eyePos.x, eyePos.y, eyePos.z, client.player.getYaw(), client.player.getPitch());
    }

    int startAt(MinecraftClient client, double intervalSeconds, double x, double y, double z, float yaw, float pitch) {
        return startAt(client, intervalSeconds, x, y, z, yaw, pitch, null);
    }

    private int startAt(
        MinecraftClient client,
        double intervalSeconds,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        ReferenceTransform importedReferenceTransform
    ) {
        if (client.player == null || client.world == null) {
            ClientMessages.send(client, "Join a world first.");
            return 0;
        }

        PANORAMA_CONTROLLER.stop(client, false);
        coordsFinderProject = null;
        origin = new Vec3d(x, y, z);
        this.yaw = yaw;
        this.pitch = clampPitch(pitch);
        referenceTransform = importedReferenceTransform;
        intervalTicks = Math.max(1L, Math.round(intervalSeconds * 20.0));
        captureSessionId++;
        encodeExecutor.execute(videoCompressionFilter::reset);
        running = true;
        completedCaptures = 0;
        capturePending = false;
        nextCaptureTick = tickCounter;
        ensureSingleEntity(client.world);
        ensureFramebuffers(captureWidth, captureHeight);

        try {
            String viewerUrl = SINGLE_WEB_SERVER.ensureStarted(this);
            ClientMessages.sendViewerLink(client, "Single", viewerUrl);
        } catch (IOException exception) {
            ClientMessages.send(client, "Single viewer failed to start: " + exception.getMessage());
        }

        ClientMessages.send(client, String.format(
            Locale.ROOT,
            "Single preview started at %.3f %.3f %.3f every %.2f seconds (yaw %.1f, pitch %.1f, %dx%d, fov %s, downscale %s, compression %s, renderplayer %s).",
            x,
            y,
            z,
            intervalTicks / 20.0,
            this.yaw,
            this.pitch,
            captureWidth,
            captureHeight,
            formatFov(captureFov),
            describeDownscale(),
            describeCompression(),
            renderPlayerEnabled ? "on" : "off"
        ));
        return 1;
    }

    int importCoordsFinder(MinecraftClient client, CoordsFinderProject project) {
        if (client.player == null || client.world == null) {
            return 0;
        }
        if (project.width() != clampDimension(project.width()) || project.height() != clampDimension(project.height())) {
            ClientMessages.send(client, "WCF image dimensions must each be between "
                + MIN_SINGLE_DIMENSION + " and " + MAX_SINGLE_DIMENSION + " pixels.");
            return 0;
        }
        captureWidth = project.width();
        captureHeight = project.height();
        captureFov = project.fov();
        CoordsFinderProject.Anchor savedAnchor = project.anchor();
        BlockPos anchor = savedAnchor == null ? client.player.getBlockPos() : savedAnchor.block();
        int direction = savedAnchor == null ? 0 : savedAnchor.direction();
        Vec3d eye = savedAnchor == null ? project.eyeFromFeetBlock(anchor) : project.eyeAt(anchor, direction);
        float yaw = MathHelper.wrapDegrees(project.yaw() + direction);
        int result = startAt(client, DEFAULT_SINGLE_INTERVAL_SECONDS, eye.x, eye.y, eye.z, yaw, project.pitch());
        if (result > 0) {
            coordsFinderProject = project;
            coordsFinderDirection = direction;
            Text prompt = Text.literal("Change anchor block coordinates?").styled(style -> style.withUnderline(true)
                .withClickEvent(new ClickEvent.SuggestCommand("/panshot anchorblock ")));
            String anchorLabel = savedAnchor == null ? "Using your feet block at " : "Using scan anchor at ";
            client.player.sendMessage(Text.literal("[PanShot] " + anchorLabel + anchor.toShortString() + ". ").append(prompt), false);
        }
        return result;
    }

    int setAnchor(MinecraftClient client, BlockPos anchor, int direction) {
        CoordsFinderProject project = coordsFinderProject;
        if (project == null || client.world == null || client.world != singleWorld) {
            ClientMessages.send(client, "Load a WCF project first with /panshot load coordsfinder.wcf.");
            return 0;
        }
        if (!CoordsFinderProject.isScanDirection(direction)) {
            ClientMessages.send(client, "Scan direction must be 0, 90, 180 or 270 degrees.");
            return 0;
        }
        origin = project.eyeAt(anchor, direction);
        coordsFinderDirection = direction;
        yaw = MathHelper.wrapDegrees(project.yaw() + direction);
        nextCaptureTick = tickCounter;
        ClientMessages.send(client, "WCF anchor set to " + anchor.toShortString() + " with scan direction " + direction + " degrees.");
        return 1;
    }

    int importPerspectiveState(MinecraftClient client, PerspectiveReverserState state) {
        captureWidth = clampDimension(state.screenWidth());
        captureHeight = clampDimension(state.screenHeight());
        double importedFov = state.cameraFov();
        if (!isRenderableFov(importedFov)) {
            ClientMessages.send(client, "PerspectiveReverser single FOV must be a finite positive number.");
            return 0;
        }
        captureFov = importedFov;
        ReferenceTransform importedReferenceTransform = state.toReferenceTransform(captureWidth, captureHeight);

        int result = startAt(
            client,
            Math.max(0.1, state.singleIntervalSeconds()),
            state.cameraX(),
            state.cameraY(),
            state.cameraZ(),
            (float)state.cameraYaw(),
            (float)state.cameraPitch(),
            importedReferenceTransform
        );
        if (result > 0) {
            ClientMessages.send(client, String.format(
                Locale.ROOT,
                "Imported PerspectiveReverser single setup from clipboard (%dx%d, fov %s, reference frame %dx%d).",
                captureWidth,
                captureHeight,
                formatFov(captureFov),
                importedReferenceTransform.screenWidth(),
                importedReferenceTransform.screenHeight()
            ));
        }
        return result;
    }

    int stop(MinecraftClient client, boolean notify) {
        if (!running) {
            if (notify) {
                ClientMessages.send(client, "Single preview is not running.");
            }
            return 0;
        }

        stopInternal(client, notify, null);
        return 1;
    }

    int status(MinecraftClient client) {
        if (!running) {
            ClientMessages.send(client, "Single preview is not running.");
            return 1;
        }

        double seconds = Math.max(0.0, (nextCaptureTick - tickCounter) / 20.0);
        ClientMessages.send(client, String.format(
            Locale.ROOT,
            "Running: next frame in %.2f seconds from %.3f %.3f %.3f (yaw %.1f, pitch %.1f, frames %d, %dx%d, fov %s, downscale %s, compression %s, renderplayer %s).",
            seconds,
            origin.x,
            origin.y,
            origin.z,
            yaw,
            pitch,
            completedCaptures,
            captureWidth,
            captureHeight,
            formatFov(captureFov),
            describeDownscale(),
            describeCompression(),
            renderPlayerEnabled ? "on" : "off"
        ));
        return 1;
    }

    int resolutionStatus(MinecraftClient client) {
        ClientMessages.send(client, String.format(
            Locale.ROOT,
            "Single preview resolution is %dx%d.",
            captureWidth,
            captureHeight
        ));
        return 1;
    }

    int setResolution(MinecraftClient client, int width, int height) {
        captureWidth = clampDimension(width);
        captureHeight = clampDimension(height);
        referenceTransform = null;
        ClientMessages.send(client, String.format(
            Locale.ROOT,
            "Single preview resolution set to %dx%d.",
            captureWidth,
            captureHeight
        ));
        return 1;
    }

    int fovStatus(MinecraftClient client) {
        ClientMessages.send(client, String.format(Locale.ROOT, "Single preview FOV is %s.", formatFov(captureFov)));
        return 1;
    }

    int setFov(MinecraftClient client, double fov) {
        if (coordsFinderProject != null && fov >= 180) {
            ClientMessages.send(client, "WCF preview FOV must be below 180 degrees.");
            return 0;
        }
        if (!isRenderableFov(fov)) {
            ClientMessages.send(client, "Single preview FOV must be a finite positive number.");
            return 0;
        }
        captureFov = fov;
        ClientMessages.send(client, String.format(Locale.ROOT, "Single preview FOV set to %s.", formatFov(captureFov)));
        return 1;
    }

    int downscaleStatus(MinecraftClient client) {
        ClientMessages.send(client, "Single downscale is " + describeDownscale() + ".");
        return 1;
    }

    int disableDownscale(MinecraftClient client) {
        downscaleFactor = MIN_DOWNSCALE_FACTOR;
        ClientMessages.send(client, "Single downscale disabled.");
        return 1;
    }

    int setDownscale(MinecraftClient client, double factor, String stageToken, String interpolationToken) {
        DownscaleInterpolation resolvedInterpolation = downscaleInterpolation;
        if (stageToken != null && SingleDownscaleStage.parse(stageToken) == null) {
            DownscaleInterpolation interpolationAlias = interpolationToken == null ? DownscaleInterpolation.parse(stageToken) : null;
            if (interpolationAlias != null) {
                resolvedInterpolation = interpolationAlias;
            } else {
                ClientMessages.send(client, "Unknown downscale stage '" + stageToken + "'. Use: image, faces, or cubemap.");
                return 0;
            }
        }

        if (interpolationToken != null) {
            resolvedInterpolation = DownscaleInterpolation.parse(interpolationToken);
            if (resolvedInterpolation == null) {
                ClientMessages.send(client, "Unknown interpolation '" + interpolationToken + "'. Use: nearest, bilinear, bicubic, cubic, box, supersample.");
                return 0;
            }
        }

        downscaleFactor = Math.max(MIN_DOWNSCALE_FACTOR, factor);
        downscaleInterpolation = resolvedInterpolation;
        ClientMessages.send(client, "Single downscale set to " + describeDownscale() + ".");
        return 1;
    }

    private String describeDownscale() {
        double factor = downscaleFactor;
        if (factor <= MIN_DOWNSCALE_FACTOR) {
            return "off";
        }

        return String.format(
            Locale.ROOT,
            "%.2fx (%s)",
            factor,
            downscaleInterpolation.label
        );
    }

    int enableJpegCompression(MinecraftClient client) {
        compressionMode = SingleCompressionMode.JPEG;
        encodeExecutor.execute(videoCompressionFilter::reset);
        ClientMessages.send(client, "Single compression enabled: " + describeCompression() + ". Applies to the next captured frame.");
        return 1;
    }

    int setJpegCompression(MinecraftClient client, int compressionAmount) {
        jpegCompressionAmount = compressionAmount;
        compressionMode = SingleCompressionMode.JPEG;
        encodeExecutor.execute(videoCompressionFilter::reset);
        ClientMessages.send(client, "Single compression set to " + describeCompression() + ". Applies to the next captured frame.");
        return 1;
    }

    int enableVideoCompression(MinecraftClient client) {
        compressionMode = SingleCompressionMode.VIDEO;
        encodeExecutor.execute(videoCompressionFilter::reset);
        ClientMessages.send(client, "Single compression enabled: " + describeCompression() + ". Applies to the next captured frame.");
        return 1;
    }

    int setVideoCompression(MinecraftClient client, int compressionAmount) {
        videoCompressionAmount = compressionAmount;
        compressionMode = SingleCompressionMode.VIDEO;
        encodeExecutor.execute(videoCompressionFilter::reset);
        ClientMessages.send(client, "Single compression set to " + describeCompression() + ". Applies to the next captured frame.");
        return 1;
    }

    int enableOldYtCompression(MinecraftClient client) {
        compressionMode = SingleCompressionMode.OLD_YT;
        encodeExecutor.execute(videoCompressionFilter::reset);
        ClientMessages.send(client, "Single compression enabled: " + describeCompression() + ". Applies to the next captured frame.");
        return 1;
    }

    int setOldYtCompression(MinecraftClient client, int compressionAmount) {
        oldYtCompressionAmount = compressionAmount;
        compressionMode = SingleCompressionMode.OLD_YT;
        encodeExecutor.execute(videoCompressionFilter::reset);
        ClientMessages.send(client, "Single compression set to " + describeCompression() + ". Applies to the next captured frame.");
        return 1;
    }

    int disableCompression(MinecraftClient client) {
        compressionMode = SingleCompressionMode.OFF;
        encodeExecutor.execute(videoCompressionFilter::reset);
        ClientMessages.send(client, "Single compression disabled; using lossless PNG. Applies to the next captured frame.");
        return 1;
    }

    private String describeCompression() {
        return switch (compressionMode) {
            case OFF -> "off (lossless PNG)";
            case JPEG -> String.format(
                Locale.ROOT,
                "JPEG %d%% (quality %d%%)",
                jpegCompressionAmount,
                100 - jpegCompressionAmount
            );
            case VIDEO -> String.format(
                Locale.ROOT,
                "video %d%% (stateful low-bitrate emulation)",
                videoCompressionAmount
            );
            case OLD_YT -> String.format(
                Locale.ROOT,
                "YT %d%% (old 360p-style emulation)",
                oldYtCompressionAmount
            );
        };
    }

    int renderPlayerStatus(MinecraftClient client) {
        ClientMessages.send(client, "Single renderplayer is " + (renderPlayerEnabled ? "on" : "off") + ".");
        return 1;
    }

    int setRenderPlayerEnabled(MinecraftClient client, boolean enabled) {
        renderPlayerEnabled = enabled;
        ClientMessages.send(client, "Single renderplayer " + (enabled ? "enabled" : "disabled") + ".");
        return 1;
    }

    private void captureSingleFrame(MinecraftClient client, long sessionId) {
        try (RenderContext context = beginSingleRender(client)) {
            renderSingleFrame(client, sessionId);
        }
    }

    private RenderContext beginSingleRender(MinecraftClient client) {
        int width = captureWidth;
        int height = captureHeight;
        double targetFov = captureFov;
        float targetFovScale = fovScaleFor(targetFov);
        ensureFramebuffers(width, height);

        MinecraftClientAccessor clientAccessor = (MinecraftClientAccessor)client;
        GameRendererAccessor gameRendererAccessor = (GameRendererAccessor)client.gameRenderer;
        Framebuffer mainFramebuffer = clientAccessor.spectatorcam$getFramebuffer();
        Entity previousCameraEntity = client.getCameraEntity();
        Perspective previousPerspective = client.options.getPerspective();
        int previousFov = client.options.getFov().getValue();
        boolean previousRenderBlockOutline = gameRendererAccessor.spectatorcam$isRenderBlockOutline();
        float previousFovScale = gameRendererAccessor.spectatorcam$getFovScale();
        float previousOldFovScale = gameRendererAccessor.spectatorcam$getOldFovScale();
        boolean previousPanoramaMode = client.gameRenderer.isRenderingPanorama();
        boolean previousHudHidden = client.options.hudHidden;
        Window window = client.getWindow();
        WindowAccessor windowAccessor = (WindowAccessor)(Object)window;
        int previousWindowWidth = window.getWidth();
        int previousWindowHeight = window.getHeight();
        int previousFramebufferWidth = window.getFramebufferWidth();
        int previousFramebufferHeight = window.getFramebufferHeight();
        ClientWorld renderPlayerWorld = null;
        boolean renderPlayerAdded = false;

        windowAccessor.spectatorcam$setWidth(width);
        windowAccessor.spectatorcam$setHeight(height);
        window.setFramebufferWidth(width);
        window.setFramebufferHeight(height);

        clientAccessor.spectatorcam$setFramebuffer(singleRenderFramebuffer);

        client.setCameraEntity(singleEntity);
        client.options.setPerspective(Perspective.FIRST_PERSON);
        client.options.getFov().setValue(VANILLA_SINGLE_FOV_BASE);
        client.options.hudHidden = true;
        gameRendererAccessor.spectatorcam$setRenderBlockOutline(false);
        gameRendererAccessor.spectatorcam$setFovScale(targetFovScale);
        gameRendererAccessor.spectatorcam$setOldFovScale(targetFovScale);
        client.gameRenderer.setRenderingPanorama(false);
        if (renderPlayerEnabled && client.player != null && client.world != null) {
            CaptureEntities.removeEntityIfPresent(client.world, SINGLE_RENDER_PLAYER_ENTITY_ID);
            OtherClientPlayerEntity renderPlayer = ensureRenderPlayerEntity(client.world, client.player);
            CaptureEntities.syncRenderPlayerEntityState(client.player, renderPlayer);
            client.world.addEntity(renderPlayer);
            renderPlayerWorld = client.world;
            renderPlayerAdded = true;
        }

        return new RenderContext(
            client,
            clientAccessor,
            gameRendererAccessor,
            mainFramebuffer,
            previousCameraEntity,
            previousPerspective,
            previousFov,
            previousRenderBlockOutline,
            previousFovScale,
            previousOldFovScale,
            previousPanoramaMode,
            previousHudHidden,
            window,
            windowAccessor,
            previousWindowWidth,
            previousWindowHeight,
            previousFramebufferWidth,
            previousFramebufferHeight,
            renderPlayerWorld,
            renderPlayerAdded
        );
    }

    private void renderSingleFrame(MinecraftClient client, long sessionId) {
        positionSingleEntity(yaw, pitch);
        GameRendererProjection renderer = (GameRendererProjection)client.gameRenderer;
        CoordsFinderProject project = coordsFinderProject;
        if (project != null) {
            renderer.spectatorcam$setCaptureProjection(
                project.captureProjection().forCapture(coordsFinderDirection, project.fov(), captureFov)
            );
        }
        try {
            client.gameRenderer.renderWorld(RenderTickCounter.ONE);
        } finally {
            renderer.spectatorcam$setCaptureProjection(null);
        }
        CaptureReadback.takeScreenshotAsyncFast(client, singleRenderFramebuffer, image -> onSingleFrameCaptured(client, sessionId, image));
    }

    private void onSingleFrameCaptured(MinecraftClient client, long sessionId, NativeImage image) {
        if (sessionId != captureSessionId || !running) {
            image.close();
            return;
        }

        completedCaptures++;
        capturePending = false;
        submitEncodeJob(client, image);
    }

    private final class RenderContext implements AutoCloseable {
        private final MinecraftClient client;
        private final MinecraftClientAccessor clientAccessor;
        private final GameRendererAccessor gameRendererAccessor;
        private final Framebuffer mainFramebuffer;
        private final Entity previousCameraEntity;
        private final Perspective previousPerspective;
        private final int previousFov;
        private final boolean previousRenderBlockOutline;
        private final float previousFovScale;
        private final float previousOldFovScale;
        private final boolean previousPanoramaMode;
        private final boolean previousHudHidden;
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
            GameRendererAccessor gameRendererAccessor,
            Framebuffer mainFramebuffer,
            Entity previousCameraEntity,
            Perspective previousPerspective,
            int previousFov,
            boolean previousRenderBlockOutline,
            float previousFovScale,
            float previousOldFovScale,
            boolean previousPanoramaMode,
            boolean previousHudHidden,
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
            this.gameRendererAccessor = gameRendererAccessor;
            this.mainFramebuffer = mainFramebuffer;
            this.previousCameraEntity = previousCameraEntity;
            this.previousPerspective = previousPerspective;
            this.previousFov = previousFov;
            this.previousRenderBlockOutline = previousRenderBlockOutline;
            this.previousFovScale = previousFovScale;
            this.previousOldFovScale = previousOldFovScale;
            this.previousPanoramaMode = previousPanoramaMode;
            this.previousHudHidden = previousHudHidden;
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
            gameRendererAccessor.spectatorcam$setRenderBlockOutline(previousRenderBlockOutline);
            gameRendererAccessor.spectatorcam$setFovScale(previousFovScale);
            gameRendererAccessor.spectatorcam$setOldFovScale(previousOldFovScale);
            client.options.hudHidden = previousHudHidden;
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
                CaptureEntities.removeEntityIfPresent(renderPlayerWorld, SINGLE_RENDER_PLAYER_ENTITY_ID);
            }
        }
    }

    private void submitEncodeJob(MinecraftClient client, NativeImage image) {
        if (!encodeInFlight.compareAndSet(false, true)) {
            image.close();
            if (tickCounter - lastSkippedEncodeMessageTick >= 100L) {
                lastSkippedEncodeMessageTick = tickCounter;
                ClientMessages.send(client, "Skipped one single-frame update to keep frame time stable.");
            }
            return;
        }

        SingleCompressionMode capturedCompressionMode = compressionMode;
        int capturedCompressionAmount = switch (capturedCompressionMode) {
            case VIDEO -> videoCompressionAmount;
            case OLD_YT -> oldYtCompressionAmount;
            default -> jpegCompressionAmount;
        };
        encodeExecutor.execute(() -> {
            try (NativeImage capturedImage = image) {
                latestImageBytes = encodeSingleFrameBytes(
                    capturedImage,
                    capturedCompressionMode,
                    capturedCompressionAmount
                );
                latestImageTimestamp = System.currentTimeMillis();
            } catch (Exception exception) {
                boolean statefulCompressionDisabled = (
                    capturedCompressionMode == SingleCompressionMode.VIDEO
                        || capturedCompressionMode == SingleCompressionMode.OLD_YT
                ) && compressionMode == capturedCompressionMode;
                if (statefulCompressionDisabled) {
                    compressionMode = SingleCompressionMode.OFF;
                }
                client.execute(() -> ClientMessages.send(
                    client,
                    "Single preview encode failed: "
                        + exception.getMessage()
                        + (statefulCompressionDisabled ? " Stateful compression was disabled." : "")
                ));
            } finally {
                encodeInFlight.set(false);
            }
        });
    }

    private byte[] encodeSingleFrameBytes(
        NativeImage image,
        SingleCompressionMode capturedCompressionMode,
        int compressionAmount
    ) throws IOException {
        BufferedImage source = CaptureImages.toBufferedImage(image);
        BufferedImage output = source;
        try {
            double factor = downscaleFactor;
            if (factor > MIN_DOWNSCALE_FACTOR) {
                int targetWidth = CaptureImages.scaledDimension(source.getWidth(), factor);
                int targetHeight = CaptureImages.scaledDimension(source.getHeight(), factor);
                output = CaptureImages.resizeBufferedImage(source, targetWidth, targetHeight, downscaleInterpolation);
            }
            return switch (capturedCompressionMode) {
                case OFF -> {
                    videoCompressionFilter.reset();
                    yield CaptureImages.encodePngBytes(output);
                }
                case JPEG -> {
                    videoCompressionFilter.reset();
                    yield ImageEncoder.encodeJpeg(output, compressionAmount);
                }
                case VIDEO -> ImageEncoder.encodeJpeg(
                    videoCompressionFilter.apply(output, compressionAmount),
                    VIDEO_TRANSPORT_JPEG_COMPRESSION_AMOUNT
                );
                case OLD_YT -> ImageEncoder.encodeJpeg(
                    videoCompressionFilter.applyOldYt(output, compressionAmount),
                    VideoCompressionFilter.oldYtJpegCompressionAmount(compressionAmount)
                );
            };
        } finally {
            if (output != source) {
                output.flush();
            }
            source.flush();
        }
    }

    private float clampPitch(float value) {
        return Math.max(-90.0f, Math.min(90.0f, value));
    }

    private int clampDimension(int value) {
        return Math.max(MIN_SINGLE_DIMENSION, Math.min(MAX_SINGLE_DIMENSION, value));
    }

    private boolean isRenderableFov(double fov) {
        if (!Double.isFinite(fov) || fov <= 0.0) {
            return false;
        }

        float scale = fovScaleFor(fov);
        return Float.isFinite(scale) && scale > 0.0f;
    }

    private float fovScaleFor(double fov) {
        return (float)(fov / (double)VANILLA_SINGLE_FOV_BASE);
    }

    private String formatFov(double fov) {
        double absolute = Math.abs(fov);
        if (absolute > 0.0 && (absolute < 0.00001 || absolute >= 100000.0)) {
            return String.format(Locale.ROOT, "%.6g", fov);
        }

        String text = String.format(Locale.ROOT, "%.5f", fov);
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '0') {
            end--;
        }
        if (end > 0 && text.charAt(end - 1) == '.') {
            end--;
        }
        return text.substring(0, end);
    }

    private void ensureSingleEntity(ClientWorld world) {
        if (singleEntity != null && singleWorld == world) {
            return;
        }

        singleEntity = new OtherClientPlayerEntity(world, new GameProfile(SINGLE_PROFILE_ID, "single_preview_camera"));
        singleEntity.noClip = true;
        singleEntity.setNoGravity(true);
        singleWorld = world;
    }

    private OtherClientPlayerEntity ensureRenderPlayerEntity(ClientWorld world, ClientPlayerEntity sourcePlayer) {
        if (singleRenderPlayerEntity != null && singleRenderPlayerWorld == world) {
            return singleRenderPlayerEntity;
        }

        singleRenderPlayerEntity = CaptureEntities.createRenderPlayerEntity(
            world,
            SINGLE_RENDER_PLAYER_PROFILE_ID,
            SINGLE_RENDER_PLAYER_ENTITY_ID,
            sourcePlayer
        );
        singleRenderPlayerWorld = world;
        return singleRenderPlayerEntity;
    }

    private void ensureFramebuffers(int width, int height) {
        if (singleRenderFramebuffer == null
            || singleRenderFramebuffer.textureWidth != width
            || singleRenderFramebuffer.textureHeight != height) {
            if (singleRenderFramebuffer != null) {
                singleRenderFramebuffer.delete();
            }
            singleRenderFramebuffer = new SimpleFramebuffer("panshot-single", width, height, true);
        }
    }

    private void positionSingleEntity(float yaw, float pitch) {
        double entityY = origin.y - singleEntity.getStandingEyeHeight();
        singleEntity.refreshPositionAndAngles(origin.x, entityY, origin.z, yaw, pitch);
        singleEntity.setYaw(yaw);
        singleEntity.setPitch(pitch);
        singleEntity.lastYaw = yaw;
        singleEntity.lastPitch = pitch;
        singleEntity.lastX = origin.x;
        singleEntity.lastY = entityY;
        singleEntity.lastZ = origin.z;
        singleEntity.setVelocity(Vec3d.ZERO);
        singleEntity.setHeadYaw(yaw);
        singleEntity.setBodyYaw(yaw);
        singleEntity.lastHeadYaw = yaw;
        singleEntity.lastBodyYaw = yaw;
    }

    private void stopInternal(MinecraftClient client, boolean notify, String reason) {
        coordsFinderProject = null;
        captureSessionId++;
        running = false;
        intervalTicks = 0L;
        nextCaptureTick = 0L;
        completedCaptures = 0;
        capturePending = false;
        singleEntity = null;
        singleWorld = null;
        singleRenderPlayerEntity = null;
        singleRenderPlayerWorld = null;

        if (singleRenderFramebuffer != null) {
            singleRenderFramebuffer.delete();
            singleRenderFramebuffer = null;
        }
        encodeExecutor.execute(videoCompressionFilter::reset);

        if (reason != null) {
            ClientMessages.send(client, reason);
        } else if (notify) {
            ClientMessages.send(client, "Single preview stopped.");
        }
    }

    boolean isCameraEntity(Entity entity) {
        return entity == singleEntity;
    }

    @Override
    public boolean isSingleRunning() {
        return running;
    }

    @Override
    public byte[] getLatestImageBytes() {
        return latestImageBytes;
    }

    @Override
    public long getLatestImageTimestamp() {
        return latestImageTimestamp;
    }

    @Override
    public String getReferenceTransformJson() {
        ReferenceTransform transform = referenceTransform;
        return transform == null ? null : transform.toJson();
    }

    @Override
    public CoordsFinderProject.Reference getProjectImage() {
        CoordsFinderProject project = coordsFinderProject;
        return project == null ? null : project.image();
    }
}
