package io.lifeengine.cryptobot.trading.backtest;

import io.lifeengine.cryptobot.trading.indicators.Indicators;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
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
            new StrategySpec("hold-sol", 1, HOUR, 0, "Benchmark: owning SOL", Strategies.holdSol(), List.of(Strategies.holdSol())),
            new StrategySpec("hold-usdc", 1, HOUR, 0, "Benchmark: doing nothing", Strategies.holdUsdc(), List.of(Strategies.holdUsdc())),
            new StrategySpec("band-rebalance", 1, HOUR, 0, "Selling rises and buying falls around 50 % earns more than it costs",
                    Strategies.bandRebalance(new BigDecimal("0.5"), 500), bands()),
            new StrategySpec("dca", 1, HOUR, 0, "Buying 50 USD a day avoids a single bad entry", Strategies.dca(new BigDecimal("50"), 24), dcas()),
            daily("A close above the last 20 starts a trend that outlasts the entry cost", donchianRule(20, 10), donchians()),
            daily("Below its 200-day average SOL falls more than it rises", smaRule(200),
                    List.of(smaRule(50), smaRule(100), smaRule(150), smaRule(200), smaRule(250))),
            daily("A fast average above a slow one marks a trend that continues", emaRule(20, 50), emas()),
            daily("After an oversold fall the price bounces", rsiRule(14, 30, 50), rsis()),
            daily("Above its 50-day average, holding less when SOL is wild cuts the falls more than the gains", volRule(50, 30, 0.4), vols())));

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

    private static StrategySpec daily(String hypothesis, BacktestStrategy strategy, List<BacktestStrategy> family) {
        return new StrategySpec(strategy.id(), 1, DAY, SignalStrategy.WINDOW, hypothesis, strategy, family);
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

    // ---- one rule, its parameters and its neighbours ---------------------------------------------------------------

    private static BacktestStrategy donchianRule(int entry, int exit) {
        return new SignalStrategy("donchian", "entryBars=" + entry + ";exitBars=" + exit, c -> donchian(c, entry, exit));
    }

    private static List<BacktestStrategy> donchians() {
        List<BacktestStrategy> out = new ArrayList<>();
        for (int entry : new int[] {10, 15, 20, 25, 30, 40, 55}) {
            for (int exit : new int[] {5, 10, 20}) {
                if (exit < entry) {
                    out.add(donchianRule(entry, exit));
                }
            }
        }
        return out;
    }

    private static BacktestStrategy smaRule(int n) {
        return new SignalStrategy("sma-rotation", "smaBars=" + n, c -> c.size() >= n && last(c) > sma(c, n) ? 1 : 0);
    }

    private static BacktestStrategy emaRule(int fast, int slow) {
        return new SignalStrategy("ema-cross", "fastBars=" + fast + ";slowBars=" + slow,
                c -> c.size() > slow && Indicators.ema(c, fast) > Indicators.ema(c, slow) ? 1 : 0);
    }

    private static List<BacktestStrategy> emas() {
        List<BacktestStrategy> out = new ArrayList<>();
        for (int fast : new int[] {10, 15, 20, 30}) {
            for (int slow : new int[] {40, 50, 100}) {
                out.add(emaRule(fast, slow));
            }
        }
        return out;
    }

    private static BacktestStrategy rsiRule(int n, int entry, int exit) {
        return new SignalStrategy("rsi-reversion", "rsiBars=" + n + ";smoothing=simple;entryBelow=" + entry + ";exitAbove=" + exit,
                c -> rsiReversion(c, n, entry, exit));
    }

    private static List<BacktestStrategy> rsis() {
        List<BacktestStrategy> out = new ArrayList<>();
        for (int n : new int[] {7, 14, 21}) {
            for (int entry : new int[] {25, 30, 35}) {
                for (int exit : new int[] {50, 60}) {
                    out.add(rsiRule(n, entry, exit));
                }
            }
        }
        return out;
    }

    private static BacktestStrategy volRule(int sma, int vol, double target) {
        return new SignalStrategy("sma-vol-target", "smaBars=" + sma + ";volBars=" + vol + ";annualVol=" + target,
                c -> c.size() >= Math.max(sma, vol + 1) && last(c) > sma(c, sma) ? Math.min(1, target / annualVol(c, vol)) : 0);
    }

    private static List<BacktestStrategy> vols() {
        List<BacktestStrategy> out = new ArrayList<>();
        for (int sma : new int[] {50, 100}) {
            for (int vol : new int[] {20, 30, 60}) {
                for (double target : new double[] {0.3, 0.4, 0.5}) {
                    out.add(volRule(sma, vol, target));
                }
            }
        }
        return out;
    }

    private static List<BacktestStrategy> bands() {
        List<BacktestStrategy> out = new ArrayList<>();
        for (String weight : new String[] {"0.25", "0.5", "0.75"}) {
            for (int band : new int[] {250, 500, 1_000}) {
                out.add(Strategies.bandRebalance(new BigDecimal(weight), band));
            }
        }
        return out;
    }

    private static List<BacktestStrategy> dcas() {
        List<BacktestStrategy> out = new ArrayList<>();
        for (String usd : new String[] {"25", "50", "100"}) {
            for (int every : new int[] {24, 168}) {
                out.add(Strategies.dca(new BigDecimal(usd), every));
            }
        }
        return out;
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
            r[i] = StrictMath.log(c.get(at) / c.get(at - 1));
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
