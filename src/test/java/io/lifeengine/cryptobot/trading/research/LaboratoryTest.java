package io.lifeengine.cryptobot.trading.research;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import io.lifeengine.cryptobot.trading.backtest.BacktestReport;
import io.lifeengine.cryptobot.trading.backtest.BacktestStrategy;
import io.lifeengine.cryptobot.trading.backtest.Backtester;
import io.lifeengine.cryptobot.trading.backtest.FeeModel;
import io.lifeengine.cryptobot.trading.backtest.PriceBar;
import io.lifeengine.cryptobot.trading.backtest.StrategyRegistry;
import io.lifeengine.cryptobot.trading.backtest.StrategySpec;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LaboratoryTest {

    private static final Duration DAY = Duration.ofDays(1);

    static List<PriceBar> walk(long seed, int n) {
        Random r = new Random(seed);
        List<PriceBar> out = new ArrayList<>();
        double p = 100;
        for (int i = 0; i < n; i++) {
            p *= Math.exp(0.04 * r.nextGaussian());
            out.add(new PriceBar(Instant.parse("2024-01-01T00:00:00Z").plus(DAY.multipliedBy(i)), BigDecimal.valueOf(Math.round(p * 1e4) / 1e4)));
        }
        return out;
    }

    private static List<PriceBar> bars(double... closes) {
        List<PriceBar> out = new ArrayList<>();
        for (double c : closes) {
            out.add(new PriceBar(Instant.EPOCH.plus(DAY.multipliedBy(out.size())), BigDecimal.valueOf(c)));
        }
        return out;
    }

    private static Dataset data(List<PriceBar> bars) {
        return new Dataset("test", "SOL-USD", DAY, bars);
    }

    private static StrategySpec spec(String ref) {
        return StrategyRegistry.find(ref).orElseThrow();
    }

    @Test
    @DisplayName("the dataset hash names source, market, candle size and every price, and survives being stored")
    void datasetHash() {
        Dataset d = data(walk(1, 30));
        assertThat(Dataset.parse("test", "SOL-USD", DAY, d.csv()).hash()).isEqualTo(d.hash()).hasSize(64);
        List<PriceBar> changed = new ArrayList<>(d.bars());
        changed.set(5, new PriceBar(changed.get(5).time(), changed.get(5).close().add(new BigDecimal("0.0001"))));
        assertThat(data(changed).hash()).isNotEqualTo(d.hash());
        assertThat(new Dataset("other", "SOL-USD", DAY, d.bars()).hash()).isNotEqualTo(d.hash());
        assertThat(new Dataset("test", "BTC-USD", DAY, d.bars()).hash()).isNotEqualTo(d.hash());
        changed.remove(10);
        assertThat(data(changed).missingBars()).isEqualTo(1);
    }

    @Test
    @DisplayName("same inputs, same experiment; the window and its last 40 % are measured by the same backtester as always")
    void reproducible() {
        Dataset d = data(walk(2, 750));
        Experiment e = Laboratory.run(d, 250, spec("donchian@1"), FeeModel.DEFAULT, 1);
        assertThat(Laboratory.run(d, 250, spec("donchian@1"), FeeModel.DEFAULT, 1)).isEqualTo(e);
        assertThat(e.full()).isEqualTo(BacktestReport.of(d.bars(), 250, spec("donchian@1").strategy(), Laboratory.CAPITAL, FeeModel.DEFAULT));
        assertThat(e.outOfSample().strategy().bars()).isEqualTo(200);
        assertThat(e.outOfSample().strategy().to()).isEqualTo(d.to());
        assertThat(e.doubleCost().fees()).isEqualTo(new FeeModel(60, 40));
        assertThat(e.doubleCost().strategy().finalUsd()).isLessThan(e.full().strategy().finalUsd());
        assertThat(e.neighbours().variants()).isEqualTo(spec("donchian@1").family().size());
        assertThat(e.lookAheadFree()).isTrue();
    }

    @Test
    void everyDailyStrategyIsLookAheadFree() {
        Dataset d = data(walk(3, 600));
        StrategyRegistry.all().stream().filter(s -> s.historyBars() > 0)
                .forEach(s -> assertThat(Laboratory.run(d, 250, s, FeeModel.DEFAULT, 1).lookAheadFree()).as(s.ref()).isTrue());
    }

    @Test
    @DisplayName("a decision that changes with what comes later is caught, even when the leak is state kept between runs")
    void lookAheadIsCaught() {
        List<PriceBar> bars = walk(4, 400);
        BacktestStrategy leaky = new Leaky(bars.size());
        assertThat(Laboratory.lookAheadFree(bars, 0, leaky, FeeModel.DEFAULT,
                Backtester.trace(bars, 0, leaky, Laboratory.CAPITAL, FeeModel.DEFAULT))).isFalse();
    }

    /** Once it has reached the end of the series it behaves differently at the start: a leak a sublist cannot stop. */
    private static final class Leaky implements BacktestStrategy {
        private final int bars;
        private boolean secondRun;

        Leaky(int bars) {
            this.bars = bars;
        }

        @Override
        public String id() {
            return "leaky";
        }

        @Override
        public BigDecimal initialSolWeight() {
            return BigDecimal.ZERO;
        }

        @Override
        public BigDecimal decide(int i, PriceBar bar, Holdings h) {
            if (i == bars - 1) {
                secondRun = true;
            }
            return i == 10 && secondRun ? h.usdc() : BigDecimal.ZERO;
        }
    }

    @Test
    @DisplayName("trades by hand: a win of 100, a loss of 55 and an open gain of 27.5 are a profit factor of 127.5 / 55")
    void tradesByHand() {
        List<PriceBar> bars = bars(100, 110, 110, 104.5, 100, 102.63157894736842);
        FeeModel free = new FeeModel(0, 0);
        // in at 100, out at 110 (+100); in at 110, out at 104.5 (−55); in at 100, still open
        BacktestStrategy s = new Scripted(new int[] {1, -1, 1, -1, 1, 0});
        Backtester.Trace t = Backtester.trace(bars, 0, s, Laboratory.CAPITAL, free);
        Experiment.Trades r = Laboratory.trades(t, bars, 0, BigDecimal.ZERO, BacktestReport.of(bars, s, Laboratory.CAPITAL, free));
        assertThat(r.roundTrips()).isEqualTo(2);
        assertThat(r.winRatePct()).isEqualTo(50);
        // 1100 in at 110 is 10 SOL; out at 104.5 is 1045; 10.45 SOL open gain 2.6316 each
        assertThat(r.openPnlUsd()).isCloseTo(27.5, within(0.001));
        assertThat(r.profitFactor()).isCloseTo((100 + 27.5) / 55, within(0.001));
    }

    private record Scripted(int[] side) implements BacktestStrategy {
        @Override
        public String id() {
            return "scripted";
        }

        @Override
        public BigDecimal initialSolWeight() {
            return BigDecimal.ZERO;
        }

        @Override
        public BigDecimal decide(int i, PriceBar bar, Holdings h) {
            return side[i] > 0 ? h.usdc() : side[i] < 0 ? h.sol().multiply(bar.close()).negate() : BigDecimal.ZERO;
        }
    }

    @Test
    void tooLittleDataIsRefused() {
        assertThatThrownBy(() -> Laboratory.run(data(walk(5, 450)), 250, spec("donchian@1"), FeeModel.DEFAULT, 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("250 to trade");
        assertThatThrownBy(() -> Laboratory.run(data(walk(5, 600)), 100, spec("donchian@1"), FeeModel.DEFAULT, 1))
                .hasMessageContaining("candles of history");
    }

    @Test
    @DisplayName("on 30 random markets, where no rule can have an edge, not one strategy becomes a candidate")
    void noiseIsRejected() {
        List<StrategySpec> daily = StrategyRegistry.all().stream().filter(s -> s.historyBars() > 0).toList();
        int beatBoth = 0;
        for (int market = 0; market < 30; market++) {
            Dataset d = data(walk(100 + market, 850));
            List<Experiment> es = daily.stream().map(s -> Laboratory.run(d, 250, s, FeeModel.DEFAULT, 1)).toList();
            beatBoth += (int) es.stream().filter(e -> e.full().beatsDoingNothing()).count();
            assertThat(Verdict.of(es, d.missingBars(), 70, 10)).extracting(Verdict::outcome).containsOnly("REJECTED");
        }
        // the point of the other checks: by luck alone, some did beat SOL and USDC
        assertThat(beatBoth).isPositive();
    }
}
