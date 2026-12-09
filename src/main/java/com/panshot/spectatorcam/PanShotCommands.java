package com.panshot.spectatorcam;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.panshot.spectatorcam.PerspectiveClipboard.PerspectiveImportMode;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import static com.panshot.spectatorcam.PanoramaCaptureController.DEFAULT_PANORAMA_INTERVAL_SECONDS;
import static com.panshot.spectatorcam.SingleCaptureController.DEFAULT_SINGLE_INTERVAL_SECONDS;
import static com.panshot.spectatorcam.SpectatorCamClient.CAMERA_CONTROLLER;
import static com.panshot.spectatorcam.SpectatorCamClient.PANORAMA_CONTROLLER;
import static com.panshot.spectatorcam.SpectatorCamClient.SINGLE_CONTROLLER;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

final class PanShotCommands {
    private PanShotCommands() {
    }

    private static final String[] INTERVAL_SUGGESTIONS = {"0.1", "0.5", "1", "2", "5", "10", "30", "60"};
    private static final String[] DOWNSCALE_FACTOR_SUGGESTIONS = {"1", "1.5", "2", "3", "4", "6", "8", "16"};
    private static final String[] PANORAMA_STAGE_SUGGESTIONS = {"faces", "cubemap"};
    private static final String[] SINGLE_STAGE_SUGGESTIONS = {"image", "faces", "cubemap"};
    private static final String[] DOWNSCALE_INTERPOLATION_SUGGESTIONS = {"nearest", "bilinear", "bicubic", "box", "supersample"};
    private static final String[] PANORAMA_RESOLUTION_SUGGESTIONS = {"512", "1024", "2048", "4096", "8192"};
    private static final String[] SINGLE_RESOLUTION_SUGGESTIONS = {"256", "512", "1024", "1920", "2048", "3840", "4096"};
    private static final String[] FOV_SUGGESTIONS = {"0.5", "1", "30", "45", "60", "70", "90", "110", "150", "220"};
    private static final String[] NUDGE_SUGGESTIONS = {"-0.1", "-0.05", "0.05", "0.1", "0.25", "0.5"};
    private static final String[] COMPRESSION_AMOUNT_SUGGESTIONS = {"0", "10", "25", "40", "50", "65", "70", "80", "90", "100"};

    private static final SuggestionProvider<FabricClientCommandSource> CURRENT_X_SUGGESTIONS =
        (context, builder) -> suggestCurrentCoordinate(context.getSource().getClient(), builder, CoordinateSuggestionAxis.X);
    private static final SuggestionProvider<FabricClientCommandSource> CURRENT_Y_SUGGESTIONS =
        (context, builder) -> suggestCurrentCoordinate(context.getSource().getClient(), builder, CoordinateSuggestionAxis.Y);
    private static final SuggestionProvider<FabricClientCommandSource> CURRENT_Z_SUGGESTIONS =
        (context, builder) -> suggestCurrentCoordinate(context.getSource().getClient(), builder, CoordinateSuggestionAxis.Z);
    private static final SuggestionProvider<FabricClientCommandSource> CURRENT_YAW_SUGGESTIONS =
        (context, builder) -> suggestCurrentRotation(context.getSource().getClient(), builder, true);
    private static final SuggestionProvider<FabricClientCommandSource> CURRENT_PITCH_SUGGESTIONS =
        (context, builder) -> suggestCurrentRotation(context.getSource().getClient(), builder, false);

