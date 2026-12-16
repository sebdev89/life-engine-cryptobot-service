package io.lifeengine.cryptobot.trading.backtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lifeengine.cryptobot.trading.backtest.BacktestStrategy.Holdings;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StrategyRegistryTest {

    private static final BigDecimal K = new BigDecimal("1000");

    @Test
    @DisplayName("a version is frozen: if this test fails, register a new version instead of changing the map")
    void versionsAreFrozen() {
        Map<String, String> actual = new TreeMap<>();
        StrategyRegistry.all().forEach(s -> actual.put(s.ref(), s.timeframe().toHours() + "h " + s.params()));
        assertThat(actual).isEqualTo(new TreeMap<>(Map.of(
                "hold-sol@1", "1h ",
                "hold-usdc@1", "1h ",
                "band-rebalance@1", "1h targetSolWeight=0.5;bandBps=500",
                "dca@1", "1h dcaAmountUsd=50;dcaEveryBars=24",
                "donchian@1", "24h entryBars=20;exitBars=10",
                "sma-rotation@1", "24h smaBars=200",
                "ema-cross@1", "24h fastBars=20;slowBars=50",
                "rsi-reversion@1", "24h rsiBars=14;smoothing=simple;entryBelow=30;exitAbove=50",
                "sma-vol-target@1", "24h smaBars=50;volBars=30;annualVol=0.4")));
    }

    @Test
    void theFourOldOnesAreTheSameRules() {
        List<PriceBar> bars = bars(randomWalk(1, 500));
        Map.of("hold-sol@1", Strategies.named("hold-sol", null, null, null, null),
                        "hold-usdc@1", Strategies.named("hold-usdc", null, null, null, null),
                        "band-rebalance@1", Strategies.named("band-rebalance", null, null, null, null),
                        "dca@1", Strategies.named("dca", null, null, new BigDecimal("50"), 24))
                .forEach((ref, old) -> assertThat(Backtester.run(bars, spec(ref).strategy(), K, FeeModel.DEFAULT))
                        .as(ref).isEqualTo(Backtester.run(bars, old, K, FeeModel.DEFAULT)));
    }

    @Test
    void unknownVersionsAreErrorsAndPlainNamesAreNotVersions() {
        assertThat(StrategyRegistry.find("band-rebalance")).isEmpty();
        assertThat(StrategyRegistry.find(null)).isEmpty();
        assertThatThrownBy(() -> StrategyRegistry.find("donchian@2")).hasMessageContaining("donchian@2");
    }

    @Test
    @DisplayName("Donchian 3/2 by hand: in above the last 3, held on a tie, out below the last 2")
    void donchianByHand() {
        assertThat(StrategyRegistry.donchian(List.of(10., 11., 12.), 3, 2)).isEqualTo(0);
        assertThat(StrategyRegistry.donchian(List.of(10., 11., 12., 12.), 3, 2)).isEqualTo(0);
        assertThat(StrategyRegistry.donchian(List.of(10., 11., 12., 13.), 3, 2)).isEqualTo(1);
        assertThat(StrategyRegistry.donchian(List.of(10., 11., 12., 13., 12.), 3, 2)).isEqualTo(1);
        assertThat(StrategyRegistry.donchian(List.of(10., 11., 12., 13., 12., 11.), 3, 2)).isEqualTo(0);
    }

    @Test
    @DisplayName("RSI over 2 changes by hand: 0 enters, 50 holds, 100 leaves")
    void rsiReversionByHand() {
        assertThat(StrategyRegistry.rsiReversion(List.of(10., 9., 8.), 2, 30, 50)).isEqualTo(1);
        assertThat(StrategyRegistry.rsiReversion(List.of(10., 9., 8., 9.), 2, 30, 50)).isEqualTo(1);
        assertThat(StrategyRegistry.rsiReversion(List.of(10., 9., 8., 9., 10.), 2, 30, 50)).isEqualTo(0);
    }

    @Test
    @DisplayName("averages and volatility by hand: daily returns of ±10 % (log) are 0.1 × √365 a year")
    void averageAndVolatilityByHand() {
        assertThat(StrategyRegistry.sma(List.of(100., 1., 2., 3.), 3)).isEqualTo(2);
        double up = Math.exp(0.1);
        assertThat(StrategyRegistry.annualVol(List.of(1., up, 1., up, 1.), 4)).isCloseTo(0.1 * Math.sqrt(365), within(1e-9));
    }

    @Test
    @DisplayName("a steady rise puts the trend rules in SOL and a steady fall takes them out")
    void trendRulesFollowTheTrend() {
        List<Double> up = new ArrayList<>();
        for (int i = 1; i <= 250; i++) {
            up.add(100.0 + i);
        }
        for (String ref : List.of("donchian@1", "sma-rotation@1", "ema-cross@1", "sma-vol-target@1")) {
            assertThat(target(ref, up)).as(ref).isEqualTo(1);
            assertThat(target(ref, up.reversed())).as(ref).isEqualTo(0);
        }
        assertThat(target("rsi-reversion@1", up.reversed())).isEqualTo(1);
    }

    @Test
    @DisplayName("without enough closes every daily rule stays in USDC")
    void tooShort() {
        StrategyRegistry.all().stream().filter(s -> s.historyBars() > 0)
                .forEach(s -> assertThat(target(s.ref(), List.of(3., 2., 4.))).as(s.ref()).isEqualTo(0));
    }

    @Test
    @DisplayName("no rule sees the future: with another tail, every decision before it is the same")
    void noLookAhead() {
        List<Double> a = randomWalk(7, 700);
        List<Double> b = new ArrayList<>(a.subList(0, 500));
        randomWalk(8, 200).forEach(x -> b.add(x * 3));
        for (StrategySpec s : StrategyRegistry.all()) {
            List<String> da = decisions(s, a);
            assertThat(da.subList(0, 250)).as(s.ref()).isEqualTo(decisions(s, b).subList(0, 250));
            // and the run up to bar 500 does not change when the rest exists
            assertThat(decisions(s, a.subList(0, 500))).as(s.ref()).isEqualTo(da.subList(0, 250));
        }
    }

    @Test
    @DisplayName("in and out move everything, so the next bar has nothing left to trade")
    void entersAndLeavesWhole() {
        BacktestStrategy s = new SignalStrategy("t", "", c -> c.get(c.size() - 1) > 10 ? 1 : 0);
        BacktestResult r = Backtester.run(bars(List.of(10., 11., 12.3, 9.7, 9., 9.)), s, K, FeeModel.DEFAULT);
        assertThat(r.trades()).isEqualTo(2);
        assertThat(r.finalSol()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("the catalogue has the 100 ideas, and says it is implemented only when a registered version exists")
    void catalogue() throws Exception {
        JsonNode cat = new ObjectMapper().readTree(getClass().getResourceAsStream("/strategies/catalog.json"));
        assertThat(cat).hasSize(100);
        for (int i = 0; i < 100; i++) {
            JsonNode e = cat.get(i);
            assertThat(e.get("number").asInt()).isEqualTo(i + 1);
            assertThat(e.get("name").asText()).isNotBlank();
            assertThat(e.has("strategy")).as(e.toString()).isEqualTo(e.get("status").asText().equals("IMPLEMENTED"));
            if (e.has("strategy")) {
                assertThat(StrategyRegistry.find(e.get("strategy").asText())).isPresent();
            }
        }
    }

    private static StrategySpec spec(String ref) {
        return StrategyRegistry.find(ref).orElseThrow();
    }

    private static double target(String ref, List<Double> closes) {
        return ((SignalStrategy) spec(ref).strategy()).target(bars(closes));
    }

    /** What the strategy decided at each bar from 250 on, recorded while the backtester runs it. */
    private static List<String> decisions(StrategySpec s, List<Double> closes) {
        List<String> out = new ArrayList<>();
        Backtester.run(bars(closes), 250, new BacktestStrategy() {
            @Override
            public String id() {
                return s.id();
            }

            @Override
            public BigDecimal initialSolWeight() {
                return s.strategy().initialSolWeight();
            }

            @Override
            public BigDecimal decide(int index, PriceBar bar, Holdings h) {
                throw new UnsupportedOperationException();
            }

            @Override
            public BigDecimal decide(int index, List<PriceBar> history, Holdings h) {
                BigDecimal d = s.strategy().decide(index, history, h);
                out.add(d.toPlainString());
                return d;
            }
        }, K, FeeModel.DEFAULT);
        return out;
    }

    private static List<Double> randomWalk(long seed, int n) {
        Random r = new Random(seed);
        List<Double> out = new ArrayList<>();
        double p = 100;
        for (int i = 0; i < n; i++) {
            p *= Math.exp(r.nextGaussian() * 0.04);
            out.add(p);
        }
        return out;
    }

    private static List<PriceBar> bars(List<Double> closes) {
        List<PriceBar> out = new ArrayList<>();
        for (int i = 0; i < closes.size(); i++) {
            out.add(new PriceBar(Instant.EPOCH.plusSeconds(i * 86_400L), BigDecimal.valueOf(closes.get(i))));
        }
        return out;
    }
}
