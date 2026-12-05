package com.labelling.quality;

import java.util.ArrayList;
import java.util.List;

/**
 * Dawid and Skene (1979): estimates each item's true label and each labeller's confusion matrix
 * together, by expectation-maximisation, with no answers known in advance.
 *
 * <p>Majority vote trusts every labeller equally. Dawid-Skene learns that one labeller is right
 * 95% of the time, another answers at random, and a third calls everything "positive", and
 * weighs their votes accordingly: two careless votes can lose to one careful one.
 *
 * <ul>
 *   <li>Model: an item's true class k has prior p(k); labeller j, seeing class k, says l with
 *       probability π_j(k, l), independently of the others.</li>
 *   <li>E-step: each item's posterior over classes given its labels, T(i, k) ∝ p(k) Π π_j(k, l_ij).</li>
 *   <li>M-step: p and π re-estimated from those posteriors, as expected counts.</li>
 * </ul>
 *
 * Started from the vote shares (majority vote, softly). Items with a known answer (gold
 * questions) are fixed to it and never re-estimated, which anchors the confusion matrices.
 * Counts get a small pseudo-count ({@link #SMOOTHING}) so no probability is exactly 0: a
 * labeller seen once is not "never wrong". That makes it maximum a posteriori EM, whose
 * objective (log-likelihood plus the log prior) never decreases from one iteration to the next.
 */
public final class DawidSkene {

    public static final double SMOOTHING = 0.01;

    /** Labeller {@code labeller} gave label {@code label} (indices). */
    public record Vote(int labeller, int label) {}

    /** An item's votes, and its true class when it is known (a gold question), else null. */
    public record Item(List<Vote> votes, Integer known) {}

    /**
     * @param priors     p(k)
     * @param confusion  [labeller][true class][given label]
     * @param posteriors [item][class]
     * @param objective  the objective after each iteration (non-decreasing)
     */
    public record Model(double[] priors, double[][][] confusion, double[][] posteriors, int iterations, boolean converged,
                        double logLikelihood, List<Double> objective) {

        /** The probability that labeller j answers correctly, on items as they come: sum over k of p(k) π_j(k, k). */
        public double accuracy(int labeller) {
            double a = 0;
            for (int k = 0; k < priors.length; k++) {
                a += priors[k] * confusion[labeller][k][k];
            }
            return a;
        }

        /** The most probable class of an item (the lowest index on an exact tie). */
        public int best(int item) {
            double[] t = posteriors[item];
            int best = 0;
            for (int k = 1; k < t.length; k++) {
                if (t[k] > t[best]) {
                    best = k;
                }
            }
            return best;
        }
    }

    private DawidSkene() {}

    public static Model fit(int classes, int labellers, List<Item> items, int maxIterations, double tolerance) {
        int n = items.size();
        double[][] t = new double[n][classes];
        for (int i = 0; i < n; i++) {
            Item item = items.get(i);
            if (item.known() != null) {
                t[i][item.known()] = 1;
            } else if (item.votes().isEmpty()) {
                java.util.Arrays.fill(t[i], 1.0 / classes);
            } else {
                for (Vote v : item.votes()) {
                    t[i][v.label()] += 1.0 / item.votes().size();
                }
            }
        }

        double[] priors = new double[classes];
        double[][][] confusion = new double[labellers][classes][classes];
        List<Double> history = new ArrayList<>();
        double logLikelihood = Double.NEGATIVE_INFINITY;
        boolean converged = false;
        int iteration = 0;
        while (iteration < maxIterations) {
            iteration++;
            // M-step: expected counts, plus the pseudo-count.
            java.util.Arrays.fill(priors, SMOOTHING);
            for (double[][] m : confusion) {
                for (double[] row : m) {
                    java.util.Arrays.fill(row, SMOOTHING);
                }
            }
            for (int i = 0; i < n; i++) {
                for (int k = 0; k < classes; k++) {
                    priors[k] += t[i][k];
                    for (Vote v : items.get(i).votes()) {
                        confusion[v.labeller()][k][v.label()] += t[i][k];
                    }
                }
            }
            normalise(priors);
            for (double[][] m : confusion) {
                for (double[] row : m) {
                    normalise(row);
                }
            }

            // E-step, and the log-likelihood of the data under these parameters.
            logLikelihood = 0;
            for (int i = 0; i < n; i++) {
                Item item = items.get(i);
                double[] log = new double[classes];
                for (int k = 0; k < classes; k++) {
                    log[k] = Math.log(priors[k]);
                    for (Vote v : item.votes()) {
                        log[k] += Math.log(confusion[v.labeller()][k][v.label()]);
                    }
                }
                if (item.known() != null) {
                    logLikelihood += log[item.known()];
                    continue; // fixed to its known class
                }
                double max = java.util.Arrays.stream(log).max().orElseThrow();
                double sum = 0;
                for (int k = 0; k < classes; k++) {
                    sum += Math.exp(log[k] - max);
                }
                for (int k = 0; k < classes; k++) {
                    t[i][k] = Math.exp(log[k] - max) / sum;
                }
                logLikelihood += max + Math.log(sum);
            }

            double objective = logLikelihood + logPrior(priors, confusion);
            boolean small = !history.isEmpty() && Math.abs(objective - history.getLast()) <= tolerance * Math.max(1, Math.abs(objective));
            history.add(objective);
            if (small) {
                converged = true;
                break;
            }
        }
        return new Model(priors, confusion, t, iteration, converged, logLikelihood, history);
    }

    /** The Dirichlet prior the pseudo-count stands for, up to a constant. */
    private static double logPrior(double[] priors, double[][][] confusion) {
        double sum = 0;
        for (double p : priors) {
            sum += Math.log(p);
        }
        for (double[][] m : confusion) {
            for (double[] row : m) {
                for (double p : row) {
                    sum += Math.log(p);
                }
            }
        }
        return SMOOTHING * sum;
    }

    private static void normalise(double[] v) {
        double sum = 0;
        for (double x : v) {
            sum += x;
        }
        for (int k = 0; k < v.length; k++) {
            v[k] /= sum;
        }
    }
}
