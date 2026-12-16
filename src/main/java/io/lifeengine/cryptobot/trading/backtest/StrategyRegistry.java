package io.lifeengine.cryptobot.trading.backtest;

import io.lifeengine.cryptobot.trading.indicators.Indicators;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Every strategy version that can be run, by {@code id@version} (CRYPTO-23). Versions are added, never edited:
 * {@code StrategyRegistryTest} pins the parameters of each one. Being here means it can be tested, not that it makes
 * money: in the 2026-12-15 screening (docs/cryptobot/research in the workspace) only {@code donchian@1} ended above
 * USDC, and not by enough to rule out luck. The ideas not implemented yet are in {@code strategies/catalog.json}.
 */
public final class StrategyRegistry {

    private static final Duration HOUR = Duration.ofHours(1);
    private static final Duration DAY = Duration.ofDays(1);
    private static final Map<String, StrategySpec> SPECS = index(List.of(
            new StrategySpec("hold-sol", 1, HOUR, 0, "Benchmark: owning SOL", Strategies.holdSol()),
            new StrategySpec("hold-usdc", 1, HOUR, 0, "Benchmark: doing nothing", Strategies.holdUsdc()),
            new StrategySpec("band-rebalance", 1, HOUR, 0, "Selling rises and buying falls around 50 % earns more than it costs",
                    Strategies.bandRebalance(new BigDecimal("0.5"), 500)),
            new StrategySpec("dca", 1, HOUR, 0, "Buying 50 USD a day avoids a single bad entry", Strategies.dca(new BigDecimal("50"), 24)),
            daily("donchian", "entryBars=20;exitBars=10", "A close above the last 20 starts a trend that outlasts the entry cost",
                    c -> donchian(c, 20, 10)),
            daily("sma-rotation", "smaBars=200", "Below its 200-day average SOL falls more than it rises",
                    c -> c.size() >= 200 && last(c) > sma(c, 200) ? 1 : 0),
            daily("ema-cross", "fastBars=20;slowBars=50", "A fast average above a slow one marks a trend that continues",
                    c -> c.size() > 50 && Indicators.ema(c, 20) > Indicators.ema(c, 50) ? 1 : 0),
            daily("rsi-reversion", "rsiBars=14;smoothing=simple;entryBelow=30;exitAbove=50", "After an oversold fall the price bounces",
                    c -> rsiReversion(c, 14, 30, 50)),
            daily("sma-vol-target", "smaBars=50;volBars=30;annualVol=0.4", "Above its 50-day average, holding less when SOL is wild cuts the falls more than the gains",
                    c -> c.size() >= 50 && last(c) > sma(c, 50) ? Math.min(1, 0.4 / annualVol(c, 30)) : 0)));

    private StrategyRegistry() {}

    public static List<StrategySpec> all() {
        return List.copyOf(SPECS.values());
    }

    /** Empty when {@code ref} is not a versioned reference; an error when it is one nobody registered. */
    public static Optional<StrategySpec> find(String ref) {
        if (ref == null || ref.indexOf('@') < 0) {
            return Optional.empty();
        }
        StrategySpec spec = SPECS.get(ref.trim());
        if (spec == null) {
            throw new IllegalArgumentException("unknown strategy version '" + ref + "' " + SPECS.keySet());
        }
        return Optional.of(spec);
    }

    private static StrategySpec daily(String id, String params, String hypothesis, SignalStrategy.Signal signal) {
        return new StrategySpec(id, 1, DAY, SignalStrategy.WINDOW, hypothesis, new SignalStrategy(id, params, signal));
    }

    private static Map<String, StrategySpec> index(List<StrategySpec> specs) {
        Map<String, StrategySpec> out = new LinkedHashMap<>();
        for (StrategySpec s : specs) {
            if (out.put(s.ref(), s) != null) {
                throw new IllegalStateException("duplicate strategy version " + s.ref());
            }
        }
        return Collections.unmodifiableMap(out);
    }

    // ---- rules, over closes oldest first --------------------------------------------------------------------------

    /** In at a close above the previous {@code entry} closes, out at one below the previous {@code exit}. */
    static double donchian(List<Double> c, int entry, int exit) {
        double in = 0;
        for (int i = entry; i < c.size(); i++) {
            if (c.get(i) > Collections.max(c.subList(i - entry, i))) {
                in = 1;
            } else if (c.get(i) < Collections.min(c.subList(i - exit, i))) {
                in = 0;
            }
        }
        return in;
    }

    /** In below {@code entry}, out above {@code exit}. The RSI is over the last {@code n} changes only, without Wilder's smoothing. */
    static double rsiReversion(List<Double> c, int n, double entry, double exit) {
        double in = 0;
        for (int i = n; i < c.size(); i++) {
            double rsi = Indicators.rsi(c.subList(i - n, i + 1), n);
            in = rsi < entry ? 1 : rsi > exit ? 0 : in;
        }
        return in;
    }

    static double sma(List<Double> c, int n) {
        return c.subList(c.size() - n, c.size()).stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    }

    /** Annualized deviation of the last {@code n} daily log returns. */
    static double annualVol(List<Double> c, int n) {
        double[] r = new double[n];
        double mean = 0;
        for (int i = 0; i < n; i++) {
            int at = c.size() - n + i;
            r[i] = Math.log(c.get(at) / c.get(at - 1));
            mean += r[i] / n;
        }
        double var = 0;
        for (double x : r) {
            var += (x - mean) * (x - mean) / n;
        }
        return Math.sqrt(var * 365);
    }

    private static double last(List<Double> c) {
        return c.get(c.size() - 1);
    }
}