    static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(literal("panshot")
            .executes(context -> CAMERA_CONTROLLER.toggle(context.getSource().getClient()))
            .then(literal("load").then(literal("coordsfinder.wcf")
                .executes(context -> CoordsFinderImport.choose(context.getSource().getClient()))))
            .then(anchorCommand())
            .then(literal("clipboard").executes(context -> PerspectiveClipboard.importPerspectiveClipboard(
                context.getSource().getClient(),
                PerspectiveImportMode.AUTO
            )))
            .then(singleCommand())
            .then(panoramaCommand()));
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> anchorCommand() {
        var z = argument("z", IntegerArgumentType.integer())
            .executes(context -> setAnchor(context, 0))
            .then(withSuggestions(argument("direction", IntegerArgumentType.integer()), "0", "90", "180", "270")
                .executes(context -> setAnchor(context, IntegerArgumentType.getInteger(context, "direction"))));
        var xyz = argument("x", IntegerArgumentType.integer())
            .suggests((context, builder) -> {
                var player = context.getSource().getClient().player;
                if (player != null && builder.getRemaining().isEmpty()) {
                    BlockPos feet = player.getBlockPos();
                    builder.suggest(feet.getX() + " " + feet.getY() + " " + feet.getZ());
                }
                return builder.buildFuture();
            })
            .then(argument("y", IntegerArgumentType.integer()).then(z));
        return literal("anchorblock")
            .executes(context -> {
                MinecraftClient client = context.getSource().getClient();
                return client.player == null ? 0 : SINGLE_CONTROLLER.setAnchor(client, client.player.getBlockPos(), 0);
            })
            .then(xyz)
            .then(literal("coords").then(xyz));
    }

    private static int setAnchor(CommandContext<FabricClientCommandSource> context, int direction) {
        BlockPos anchor = new BlockPos(IntegerArgumentType.getInteger(context, "x"),
            IntegerArgumentType.getInteger(context, "y"), IntegerArgumentType.getInteger(context, "z"));
        return SINGLE_CONTROLLER.setAnchor(context.getSource().getClient(), anchor, direction);
    }

    private enum CoordinateSuggestionAxis {
        X,
        Y,
        Z
    }

    private static <T> RequiredArgumentBuilder<FabricClientCommandSource, T> withSuggestions(
        RequiredArgumentBuilder<FabricClientCommandSource, T> builder,
        String... suggestions
    ) {
        return builder.suggests((context, suggestionsBuilder) -> suggestValues(suggestionsBuilder, suggestions));
    }

    private static <T> RequiredArgumentBuilder<FabricClientCommandSource, T> withSuggestions(
        RequiredArgumentBuilder<FabricClientCommandSource, T> builder,
        SuggestionProvider<FabricClientCommandSource> provider
    ) {
        return builder.suggests(provider);
    }

    private static CompletableFuture<Suggestions> suggestValues(SuggestionsBuilder builder, String... values) {
        String remaining = builder.getRemainingLowerCase();
        for (String value : values) {
            if (remaining.isEmpty() || value.toLowerCase(Locale.ROOT).startsWith(remaining)) {
                builder.suggest(value);
            }
        }
        return builder.buildFuture();
    }

    private static CompletableFuture<Suggestions> suggestCurrentCoordinate(
        MinecraftClient client,
        SuggestionsBuilder builder,
        CoordinateSuggestionAxis axis
    ) {
        if (client.player == null) {
            return builder.buildFuture();
        }

        Vec3d eyePos = CaptureEntities.getStandingPlayerEyePos(client.player);
        double value = switch (axis) {
            case X -> eyePos.x;
            case Y -> eyePos.y;
            case Z -> eyePos.z;
        };
        builder.suggest(formatSuggestedDouble(value));
        return builder.buildFuture();
    }

    private static CompletableFuture<Suggestions> suggestCurrentRotation(
        MinecraftClient client,
        SuggestionsBuilder builder,
        boolean yaw
    ) {
        if (client.player == null) {
            return builder.buildFuture();
        }

        builder.suggest(formatSuggestedDouble(yaw ? client.player.getYaw() : client.player.getPitch()));
        return builder.buildFuture();
    }

