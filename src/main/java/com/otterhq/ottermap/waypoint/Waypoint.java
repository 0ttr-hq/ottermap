package com.otterhq.ottermap.waypoint;

/**
 * A named map waypoint bound to a dimension and world block coordinates.
 */
public record Waypoint(
        String name,
        int x,
        int y,
        int z,
        String dimension,
        int color,
        boolean visible,
        long createdAt
) {
    private static final int[] PALETTE = {
            0xFF38BDF8,
            0xFF4ADE80,
            0xFFFACC15,
            0xFFFB7185,
            0xFFA78BFA,
            0xFFFB923C,
            0xFF2DD4BF,
            0xFFE879F9
    };

    public Waypoint {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Waypoint name must not be blank");
        }
        name = name.trim();
        dimension = (dimension == null || dimension.isBlank()) ? "overworld" : dimension;
    }

    public static Waypoint create(String name, int x, int y, int z, String dimension) {
        return new Waypoint(name, x, y, z, dimension, defaultColorFor(name), true, System.currentTimeMillis());
    }

    public static int defaultColorFor(String name) {
        int hash = name == null ? 0 : Math.abs(name.hashCode());
        return PALETTE[hash % PALETTE.length];
    }
}
