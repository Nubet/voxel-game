package com.norbertfila.generation;

public record LandscapeSample(
        double classicness,
        double trees,
        double vegetation,
        double flowers,
        double hills,
        double mountains,
        double warp,
        double elevation) {
    public LandscapeSample {
        if (!unit(classicness)
                || !density(trees)
                || !density(vegetation)
                || !density(flowers)
                || !unit(hills)
                || !unit(mountains)
                || !unit(warp)
                || !unit(elevation)) throw new IllegalArgumentException("Invalid landscape sample");
    }

    static LandscapeSample interpolate(
            LandscapeSample a, LandscapeSample b, LandscapeSample c, LandscapeSample d, double x, double z) {
        return new LandscapeSample(
                interpolate(a.classicness, b.classicness, c.classicness, d.classicness, x, z),
                interpolate(a.trees, b.trees, c.trees, d.trees, x, z),
                interpolate(a.vegetation, b.vegetation, c.vegetation, d.vegetation, x, z),
                interpolate(a.flowers, b.flowers, c.flowers, d.flowers, x, z),
                interpolate(a.hills, b.hills, c.hills, d.hills, x, z),
                interpolate(a.mountains, b.mountains, c.mountains, d.mountains, x, z),
                interpolate(a.warp, b.warp, c.warp, d.warp, x, z),
                interpolate(a.elevation, b.elevation, c.elevation, d.elevation, x, z));
    }

    private static double interpolate(double a, double b, double c, double d, double x, double z) {
        return mix(mix(a, b, x), mix(c, d, x), z);
    }

    private static double mix(double a, double b, double weight) {
        return a * (1 - weight) + b * weight;
    }

    private static boolean unit(double value) {
        return Double.isFinite(value) && value >= 0 && value <= 1;
    }

    private static boolean density(double value) {
        return Double.isFinite(value) && value >= 0 && value <= 2;
    }
}