    private static String formatSuggestedDouble(double value) {
        String text = String.format(Locale.ROOT, "%.5f", value);
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '0') {
            end--;
        }
        if (end > 0 && text.charAt(end - 1) == '.') {
            end--;
        }
        return text.substring(0, end);
    }

    private static RequiredArgumentBuilder<FabricClientCommandSource, Double> coordinates(Command<FabricClientCommandSource> action) {
        var pitch = withSuggestions(argument("pitch", DoubleArgumentType.doubleArg(-90.0, 90.0)), CURRENT_PITCH_SUGGESTIONS);
        var yaw = withSuggestions(argument("yaw", DoubleArgumentType.doubleArg()), CURRENT_YAW_SUGGESTIONS);
        var z = withSuggestions(argument("z", DoubleArgumentType.doubleArg()), CURRENT_Z_SUGGESTIONS);
        var y = withSuggestions(argument("y", DoubleArgumentType.doubleArg()), CURRENT_Y_SUGGESTIONS);
        var x = withSuggestions(argument("x", DoubleArgumentType.doubleArg()), CURRENT_X_SUGGESTIONS);
        return x.then(y.then(z.then(yaw.then(pitch.executes(action)))));
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> panoramaCommand() {
        var startX = coordinates(context -> PANORAMA_CONTROLLER.startAt(
            context.getSource().getClient(),
            DEFAULT_PANORAMA_INTERVAL_SECONDS,
            DoubleArgumentType.getDouble(context, "x"),
            DoubleArgumentType.getDouble(context, "y"),
            DoubleArgumentType.getDouble(context, "z"),
            (float)DoubleArgumentType.getDouble(context, "yaw"),
            (float)DoubleArgumentType.getDouble(context, "pitch")
        ));

        var everyX = coordinates(context -> PANORAMA_CONTROLLER.startAt(
            context.getSource().getClient(),
            DoubleArgumentType.getDouble(context, "intervalSeconds"),
            DoubleArgumentType.getDouble(context, "x"),
            DoubleArgumentType.getDouble(context, "y"),
            DoubleArgumentType.getDouble(context, "z"),
            (float)DoubleArgumentType.getDouble(context, "yaw"),
            (float)DoubleArgumentType.getDouble(context, "pitch")
        ));
        RequiredArgumentBuilder<FabricClientCommandSource, Double> everyInterval =
            withSuggestions(argument("intervalSeconds", DoubleArgumentType.doubleArg(0.1)), INTERVAL_SUGGESTIONS)
                .executes(context -> PANORAMA_CONTROLLER.startAtPlayer(
                    context.getSource().getClient(),
                    DoubleArgumentType.getDouble(context, "intervalSeconds")
                ))
                .then(everyX);

        LiteralArgumentBuilder<FabricClientCommandSource> panoramaEvery = literal("every")
            .then(everyInterval);

        LiteralArgumentBuilder<FabricClientCommandSource> panoramaDownscale = literal("downscale")
            .executes(context -> PANORAMA_CONTROLLER.downscaleStatus(context.getSource().getClient()))
            .then(literal("off").executes(context -> PANORAMA_CONTROLLER.disableDownscale(context.getSource().getClient())))
            .then(withSuggestions(argument("factor", DoubleArgumentType.doubleArg(1.0, 64.0)), DOWNSCALE_FACTOR_SUGGESTIONS)
                .executes(context -> PANORAMA_CONTROLLER.setDownscale(
                    context.getSource().getClient(),
                    DoubleArgumentType.getDouble(context, "factor"),
                    null,
                    null
                ))
                .then(withSuggestions(argument("stage", StringArgumentType.word()), PANORAMA_STAGE_SUGGESTIONS)
                    .executes(context -> PANORAMA_CONTROLLER.setDownscale(
                        context.getSource().getClient(),
                        DoubleArgumentType.getDouble(context, "factor"),
                        StringArgumentType.getString(context, "stage"),
                        null
                    ))
                    .then(withSuggestions(argument("interpolation", StringArgumentType.word()), DOWNSCALE_INTERPOLATION_SUGGESTIONS)
                        .executes(context -> PANORAMA_CONTROLLER.setDownscale(
                            context.getSource().getClient(),
                            DoubleArgumentType.getDouble(context, "factor"),
                            StringArgumentType.getString(context, "stage"),
                            StringArgumentType.getString(context, "interpolation")
                        )))));

        LiteralArgumentBuilder<FabricClientCommandSource> panoramaNudge = literal("nudge")
            .executes(context -> PANORAMA_CONTROLLER.captureNudgeStatus(context.getSource().getClient()))
            .then(literal("off").executes(context -> PANORAMA_CONTROLLER.disableCaptureNudge(context.getSource().getClient())))
            .then(withSuggestions(argument("distance", DoubleArgumentType.doubleArg(-10.0, 10.0)), NUDGE_SUGGESTIONS)
                .executes(context -> PANORAMA_CONTROLLER.setCaptureNudge(
                    context.getSource().getClient(),
                    DoubleArgumentType.getDouble(context, "distance")
                )));

        LiteralArgumentBuilder<FabricClientCommandSource> panoramaResolutionCommand = literal("resolution")
            .executes(context -> PANORAMA_CONTROLLER.resolutionStatus(context.getSource().getClient()))
            .then(withSuggestions(argument("size", IntegerArgumentType.integer(16, 8192)), PANORAMA_RESOLUTION_SUGGESTIONS)
                .executes(context -> PANORAMA_CONTROLLER.setResolution(
                    context.getSource().getClient(),
                    IntegerArgumentType.getInteger(context, "size")
                )));

        return literal("panorama")
            .executes(context -> PANORAMA_CONTROLLER.startAtPlayer(
                context.getSource().getClient(),
                DEFAULT_PANORAMA_INTERVAL_SECONDS
            ))
            .then(startX)
            .then(panoramaEvery)
            .then(literal("clipboard").executes(context -> PerspectiveClipboard.importPerspectiveClipboard(
                context.getSource().getClient(),
                PerspectiveImportMode.PANORAMA
            )))
            .then(literal("stop").executes(context -> PANORAMA_CONTROLLER.stop(context.getSource().getClient(), true)))
            .then(literal("status").executes(context -> PANORAMA_CONTROLLER.status(context.getSource().getClient())))
            .then(literal("mode")
                .executes(context -> PANORAMA_CONTROLLER.modeStatus(context.getSource().getClient()))
                .then(literal("smooth").executes(context -> PANORAMA_CONTROLLER.setPreciseCaptureMode(context.getSource().getClient(), false)))
                .then(literal("precise").executes(context -> PANORAMA_CONTROLLER.setPreciseCaptureMode(context.getSource().getClient(), true))))
            .then(literal("renderplayer")
                .executes(context -> PANORAMA_CONTROLLER.renderPlayerStatus(context.getSource().getClient()))
                .then(literal("on").executes(context -> PANORAMA_CONTROLLER.setRenderPlayerEnabled(context.getSource().getClient(), true)))
                .then(literal("off").executes(context -> PANORAMA_CONTROLLER.setRenderPlayerEnabled(context.getSource().getClient(), false))))
            .then(literal("export")
                .executes(context -> PANORAMA_CONTROLLER.exportStatus(context.getSource().getClient()))
                .then(literal("on").executes(context -> PANORAMA_CONTROLLER.setExportEnabled(context.getSource().getClient(), true)))
                .then(literal("off").executes(context -> PANORAMA_CONTROLLER.setExportEnabled(context.getSource().getClient(), false))))
            .then(panoramaDownscale)
            .then(panoramaResolutionCommand)
            .then(panoramaNudge);
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> singleCommand() {
        var singleX = coordinates(context -> SINGLE_CONTROLLER.startAt(
            context.getSource().getClient(),
            DEFAULT_SINGLE_INTERVAL_SECONDS,
            DoubleArgumentType.getDouble(context, "x"),
            DoubleArgumentType.getDouble(context, "y"),
            DoubleArgumentType.getDouble(context, "z"),
            (float)DoubleArgumentType.getDouble(context, "yaw"),
            (float)DoubleArgumentType.getDouble(context, "pitch")
        ));

        var singleEveryX = coordinates(context -> SINGLE_CONTROLLER.startAt(
            context.getSource().getClient(),
            DoubleArgumentType.getDouble(context, "intervalSeconds"),
            DoubleArgumentType.getDouble(context, "x"),
            DoubleArgumentType.getDouble(context, "y"),
            DoubleArgumentType.getDouble(context, "z"),
            (float)DoubleArgumentType.getDouble(context, "yaw"),
            (float)DoubleArgumentType.getDouble(context, "pitch")
        ));
        RequiredArgumentBuilder<FabricClientCommandSource, Double> singleEveryInterval =
            withSuggestions(argument("intervalSeconds", DoubleArgumentType.doubleArg(0.1)), INTERVAL_SUGGESTIONS)
                .executes(context -> SINGLE_CONTROLLER.startAtPlayer(
                    context.getSource().getClient(),
                    DoubleArgumentType.getDouble(context, "intervalSeconds")
                ))
                .then(singleEveryX);

        LiteralArgumentBuilder<FabricClientCommandSource> singleResolutionCommand = literal("resolution")
            .executes(context -> SINGLE_CONTROLLER.resolutionStatus(context.getSource().getClient()))
            .then(withSuggestions(argument("width", IntegerArgumentType.integer(64, 4096)), SINGLE_RESOLUTION_SUGGESTIONS)
                .then(withSuggestions(argument("height", IntegerArgumentType.integer(64, 4096)), SINGLE_RESOLUTION_SUGGESTIONS)
                    .executes(context -> SINGLE_CONTROLLER.setResolution(
                        context.getSource().getClient(),
                        IntegerArgumentType.getInteger(context, "width"),
                        IntegerArgumentType.getInteger(context, "height")
                    ))));

        LiteralArgumentBuilder<FabricClientCommandSource> singleFovCommand = literal("fov")
            .executes(context -> SINGLE_CONTROLLER.fovStatus(context.getSource().getClient()))
            .then(withSuggestions(argument("degrees", DoubleArgumentType.doubleArg()), FOV_SUGGESTIONS)
                .executes(context -> SINGLE_CONTROLLER.setFov(
                    context.getSource().getClient(),
                    DoubleArgumentType.getDouble(context, "degrees")
                )));

        LiteralArgumentBuilder<FabricClientCommandSource> singleRenderPlayerCommand = literal("renderplayer")
            .executes(context -> SINGLE_CONTROLLER.renderPlayerStatus(context.getSource().getClient()))
            .then(literal("on").executes(context -> SINGLE_CONTROLLER.setRenderPlayerEnabled(context.getSource().getClient(), true)))
            .then(literal("off").executes(context -> SINGLE_CONTROLLER.setRenderPlayerEnabled(context.getSource().getClient(), false)));

        LiteralArgumentBuilder<FabricClientCommandSource> singleDownscaleCommand = literal("downscale")
            .executes(context -> SINGLE_CONTROLLER.downscaleStatus(context.getSource().getClient()))
            .then(literal("off").executes(context -> SINGLE_CONTROLLER.disableDownscale(context.getSource().getClient())))
            .then(withSuggestions(argument("factor", DoubleArgumentType.doubleArg(1.0, 64.0)), DOWNSCALE_FACTOR_SUGGESTIONS)
                .executes(context -> SINGLE_CONTROLLER.setDownscale(
                    context.getSource().getClient(),
                    DoubleArgumentType.getDouble(context, "factor"),
                    null,
                    null
                ))
                .then(withSuggestions(argument("stage", StringArgumentType.word()), SINGLE_STAGE_SUGGESTIONS)
                    .executes(context -> SINGLE_CONTROLLER.setDownscale(
                        context.getSource().getClient(),
                        DoubleArgumentType.getDouble(context, "factor"),
                        StringArgumentType.getString(context, "stage"),
                        null
                    ))
                    .then(withSuggestions(argument("interpolation", StringArgumentType.word()), DOWNSCALE_INTERPOLATION_SUGGESTIONS)
                        .executes(context -> SINGLE_CONTROLLER.setDownscale(
                            context.getSource().getClient(),
                            DoubleArgumentType.getDouble(context, "factor"),
                            StringArgumentType.getString(context, "stage"),
                            StringArgumentType.getString(context, "interpolation")
                        )))));

        LiteralArgumentBuilder<FabricClientCommandSource> jpegCompressionCommand = literal("jpeg")
            .executes(context -> SINGLE_CONTROLLER.enableJpegCompression(context.getSource().getClient()))
            .then(withSuggestions(
                argument("jpegAmount", IntegerArgumentType.integer(0, 100)),
                COMPRESSION_AMOUNT_SUGGESTIONS
            ).executes(context -> SINGLE_CONTROLLER.setJpegCompression(
                context.getSource().getClient(),
                IntegerArgumentType.getInteger(context, "jpegAmount")
            )));

        LiteralArgumentBuilder<FabricClientCommandSource> videoCompressionCommand = literal("video")
            .executes(context -> SINGLE_CONTROLLER.enableVideoCompression(context.getSource().getClient()))
            .then(withSuggestions(
                argument("videoAmount", IntegerArgumentType.integer(0, 100)),
                COMPRESSION_AMOUNT_SUGGESTIONS
            ).executes(context -> SINGLE_CONTROLLER.setVideoCompression(
                context.getSource().getClient(),
                IntegerArgumentType.getInteger(context, "videoAmount")
            )));

        LiteralArgumentBuilder<FabricClientCommandSource> oldYtCompressionCommand = literal("yt")
            .executes(context -> SINGLE_CONTROLLER.enableOldYtCompression(context.getSource().getClient()))
            .then(withSuggestions(
                argument("ytAmount", IntegerArgumentType.integer(0, 100)),
                COMPRESSION_AMOUNT_SUGGESTIONS
            ).executes(context -> SINGLE_CONTROLLER.setOldYtCompression(
                context.getSource().getClient(),
                IntegerArgumentType.getInteger(context, "ytAmount")
            )));

        LiteralArgumentBuilder<FabricClientCommandSource> singleCompressionCommand = literal("compression")
            .executes(context -> SINGLE_CONTROLLER.enableJpegCompression(context.getSource().getClient()))
            .then(literal("off").executes(context -> SINGLE_CONTROLLER.disableCompression(context.getSource().getClient())))
            .then(jpegCompressionCommand)
            .then(videoCompressionCommand)
            .then(oldYtCompressionCommand)
            .then(withSuggestions(
                argument("amount", IntegerArgumentType.integer(0, 100)),
                COMPRESSION_AMOUNT_SUGGESTIONS
            ).executes(context -> SINGLE_CONTROLLER.setJpegCompression(
                context.getSource().getClient(),
                IntegerArgumentType.getInteger(context, "amount")
            )));

        return literal("single")
            .executes(context -> SINGLE_CONTROLLER.startAtPlayer(
                context.getSource().getClient(),
                DEFAULT_SINGLE_INTERVAL_SECONDS
            ))
            .then(singleX)
            .then(literal("every").then(singleEveryInterval))
            .then(singleResolutionCommand)
            .then(singleFovCommand)
            .then(singleRenderPlayerCommand)
            .then(singleDownscaleCommand)
            .then(singleCompressionCommand)
            .then(literal("clipboard").executes(context -> PerspectiveClipboard.importPerspectiveClipboard(
                context.getSource().getClient(),
                PerspectiveImportMode.SINGLE
            )))
            .then(literal("stop").executes(context -> SINGLE_CONTROLLER.stop(context.getSource().getClient(), true)))
            .then(literal("status").executes(context -> SINGLE_CONTROLLER.status(context.getSource().getClient())));
    }
}
