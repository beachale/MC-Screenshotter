package com.panshot.spectatorcam;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix3d;
import org.joml.Vector3d;

record CoordsFinderProject(
    int width, int height, Vec3d eyeOffset, float yaw, float pitch, double fov,
    Reference image, Anchor anchor, CoordsFinderProjection captureProjection
) {
    private static final int MAX_ENTRY_BYTES = 32 * 1024 * 1024;
    private static final String[] REFERENCE_ENTRIES = {"image.jpg", "image.jpeg", "image.png", "image.webp"};

    record Anchor(BlockPos block, int direction) {
    }

    record Reference(UUID id, String mime, byte[] bytes) {
        static Reference read(InputStream input) throws IOException {
            byte[] data = readEntryBytes(input);
            String mime = SinglePreviewWebServer.detectImageContentType(data);
            if (data.length >= 12 && new String(data, 0, 4, StandardCharsets.US_ASCII).equals("RIFF")
                && new String(data, 8, 4, StandardCharsets.US_ASCII).equals("WEBP")) {
                mime = "image/webp";
            }
            if (!mime.startsWith("image/")) {
                throw new IOException("Choose a PNG, JPEG or WebP reference image.");
            }
            return new Reference(UUID.randomUUID(), mime, data);
        }
    }

    static CoordsFinderProject read(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            ZipEntry json = zip.getEntry("project.json");
            if (json == null) {
                throw new IOException("Missing project.json in the WCF bundle.");
            }
            JsonObject root;
            try (InputStream input = zip.getInputStream(json)) {
                String projectJson = new String(readEntryBytes(input), StandardCharsets.UTF_8);
                root = JsonParser.parseString(projectJson).getAsJsonObject();
            }
            return readCamera(root, readReference(zip));
        } catch (RuntimeException exception) {
            throw new IOException("Invalid WCF project data.", exception);
        }
    }

    private static Reference readReference(ZipFile zip) throws IOException {
        for (String name : REFERENCE_ENTRIES) {
            ZipEntry entry = zip.getEntry(name);
            if (entry != null) {
                try (InputStream input = zip.getInputStream(entry)) {
                    return Reference.read(input);
                }
            }
        }
        return null;
    }

    CoordsFinderProject withImage(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            return new CoordsFinderProject(width, height, eyeOffset, yaw, pitch, fov, Reference.read(input), anchor, captureProjection);
        }
    }

    private static byte[] readEntryBytes(InputStream input) throws IOException {
        byte[] data = input.readNBytes(MAX_ENTRY_BYTES + 1);
        if (data.length > MAX_ENTRY_BYTES) {
            throw new IOException("Project entry exceeds the supported size.");
        }
        return data;
    }

    private static CoordsFinderProject readCamera(JsonObject root, Reference reference) throws IOException {
        if (root.get("schemaVersion").getAsInt() != 1) {
            throw new IOException("Unsupported WCF schema version.");
        }
        JsonObject image = root.getAsJsonObject("image");
        int width = image.get("width").getAsBigDecimal().intValueExact();
        int height = image.get("height").getAsBigDecimal().intValueExact();
        JsonObject scene = root.getAsJsonObject("scene");
        JsonObject projection = scene.getAsJsonObject("projection");
        if (projection == null || !"camera".equals(projection.get("kind").getAsString())) {
            throw new IOException("Solve a 3D camera in WebCoordsFinder first.");
        }
        JsonArray matrix = projection.getAsJsonArray("matrix");
        if (width <= 0 || height <= 0 || matrix.size() != 12) {
            throw new IOException("Invalid WCF camera or image dimensions.");
        }
        double[] coefficients = new double[12];
        for (int i = 0; i < coefficients.length; i++) {
            coefficients[i] = matrix.get(i).getAsDouble();
        }
        // WCF stores three rows [M | t]. JOML's constructor takes columns.
        Matrix3d localToPixels = new Matrix3d(
            coefficients[0], coefficients[4], coefficients[8],
            coefficients[1], coefficients[5], coefficients[9],
            coefficients[2], coefficients[6], coefficients[10]
        );
        Vector3d translation = new Vector3d(coefficients[3], coefficients[7], coefficients[11]);
        Matrix3d map = axisMapping(scene.getAsJsonObject("axisMapping"));
        double depthSign = observationDepthSign(scene.getAsJsonArray("observations"), localToPixels, translation.z);
        if (Math.signum(localToPixels.determinant()) * depthSign != map.determinant()) {
            throw new IOException("Check the 3D solve and world-axis orientation in WebCoordsFinder.");
        }
        Matrix3d inverse = new Matrix3d(localToPixels).invert();
        Vector3d eye = inverse.transform(translation.negate());
        Vector3d centerRay = inverse.transform(new Vector3d(width * 0.5, height * 0.5, 1));
        Vector3d forward = map.transform(centerRay).normalize().mul(depthSign);
        Vector3d top = inverse.transform(new Vector3d(width * 0.5, 0, 1));
        Vector3d bottom = inverse.transform(new Vector3d(width * 0.5, height, 1));
        double fov = Math.toDegrees(top.angle(bottom));
        JsonElement anchorFaceId = root.get("anchorFaceId");
        Vector3d anchorBlock = anchorBlock(scene, anchorFaceId);
        map.transform(eye.sub(anchorBlock));
        // A reversed axis maps the local minimum to the world maximum.
        Vector3d mappedUnit = map.transform(new Vector3d(1));
        eye.add((1 - mappedUnit.x) / 2, (1 - mappedUnit.y) / 2, (1 - mappedUnit.z) / 2);
        if (!eye.isFinite() || !forward.isFinite() || !(fov > 0 && fov < 180)) {
            throw new IOException("Invalid WCF camera solve.");
        }
        float yaw = MathHelper.wrapDegrees((float)Math.toDegrees(Math.atan2(-forward.x, forward.z)));
        float pitch = (float)Math.toDegrees(Math.atan2(-forward.y, Math.hypot(forward.x, forward.z)));
        Anchor anchor = anchorFaceId == null || anchorFaceId.isJsonNull() ? null : savedAnchor(root);
        CoordsFinderProjection captureProjection = new CoordsFinderProjection(localToPixels, map, depthSign, width, height);
        return new CoordsFinderProject(width, height, new Vec3d(eye.x, eye.y, eye.z), yaw, pitch, fov, reference, anchor, captureProjection);
    }

    private static double observationDepthSign(JsonArray observations, Matrix3d localToPixels, double depthOffset) throws IOException {
        Vector3d depthRow = localToPixels.getRow(2, new Vector3d());
        double sign = 0;
        for (JsonElement observation : observations) {
            Vector3d point = vector(observation.getAsJsonObject(), "lattice");
            double depth = depthRow.dot(point) + depthOffset;
            double pointSign = Math.signum(depth);
            if (!Double.isFinite(depth) || pointSign == 0 || (sign != 0 && pointSign != sign)) {
                throw new IOException("The calibration points do not define a consistent view direction.");
            }
            sign = pointSign;
        }
        return sign;
    }

    private static Vector3d anchorBlock(JsonObject scene, JsonElement anchorFaceId) throws IOException {
        if (anchorFaceId == null || anchorFaceId.isJsonNull()) {
            return new Vector3d();
        }
        for (JsonElement element : scene.getAsJsonArray("faces")) {
            JsonObject face = element.getAsJsonObject();
            if (anchorFaceId.equals(face.get("id"))) {
                // Positive faces are on the owning block's maximum boundary.
                Vector3d normal = vector(face, "normal").max(new Vector3d());
                return vector(face, "blockCoordinate").sub(normal);
            }
        }
        throw new IOException("The selected WCF anchor face is missing.");
    }

    private static Anchor savedAnchor(JsonObject root) {
        JsonObject scanner = root.getAsJsonObject("scanner");
        if (scanner == null || !(scanner.get("webSearch") instanceof JsonObject scan)) {
            return null;
        }
        if (!new JsonPrimitive("completed").equals(scan.get("phase"))
            || !new JsonPrimitive("1").equals(scan.get("matchCount"))
            || !new JsonPrimitive(false).equals(scan.get("yUnconstrained"))
            || !(scan.get("results") instanceof JsonArray results) || results.size() != 1) {
            return null;
        }
        try {
            JsonObject result = results.get(0).getAsJsonObject();
            int direction = result.get("direction").getAsBigDecimal().intValueExact();
            if (!isScanDirection(direction) || !scanner.getAsJsonArray("directions").contains(result.get("direction"))) {
                return null;
            }
            BlockPos block = new BlockPos(
                result.get("x").getAsBigDecimal().intValueExact(),
                result.get("y").getAsBigDecimal().intValueExact(),
                result.get("z").getAsBigDecimal().intValueExact()
            );
            return new Anchor(block, direction);
        } catch (IllegalStateException | NumberFormatException | ArithmeticException | NullPointerException ignored) {
            return null;
        }
    }

    private static Vector3d vector(JsonObject object, String field) {
        JsonObject point = object.getAsJsonObject(field);
        return new Vector3d(point.get("x").getAsDouble(), point.get("y").getAsDouble(), point.get("z").getAsDouble());
    }

    private static Matrix3d axisMapping(JsonObject axes) throws IOException {
        Matrix3d mapping = new Matrix3d();
        for (int i = 0; i < 3; i++) {
            String axis = axes.get(String.valueOf("abc".charAt(i))).getAsString();
            if (!axis.matches("[xyz][+-]")) {
                throw new IOException("Finish assigning the world axes in WebCoordsFinder.");
            }
            int component = "xyz".indexOf(axis.charAt(0));
            int sign = axis.charAt(1) == '+' ? 1 : -1;
            mapping.setColumn(i, new Vector3d().setComponent(component, sign));
        }
        if (mapping.determinant() == 0) {
            throw new IOException("The project assigns a world axis twice.");
        }
        return mapping;
    }

    Vec3d eyeAt(BlockPos anchor, int direction) {
        double x = eyeOffset.x - 0.5;
        double z = eyeOffset.z - 0.5;
        Vec3d rotated = switch (direction) {
            case 0 -> new Vec3d(x, eyeOffset.y, z);
            case 90 -> new Vec3d(-z, eyeOffset.y, x);
            case 180 -> new Vec3d(-x, eyeOffset.y, -z);
            case 270 -> new Vec3d(z, eyeOffset.y, -x);
            default -> throw new IllegalArgumentException("Expected 0, 90, 180 or 270 degrees.");
        };
        return rotated.add(anchor.getX() + 0.5, anchor.getY(), anchor.getZ() + 0.5);
    }

    Vec3d eyeFromFeetBlock(BlockPos feetBlock) {
        // The feet-based placement uses the upper corner of the temporary block.
        return eyeAt(feetBlock, 0).add(1, 1, 1);
    }

    static boolean isScanDirection(int direction) {
        return direction >= 0 && direction <= 270 && direction % 90 == 0;
    }
}
