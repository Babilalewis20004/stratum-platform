package com.labelling.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Dawid-Skene on simulated labellers, whose true confusion matrices and items' true classes are
 * known, so what it recovers can be checked against the truth.
 */
class DawidSkeneTest {

    static final int CLASSES = 3;
    static final double[] PRIORS = {0.5, 0.3, 0.2};

    /** A careful labeller: right 85% of the time, wrong evenly otherwise. */
    static double[][] careful() {
        double[][] m = new double[CLASSES][CLASSES];
        for (int k = 0; k < CLASSES; k++) {
            for (int l = 0; l < CLASSES; l++) {
                m[k][l] = k == l ? 0.85 : 0.15 / (CLASSES - 1);
            }
        }
        return m;
    }

    /** Answers at random, whatever the item. */
    static double[][] spammer() {
        double[][] m = new double[CLASSES][CLASSES];
        for (double[] row : m) {
            java.util.Arrays.fill(row, 1.0 / CLASSES);
        }
        return m;
    }

    /** Leans to class 0: always right on 0, but says 0 for 60% of the others. */
    static double[][] biased() {
        return new double[][] {{1.0, 0, 0}, {0.6, 0.4, 0}, {0.6, 0, 0.4}};
    }

    record World(List<DawidSkene.Item> items, int[] truth, double[][][] labellers) {
        double trueAccuracy(int j) {
            double a = 0;
            for (int k = 0; k < CLASSES; k++) {
                a += PRIORS[k] * labellers[j][k][k];
            }
            return a;
        }
    }

    /** {@code perItem} labellers, picked at random, label each item; the first {@code gold} items are known. */
    static World simulate(long seed, int items, int perItem, int gold, double[][]... labellers) {
        Random random = new Random(seed);
        int[] truth = new int[items];
        List<DawidSkene.Item> out = new ArrayList<>();
        List<Integer> everyone = new ArrayList<>();
        for (int j = 0; j < labellers.length; j++) {
            everyone.add(j);
        }
        for (int i = 0; i < items; i++) {
            truth[i] = draw(PRIORS, random);
            Collections.shuffle(everyone, random);
            List<DawidSkene.Vote> votes = new ArrayList<>();
            for (int j : everyone.subList(0, perItem)) {
                votes.add(new DawidSkene.Vote(j, draw(labellers[j][truth[i]], random)));
            }
            out.add(new DawidSkene.Item(votes, i < gold ? truth[i] : null));
        }
        return new World(out, truth, labellers);
    }

    static int draw(double[] p, Random random) {
        double r = random.nextDouble();
        for (int k = 0; k < p.length; k++) {
            r -= p[k];
            if (r < 0) {
                return k;
            }
        }
        return p.length - 1;
    }

    static double[][][] crowd() {
        return new double[][][] {careful(), careful(), careful(), careful(), careful(), careful(),
                spammer(), spammer(), spammer(), biased()};
    }

    /** Plurality vote, ties going to a random leader (as a fair coin would). */
    static double majorityAccuracy(World w, long seed) {
        Random random = new Random(seed);
        int right = 0;
        for (int i = 0; i < w.items().size(); i++) {
            int[] counts = new int[CLASSES];
            w.items().get(i).votes().forEach(v -> counts[v.label()]++);
            int top = java.util.Arrays.stream(counts).max().orElseThrow();
            List<Integer> leaders = new ArrayList<>();
            for (int k = 0; k < CLASSES; k++) {
                if (counts[k] == top) {
                    leaders.add(k);
                }
            }
            right += leaders.get(random.nextInt(leaders.size())) == w.truth()[i] ? 1 : 0;
        }
        return (double) right / w.items().size();
    }

    static double accuracy(World w, DawidSkene.Model m) {
        int right = 0;
        for (int i = 0; i < w.items().size(); i++) {
            right += m.best(i) == w.truth()[i] ? 1 : 0;
        }
        return (double) right / w.items().size();
    }

