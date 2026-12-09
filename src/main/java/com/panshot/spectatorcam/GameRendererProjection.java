package com.panshot.spectatorcam;

import org.joml.Matrix4fc;

public interface GameRendererProjection {
    void spectatorcam$setCaptureProjection(Matrix4fc projection);
}
