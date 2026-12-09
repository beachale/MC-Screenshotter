package com.panshot.spectatorcam;

import java.util.Locale;

enum DownscaleInterpolation {
    NEAREST("nearest"),
    BILINEAR("bilinear"),
    BICUBIC("bicubic"),
    BOX("box"),
    SUPERSAMPLE("supersample");

    final String label;

    DownscaleInterpolation(String label) {
        this.label = label;
    }

    static DownscaleInterpolation parse(String token) {
        String normalized = token.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "nearest", "nearest_neighbor", "nearest-neighbor" -> NEAREST;
            case "linear", "bilinear" -> BILINEAR;
            case "cubic", "bicubic" -> BICUBIC;
            case "box", "area", "boxscale", "box_scaling", "box-scaling" -> BOX;
            case "supersample", "supersampling", "super", "ssaa" -> SUPERSAMPLE;
            default -> null;
        };
    }
}
