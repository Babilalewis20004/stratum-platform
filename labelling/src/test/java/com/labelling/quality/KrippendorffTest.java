package com.labelling.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Checked against the worked examples in Krippendorff, "Computing Krippendorff's Alpha-Reliability"
 * (2011), which give alpha to three decimals.
 */
class KrippendorffTest {

    static final Integer N = null;

    /** Units as columns: one row per coder, as in the paper. */
    static Krippendorff.Result alpha(Krippendorff.Metric metric, Object[]... coders) {
        Krippendorff k = new Krippendorff(metric);
        for (int unit = 0; unit < coders[0].length; unit++) {
            List<Object> values = new ArrayList<>();
            for (Object[] coder : coders) {
                Object v = coder[unit];
                values.add(v == null ? null : metric == Krippendorff.Metric.INTERVAL ? ((Number) v).doubleValue() : v);
            }
            k.add(1, values);
        }
        return k.result();
    }

    /** Section C: four coders, twelve units, values 1 to 5, missing judgements. */
    static final Object[][] FOUR_CODERS = {
            {1, 2, 3, 3, 2, 1, 4, 1, 2, N, N, N},
            {1, 2, 3, 3, 2, 2, 4, 1, 2, 5, N, 3},
            {N, 3, 3, 3, 2, 3, 4, 2, 2, 5, 1, N},
            {1, 2, 3, 3, 2, 4, 4, 1, 2, 5, 1, N},
    };

    @Test
    void fourCodersWithMissingValuesNominal() {
        Krippendorff.Result r = alpha(Krippendorff.Metric.NOMINAL, FOUR_CODERS);
        assertThat(r.alpha()).isCloseTo(0.743, within(0.0005));
        assertThat(r.units()).as("unit 12 has one value and is not pairable").isEqualTo(11);
        assertThat(r.pairableValues()).isEqualTo(40.0);
    }

    @Test
    void fourCodersWithMissingValuesInterval() {
        assertThat(alpha(Krippendorff.Metric.INTERVAL, FOUR_CODERS).alpha()).isCloseTo(0.849, within(0.0005));
    }

    /** Section A: two coders, binary values. */
    @Test
    void twoCodersBinary() {
        Krippendorff.Result r = alpha(Krippendorff.Metric.NOMINAL,
                new Object[] {0, 1, 0, 0, 0, 0, 0, 0, 1, 0},
                new Object[] {1, 1, 1, 0, 0, 1, 0, 0, 0, 0});
        assertThat(r.alpha()).isCloseTo(0.095, within(0.0005));
    }

    /** Section B: two coders, nominal categories. */
    @Test
    void twoCodersNominal() {
        Krippendorff.Result r = alpha(Krippendorff.Metric.NOMINAL,
                "aabbdcccedda".chars().mapToObj(c -> (Object) String.valueOf((char) c)).toArray(),
                "babbbcccedd d".replace(" ", "").chars().mapToObj(c -> (Object) String.valueOf((char) c)).toArray());
        assertThat(r.alpha()).isCloseTo(0.692, within(0.0005));
    }

    @Test
    void perfectAgreementIsOneAndNoVariationIsUndefined() {
        assertThat(alpha(Krippendorff.Metric.NOMINAL, new Object[] {"a", "b", "c"}, new Object[] {"a", "b", "c"}).alpha())
                .isEqualTo(1.0);
        assertThat(alpha(Krippendorff.Metric.NOMINAL, new Object[] {"a", "a"}, new Object[] {"a", "a"}).alpha())
                .as("everyone always said 'a': nothing could have disagreed").isNull();
        assertThat(new Krippendorff(Krippendorff.Metric.NOMINAL).result().alpha()).isNull();
    }

    @Test
    void aWeightedUnitIsTheSameAsThatManyCopies() {
        Random random = new Random(42);
        for (int trial = 0; trial < 50; trial++) {
            Krippendorff weighted = new Krippendorff(Krippendorff.Metric.NOMINAL);
            Krippendorff copied = new Krippendorff(Krippendorff.Metric.NOMINAL);
            for (int unit = 0; unit < 8; unit++) {
                List<Object> values = new ArrayList<>();
                for (int coder = 0; coder < 4; coder++) {
                    int v = random.nextInt(4);
                    values.add(v == 3 ? null : v);
                }
                int weight = 1 + random.nextInt(5);
                weighted.add(weight, values);
                for (int i = 0; i < weight; i++) {
                    copied.add(1, values);
                }
            }
            Double a = weighted.result().alpha();
            Double b = copied.result().alpha();
            if (a == null) {
                assertThat(b).isNull();
            } else {
                assertThat(a).isCloseTo(b, within(1e-9));
            }
        }
    }

    @Test
    void theOrderOfCodersDoesNotMatter() {
        Object[][] reversed = FOUR_CODERS.clone();
        java.util.Collections.reverse(Arrays.asList(reversed));
        assertThat(alpha(Krippendorff.Metric.NOMINAL, reversed).alpha())
                .isCloseTo(alpha(Krippendorff.Metric.NOMINAL, FOUR_CODERS).alpha(), within(1e-12));
    }
}
