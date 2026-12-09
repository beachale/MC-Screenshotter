package com.panshot.spectatorcam;

import org.joml.Matrix3d;
import org.joml.Matrix4f;
import org.joml.Vector3d;

final class CoordsFinderProjection {
    private final Matrix4f worldToClip;

    CoordsFinderProjection(Matrix3d localToPixels, Matrix3d localToWorld, double depthSign, int width, int height) {
        Matrix3d worldToPixels = new Matrix3d(localToPixels).mul(new Matrix3d(localToWorld).transpose());
        Vector3d depth = worldToPixels.getRow(2, new Vector3d());
        double scale = depthSign / depth.length();
        // Convert from pixels (top-left origin) to clip coordinates.
        Vector3d x = worldToPixels.getRow(0, new Vector3d()).mul(2.0 / width).sub(depth).mul(scale);
        Vector3d y = worldToPixels.getRow(1, new Vector3d()).mul(-2.0 / height).add(depth).mul(scale);
        depth.mul(scale);
        worldToClip = new Matrix4f(
            (float)x.x, (float)y.x, 0, (float)depth.x,
            (float)x.y, (float)y.y, 0, (float)depth.y,
            (float)x.z, (float)y.z, 0, (float)depth.z,
            0, 0, 0, 0
        );
    }

    Matrix4f forCapture(int direction, double projectFov, double captureFov) {
        float zoom = (float)(Math.tan(Math.toRadians(projectFov / 2)) / Math.tan(Math.toRadians(captureFov / 2)));
        // Rotate world offsets back into the scan's original frame.
        return new Matrix4f(worldToClip).rotateY((float)Math.toRadians(direction))
            .scaleLocal(zoom, zoom, 1);
    }
}
