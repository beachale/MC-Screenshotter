package com.panshot.spectatorcam;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.Util;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.tinyfd.TinyFileDialogs;

final class CoordsFinderImport {
    private static boolean choosing;

    private CoordsFinderImport() {
    }

    static int choose(MinecraftClient client) {
        if (client.world == null || client.player == null || choosing) {
            return 0;
        }
        var world = client.world;
        choosing = true;
        CompletableFuture.supplyAsync(() -> {
            try {
                return chooseProject();
            } catch (IOException exception) {
                throw new CompletionException(exception);
            }
        }, Util.getIoWorkerExecutor()).whenCompleteAsync((project, error) -> {
            choosing = false;
            if (client.world != world || client.player == null) {
                return;
            }
            if (error != null) {
                Throwable cause = error instanceof CompletionException ? error.getCause() : error;
                ClientMessages.send(client, "Could not open WCF project: " + cause.getMessage());
            } else if (project != null) {
                SpectatorCamClient.SINGLE_CONTROLLER.importCoordsFinder(client, project);
            }
        }, client);
        return 1;
    }

    private static CoordsFinderProject chooseProject() throws IOException {
        String path = chooseFile("Open WebCoordsFinder project", "*.wcf");
        if (path == null) {
            return null;
        }
        CoordsFinderProject project = CoordsFinderProject.read(Path.of(path));
        if (project.image() != null) {
            return project;
        }
        String image = chooseFile("Choose reference image (Cancel to skip)", "*.jpg", "*.jpeg", "*.png", "*.webp");
        return image == null ? project : project.withImage(Path.of(image));
    }

    private static String chooseFile(String title, String... patterns) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer filters = stack.mallocPointer(patterns.length);
            for (String pattern : patterns) {
                filters.put(stack.UTF8(pattern));
            }
            return TinyFileDialogs.tinyfd_openFileDialog(title, "", filters.flip(), null, false);
        }
    }
}
