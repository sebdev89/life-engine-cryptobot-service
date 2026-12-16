package io.lifeengine.cryptobot.trading.research;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.lifeengine.cryptobot.trading.research.Statistics.Shape;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StatisticsTest {

    private static double[] noise(long seed, int n, double mean) {
        Random r = new Random(seed);
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            out[i] = mean + 0.02 * r.nextGaussian();
        }
        return out;
    }

    @Test
    void normalDistribution() {
        assertThat(Statistics.normalCdf(1.96)).isCloseTo(0.97500210, within(1e-6));
        assertThat(Statistics.normalCdf(-1.96)).isCloseTo(0.02499790, within(1e-6));
        assertThat(Statistics.normalQuantile(0.975)).isCloseTo(1.95996, within(1e-4));
    }

    @Test
    @DisplayName("deflated Sharpe: the worked example of Bailey and López de Prado (2014) gives 0.9004")
    void deflatedSharpeOfThePaper() {
        Shape s = new Shape(1250, 2.5 / Math.sqrt(250), -3, 10);
        assertThat(Statistics.deflatedSharpe(s, 100, 0.5 / 250)).isCloseTo(0.90040, within(1e-4));
    }

    @Test
    @DisplayName("deflated Sharpe: one attempt is the plain probabilistic Sharpe, and more attempts can only lower it")
    void moreTrialsDeflateMore() {
        Shape s = new Shape(100, 0.1, 0, 3);
        assertThat(Statistics.deflatedSharpe(s, 1, 0.01)).isCloseTo(0.83952542, within(1e-6));
        assertThat(Statistics.deflatedSharpe(s, 50, 0.01)).isLessThan(Statistics.deflatedSharpe(s, 10, 0.01));
        assertThat(Statistics.deflatedSharpe(new Shape(100, 0, 0, 3), 10, 0.01)).isZero();
    }

    @Test
    @DisplayName("Holm by hand: 0.01, 0.04, 0.03 over 3 tests give 0.03, 0.06, 0.06; hypotheses tried elsewhere count too")
    void holm() {
        assertThat(Statistics.holm(new double[] {0.01, 0.04, 0.03}, 3)).containsExactly(new double[] {0.03, 0.06, 0.06}, within(1e-12));
        assertThat(Statistics.holm(new double[] {0.01, 0.04, 0.03}, 10)[0]).isCloseTo(0.1, within(1e-12));
    }

    @Test
    @DisplayName("timing: knowing tomorrow is significant, always being in is not, and random timing is not")
    void timing() {
        double[] r = noise(1, 500, 0);
        double[] oracle = new double[500];
        double[] always = new double[500];
        double[] coin = new double[500];
        Random random = new Random(2);
        for (int i = 0; i < 500; i++) {
            oracle[i] = r[i] > 0 ? 1 : 0;
            always[i] = 1;
            coin[i] = random.nextInt(2);
        }
        assertThat(Statistics.timingPValue(oracle, r, 0.005)).isLessThan(0.01);
        assertThat(Statistics.timingPValue(always, r, 0.005)).isEqualTo(1);
        assertThat(Statistics.timingPValue(coin, r, 0.005)).isGreaterThan(0.05);
    }

    @Test
    @DisplayName("overfitting: a variant that is always better has probability 0; picking among pure noise is near a coin toss")
    void overfitting() {
        List<double[]> noise = new ArrayList<>();
        double average = 0;
        for (int family = 0; family < 20; family++) {
            noise.clear();
            for (int v = 0; v < 10; v++) {
                noise.add(noise(1_000L * family + v, 800, 0));
            }
            average += Statistics.overfittingProbability(noise, 8) / 20;
        }
        assertThat(average).isBetween(0.3, 0.7);
        noise.add(noise(99, 800, 0.02));
        assertThat(Statistics.overfittingProbability(noise, 8)).isZero();
    }

    @Test
    @DisplayName("bootstrap: the same seed gives the same interval, which holds the observed return and rarely loses with a strong edge")
    void bootstrap() {
        double[] r = noise(3, 600, 0.004);
        Statistics.Bootstrap b = Statistics.bootstrap(r, 1_000, 7);
        assertThat(b).isEqualTo(Statistics.bootstrap(r, 1_000, 7));
        assertThat(Statistics.total(r)).isBetween(b.low(), b.high());
        assertThat(b.lossProbability()).isLessThan(0.05);
        assertThat(Statistics.bootstrap(noise(3, 600, -0.004), 1_000, 7).lossProbability()).isGreaterThan(0.9);
    }

    @Test
    @DisplayName("walk-forward picks with the past only: the variant that shines at the end is not chosen before it does")
    void walkForward() {
        double[] early = new double[100];
        double[] late = new double[100];
        for (int i = 0; i < 100; i++) {
            early[i] = (i < 40 ? 0.02 : -0.01) + (i % 2 == 0 ? 0.001 : -0.001);
            late[i] = (i < 40 ? -0.02 : 0.05) + (i % 2 == 0 ? 0.001 : -0.001);
        }
        Statistics.WalkForward w = Statistics.walkForward(List.of(early, late), new double[100], 6, 0.005);
        assertThat(w.firstTestBar()).isEqualTo(40);
        assertThat(w.chosen().get(0)).isZero();
        assertThat(w.chosen().get(5)).isEqualTo(1);
        // worse than having known: the first stretches were lived with the wrong one
        assertThat(w.strategyReturn()).isLessThan(Statistics.total(java.util.Arrays.copyOfRange(late, 40, 100)));
    }
}
