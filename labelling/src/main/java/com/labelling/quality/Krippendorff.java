package com.labelling.quality;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Krippendorff's alpha, built up one unit at a time from a coincidence matrix (Krippendorff,
 * "Computing Krippendorff's Alpha-Reliability", 2011).
 *
 * <p>A unit is one thing that was judged (an item, or a stretch of text) and the values the
 * judges gave it; a missing judgement is {@code null}. Units with fewer than two values say
 * nothing about agreement and are skipped. Each unit has a weight: a stretch of 12 characters
 * on which the judges' labels don't change counts as 12 identical one-character units, without
 * adding them one by one.
 *
 * <pre>
 *   o(c,k) = sum over units of  w * n(c) * (n(k) - [c = k]) / (m - 1)    pairs of values within a unit
 *   n(c)   = sum over k of o(c,k);  n = sum of n(c)
 *   alpha  = 1 - (n - 1) * sum o(c,k) d(c,k) / sum n(c) n(k) d(c,k)
 * </pre>
 *
 * Alpha is 1 for perfect agreement and 0 for agreement no better than chance; negative is worse
 * than chance. It is undefined (null) when every value given is the same, since nothing could
 * then have disagreed.
 */
public final class Krippendorff {

    public enum Metric {
        /** Values are categories: any two different ones disagree equally. */
        NOMINAL,
        /** Values are numbers on an interval scale: disagreement is the squared difference. */
        INTERVAL
    }

    /**
     * @param alpha                 null when undefined
     * @param pairableValues        n: values in units with at least two (weighted)
     * @param units                 units with at least two values (unweighted)
     */
    public record Result(Double alpha, double observedDisagreement, double expectedDisagreement, double pairableValues,
                         long units) {}

    private final Metric metric;
    private final Map<Object, Map<Object, Double>> coincidences = new HashMap<>();
    private long units;

    public Krippendorff(Metric metric) {
        this.metric = metric;
    }

    /** Adds a unit; nulls in {@code values} are missing judgements. Interval values must be numbers. */
    public Krippendorff add(double weight, List<?> values) {
        if (weight <= 0) {
            throw new IllegalArgumentException("weight must be positive");
        }
        Map<Object, Integer> counts = new LinkedHashMap<>();
        int m = 0;
        for (Object v : values) {
            if (v != null) {
                if (metric == Metric.INTERVAL && !(v instanceof Number)) {
                    throw new IllegalArgumentException("interval values must be numbers: " + v);
                }
                counts.merge(v, 1, Integer::sum);
                m++;
            }
        }
        if (m < 2) {
            return this;
        }
        units++;
        for (var c : counts.entrySet()) {
            for (var k : counts.entrySet()) {
                int pairs = c.getValue() * (k.getValue() - (c.getKey().equals(k.getKey()) ? 1 : 0));
                if (pairs > 0) {
                    coincidences.computeIfAbsent(c.getKey(), x -> new HashMap<>())
                            .merge(k.getKey(), weight * pairs / (m - 1), Double::sum);
                }
            }
        }
        return this;
    }

    public Result result() {
        Map<Object, Double> marginals = new HashMap<>();
        double observed = 0;
        for (var row : coincidences.entrySet()) {
            for (var cell : row.getValue().entrySet()) {
                marginals.merge(row.getKey(), cell.getValue(), Double::sum);
                observed += cell.getValue() * distance(row.getKey(), cell.getKey());
            }
        }
        double n = marginals.values().stream().mapToDouble(Double::doubleValue).sum();
        double expected = 0;
        for (var c : marginals.entrySet()) {
            for (var k : marginals.entrySet()) {
                expected += c.getValue() * k.getValue() * distance(c.getKey(), k.getKey());
            }
        }
        if (n <= 1 || expected == 0) {
            return new Result(null, n == 0 ? 0 : observed / n, 0, n, units);
        }
        double dObserved = observed / n;
        double dExpected = expected / (n * (n - 1));
        return new Result(1 - dObserved / dExpected, dObserved, dExpected, n, units);
    }

    private double distance(Object c, Object k) {
        return switch (metric) {
            case NOMINAL -> Objects.equals(c, k) ? 0 : 1;
            case INTERVAL -> {
                double d = ((Number) c).doubleValue() - ((Number) k).doubleValue();
                yield d * d;
            }
        };
    }
}
