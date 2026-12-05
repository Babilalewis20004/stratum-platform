package com.labelling.quality;

/**
 * The Wilson score interval for a proportion: where a labeller's true accuracy probably lies
 * (95%), given x right out of n. Unlike x/n alone it reflects how little a few answers prove:
 * 1 right of 1 is [0.21, 1], 95 of 100 is [0.89, 0.98]. Unlike the textbook normal
 * approximation it stays inside [0, 1] and works at 0 of n and n of n.
 */
public record Wilson(double low, double high) {

    private static final double Z95 = 1.959963984540054;

    public static Wilson of(long right, long total) {
        if (total <= 0 || right < 0 || right > total) {
            throw new IllegalArgumentException("need 0 <= right <= total, total > 0");
        }
        double n = total;
        double p = right / n;
        double z2 = Z95 * Z95;
        double denominator = 1 + z2 / n;
        double centre = (p + z2 / (2 * n)) / denominator;
        double half = Z95 * Math.sqrt(p * (1 - p) / n + z2 / (4 * n * n)) / denominator;
        return new Wilson(Math.max(0, centre - half), Math.min(1, centre + half));
    }
}
