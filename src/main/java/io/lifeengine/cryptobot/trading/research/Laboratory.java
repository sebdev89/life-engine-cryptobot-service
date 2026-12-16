package io.lifeengine.cryptobot.trading.research;

import io.lifeengine.cryptobot.trading.backtest.BacktestReport;
import io.lifeengine.cryptobot.trading.backtest.BacktestStrategy;
import io.lifeengine.cryptobot.trading.backtest.Backtester;
import io.lifeengine.cryptobot.trading.backtest.FeeModel;
import io.lifeengine.cryptobot.trading.backtest.Performance;
import io.lifeengine.cryptobot.trading.backtest.PriceBar;
import io.lifeengine.cryptobot.trading.backtest.Strategies;
import io.lifeengine.cryptobot.trading.backtest.StrategySpec;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Runs {@link Experiment}s (CRYPTO-24). Pure: no clock, network, database, wallet or signer; the architecture test keeps
 * it that way. {@link #ENGINE} names the arithmetic and must change with it, because a stored result is compared byte
 * by byte when it is replayed.
 */
public final class Laboratory {

    public static final String ENGINE = "lab-1";
    public static final BigDecimal CAPITAL = new BigDecimal("1000");
    static final double OUT_OF_SAMPLE = 0.4;
    static final int FOLDS = 6;
    static final int BLOCKS = 8;
    static final int RESAMPLES = 2_000;
    static final int MIN_BARS = 250;
    static final int MIN_ROUND_TRIPS = 10;

    private Laboratory() {}

    /** @param start first bar that trades; the ones before it are history only */
    public static Experiment run(Dataset data, int start, StrategySpec spec, FeeModel fees, long seed) {
        List<PriceBar> bars = data.bars();
        int n = bars.size() - start;
        if (start < spec.historyBars() || n < MIN_BARS) {
            throw new IllegalArgumentException(spec.ref() + " needs " + spec.historyBars() + " candles of history and " + MIN_BARS
                    + " to trade; there are " + start + " and " + n);
        }
        double cost = (fees.feeBps() + fees.slippageBps()) / 10_000.0;
        double[] asset = assetReturns(bars, start);
        Backtester.Trace trace = Backtester.trace(bars, start, spec.strategy(), CAPITAL, fees);
        BacktestReport full = BacktestReport.of(bars, start, spec.strategy(), CAPITAL, fees);

        List<double[]> family = new ArrayList<>();
        List<Double> finals = new ArrayList<>();
        for (BacktestStrategy variant : spec.family()) {
            Backtester.Trace t = Backtester.trace(bars, start, variant, CAPITAL, fees);
            family.add(returns(t));
            finals.add(t.result().returnPct().doubleValue());
        }
        double sol = full.holdSol().returnPct().doubleValue();
        List<Double> sorted = finals.stream().sorted().toList();
        Experiment.Neighbours neighbours = new Experiment.Neighbours(family.size(), (int) finals.stream().filter(x -> x > 0).count(),
                (int) finals.stream().filter(x -> x > 0 && x > sol).count(), round(sorted.get(0)), round(sorted.get(sorted.size() / 2)),
                round(sorted.get(sorted.size() - 1)));

        Statistics.WalkForward wf = Statistics.walkForward(family, asset, FOLDS, cost);
        Experiment.Trades trades = trades(trace, bars, start, spec.strategy().initialSolWeight(), full);
        Experiment.Interval interval = null;
        String unavailable = null;
        if (trades.roundTrips() < MIN_ROUND_TRIPS) {
            unavailable = "only " + trades.roundTrips() + " round trips: too few independent results to resample";
        } else {
            Statistics.Bootstrap b = Statistics.bootstrap(returns(trace), RESAMPLES, seed);
            interval = new Experiment.Interval(b.resamples(), b.blockBars(), pct(b.low()), pct(b.median()), pct(b.high()), round(b.lossProbability()));
        }
        Statistics.Shape shape = Statistics.shape(returns(trace));
        // the weight held while bar i + 1 happens is the one left after bar i
        double[] weights = trace.marks().subList(0, n - 1).stream().mapToDouble(m -> m.solWeight().doubleValue()).toArray();
        return new Experiment(
                spec.ref(),
                spec.params(),
                spec.hypothesis(),
                lookAheadFree(bars, start, spec.strategy(), fees, trace),
                new Statistics.Shape(shape.bars(), round(shape.sharpe()), round(shape.skew()), round(shape.kurtosis())),
                full,
                trades,
                BacktestReport.of(bars, start + n - (int) (n * OUT_OF_SAMPLE), spec.strategy(), CAPITAL, fees),
                BacktestReport.of(bars, start, spec.strategy(), CAPITAL, new FeeModel(fees.feeBps() * 2, fees.slippageBps() * 2)),
                neighbours,
                new Experiment.Forward(wf.folds(), pct(wf.strategyReturn()), pct(wf.assetReturn()),
                        wf.chosen().stream().map(i -> Strategies.params(spec.family().get(i))).toList()),
                family.size() < 2 ? null : round(Statistics.overfittingProbability(family, BLOCKS)),
                round(Statistics.timingPValue(weights, Arrays.copyOfRange(asset, 1, n), cost)),
                interval,
                unavailable,
                family.stream().map(r -> round(Statistics.sharpe(r))).toList());
    }

    /**
     * Runs again with every price after a cut changed. A rule that reads only the past cannot notice before the cut, so
     * any difference is a leak.
     */
    static boolean lookAheadFree(List<PriceBar> bars, int start, BacktestStrategy strategy, FeeModel fees, Backtester.Trace original) {
        int n = bars.size() - start;
        for (int cut : new int[] {n / 4, n / 2, n * 3 / 4}) {
            List<PriceBar> other = new ArrayList<>(bars.subList(0, start + cut));
            for (int i = start + cut; i < bars.size(); i++) {
                other.add(new PriceBar(bars.get(i).time(), bars.get(i).close().multiply(BigDecimal.valueOf(i % 2 == 0 ? 3 : 0.4))));
            }
            if (!Backtester.trace(other, start, strategy, CAPITAL, fees).marks().subList(0, cut).equals(original.marks().subList(0, cut))) {
                return false;
            }
        }
        return true;
    }

    /** Average-cost accounting: each sale realizes its share of what the position cost; what is left open is marked at the end. */
    static Experiment.Trades trades(Backtester.Trace trace, List<PriceBar> bars, int start, BigDecimal initialSolWeight, BacktestReport full) {
        double sol = CAPITAL.multiply(initialSolWeight).doubleValue() / bars.get(start).close().doubleValue();
        double basis = CAPITAL.multiply(initialSolWeight).doubleValue();
        double won = 0;
        double lost = 0;
        int sales = 0;
        int winners = 0;
        int roundTrips = 0;
        for (Backtester.Trade t : trace.trades()) {
            if (t.sol().signum() > 0) {
                sol += t.sol().doubleValue();
                basis -= t.usdc().doubleValue();
            } else {
                double part = Math.min(1, -t.sol().doubleValue() / sol);
                double pnl = t.usdc().doubleValue() - basis * part;
                won += Math.max(0, pnl);
                lost += Math.max(0, -pnl);
                winners += pnl > 0 ? 1 : 0;
                sales++;
                sol *= 1 - part;
                basis *= 1 - part;
                if (sol < 1e-8) {
                    roundTrips++;
                    sol = 0;
                    basis = 0;
                }
            }
        }
        double open = sol * bars.get(bars.size() - 1).close().doubleValue() - basis;
        won += Math.max(0, open);
        lost += Math.max(0, -open);
        double years = Duration.between(bars.get(start).time(), bars.get(bars.size() - 1).time()).toSeconds() / (365.0 * 86_400);
        return new Experiment.Trades(cagr(full.strategy().returnPct(), years), cagr(full.holdSol().returnPct(), years),
                lost == 0 ? null : round(won / lost), roundTrips, sales == 0 ? null : round(100.0 * winners / sales), round(open));
    }

    private static double cagr(BigDecimal returnPct, double years) {
        return round(100 * (StrictMath.pow(Math.max(0, 1 + returnPct.doubleValue() / 100), 1 / years) - 1));
    }

    /** Return of every bar, the first measured from the initial capital (the cost of entering at the first close). */
    private static double[] returns(Backtester.Trace t) {
        List<Performance.Mark> marks = t.marks();
        double[] out = new double[marks.size()];
        double before = CAPITAL.doubleValue();
        for (int i = 0; i < out.length; i++) {
            double now = marks.get(i).equityUsd().doubleValue();
            out[i] = before <= 0 ? 0 : now / before - 1;
            before = now;
        }
        return out;
    }

    private static double[] assetReturns(List<PriceBar> bars, int start) {
        double[] out = new double[bars.size() - start];
        for (int i = 1; i < out.length; i++) {
            out[i] = bars.get(start + i).close().doubleValue() / bars.get(start + i - 1).close().doubleValue() - 1;
        }
        return out;
    }

    private static double pct(double fraction) {
        return round(100 * fraction);
    }

    static double round(double v) {
        return new BigDecimal(v).setScale(6, java.math.RoundingMode.HALF_EVEN).doubleValue();
    }
}