    /**
     * Ten labellers, three per item: six careful (85% right), three answering at random and one
     * leaning to class 0. Over five different worlds, Dawid-Skene beats majority vote by at
     * least 4 points (observed: 6 to 9), and recovers every labeller's accuracy and the priors.
     */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5})
    void recoversTheTruthBetterThanMajorityVoteAndTheLabellersAsTheyAre(long seed) {
        World w = simulate(seed, 1000, 3, 0, crowd());
        DawidSkene.Model m = DawidSkene.fit(CLASSES, 10, w.items(), 500, 1e-9);
        assertThat(m.converged()).isTrue();
        assertThat(accuracy(w, m)).isGreaterThan(majorityAccuracy(w, seed) + 0.04);
        for (int j = 0; j < 10; j++) {
            assertThat(m.accuracy(j)).as("labeller %d", j).isCloseTo(w.trueAccuracy(j), within(0.1));
        }
        for (int j = 6; j < 9; j++) {
            assertThat(m.accuracy(j)).as("spammer %d is found out", j).isLessThan(0.45);
        }
        for (int j = 0; j < 6; j++) {
            assertThat(m.accuracy(j)).as("careful %d is trusted", j).isGreaterThan(0.75);
        }
        // It sees only about 90 items of class 1, so this one row is known to about +-0.05 (one standard error).
        assertThat(m.confusion()[9][1][0]).as("the biased labeller says 0 for a 1 about 60 percent of the time")
                .isCloseTo(0.6, within(0.15));
        for (int k = 0; k < CLASSES; k++) {
            assertThat(m.priors()[k]).isCloseTo(PRIORS[k], within(0.05));
        }
    }

    /** EM's guarantee: the objective (here with the smoothing's prior) never goes down. */
    @Test
    void theObjectiveNeverDecreases() {
        DawidSkene.Model m = DawidSkene.fit(CLASSES, 10, simulate(11, 500, 3, 20, crowd()).items(), 300, 0);
        List<Double> o = m.objective();
        assertThat(o).hasSizeGreaterThan(10);
        for (int i = 1; i < o.size(); i++) {
            assertThat(o.get(i)).as("iteration %d", i).isGreaterThanOrEqualTo(o.get(i - 1) - 1e-7 * Math.abs(o.get(i - 1)));
        }
    }

    /** Gold questions stay at their known answer, and help: with them, fewer items are wrong. */
    @Test
    void goldQuestionsAreFixedAndAnchorTheModel() {
        // A harder crowd: the careful labellers are outnumbered.
        double[][][] hard = {careful(), careful(), spammer(), spammer(), spammer(), biased(), biased()};
        int wrongWithout = 0;
        int wrongWith = 0;
        for (long seed = 20; seed < 25; seed++) {
            World plain = simulate(seed, 600, 3, 0, hard);
            World anchored = simulate(seed, 600, 3, 150, hard); // same world, the first 150 known
            DawidSkene.Model a = DawidSkene.fit(CLASSES, hard.length, plain.items(), 500, 1e-9);
            DawidSkene.Model b = DawidSkene.fit(CLASSES, hard.length, anchored.items(), 500, 1e-9);
            for (int i = 0; i < 150; i++) {
                assertThat(b.posteriors()[i][anchored.truth()[i]]).isEqualTo(1.0);
            }
            for (int i = 150; i < 600; i++) {
                wrongWithout += a.best(i) == plain.truth()[i] ? 0 : 1;
                wrongWith += b.best(i) == anchored.truth()[i] ? 0 : 1;
            }
        }
        assertThat(wrongWith).isLessThanOrEqualTo(wrongWithout);
    }

    /** Equally careful labellers who always agree: nothing to reweigh, the answer is the vote. */
    @Test
    void unanimousLabellersGiveTheUnanimousAnswer() {
        List<DawidSkene.Item> items = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            int k = i % CLASSES;
            items.add(new DawidSkene.Item(List.of(new DawidSkene.Vote(0, k), new DawidSkene.Vote(1, k), new DawidSkene.Vote(2, k)), null));
        }
        DawidSkene.Model m = DawidSkene.fit(CLASSES, 3, items, 100, 1e-9);
        for (int i = 0; i < 30; i++) {
            assertThat(m.best(i)).isEqualTo(i % CLASSES);
            assertThat(m.posteriors()[i][i % CLASSES]).isGreaterThan(0.99);
        }
    }
}
