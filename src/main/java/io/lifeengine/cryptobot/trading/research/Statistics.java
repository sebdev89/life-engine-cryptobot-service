package io.lifeengine.cryptobot.trading.research;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * The statistics that separate a rule with an edge from one that was lucky (CRYPTO-24). Pure and deterministic:
 * {@link StrictMath} and the specified {@link Random}, so every platform gets the same numbers. Returns are per bar.
 */
public final class Statistics {

    private static final double EULER = 0.5772156649015329;

    private Statistics() {}

    public static double mean(double[] x) {
        double s = 0;
        for (double v : x) {
            s += v;
        }
        return s / x.length;
    }

    /** Central moment of order {@code k}. */
    private static double moment(double[] x, double mean, int k) {
        double s = 0;
        for (double v : x) {
            s += StrictMath.pow(v - mean, k);
        }
        return s / x.length;
    }

    /** Mean over deviation, not annualized; 0 for a flat series. */
    public static double sharpe(double[] r) {
        double m = mean(r);
        double sd = StrictMath.sqrt(moment(r, m, 2));
        return sd < 1e-15 ? 0 : m / sd;
    }

    /** Compounded return of a series, 0.1 = 10 %. */
    public static double total(double[] r) {
        double v = 1;
        for (double x : r) {
            v *= 1 + x;
        }
        return v - 1;
    }

    /** Standard normal distribution (Abramowitz and Stegun 26.2.17, error below 1e-7). */
    public static double normalCdf(double x) {
        double t = 1 / (1 + 0.2316419 * Math.abs(x));
        double tail = StrictMath.exp(-x * x / 2) / StrictMath.sqrt(2 * Math.PI)
                * t * (0.319381530 + t * (-0.356563782 + t * (1.781477937 + t * (-1.821255978 + t * 1.330274429))));
        return x >= 0 ? 1 - tail : tail;
    }

    static double normalQuantile(double p) {
        double lo = -10;
        double hi = 10;
        for (int i = 0; i < 80; i++) {
            double mid = (lo + hi) / 2;
            if (normalCdf(mid) < p) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return (lo + hi) / 2;
    }

    /**
     * Deflated Sharpe ratio (Bailey and López de Prado, 2014): the probability that the true Sharpe is above zero once
     * the best of {@code trials} attempts is expected to look good by luck alone, corrected for fat tails and length.
     *
     * @param trialVariance variance of the per-bar Sharpe across the attempts
     */
    public static double deflatedSharpe(Shape s, int trials, double trialVariance) {
        if (s.sharpe() == 0) {
            return 0;
        }
        double luck = trials < 2 ? 0 : StrictMath.sqrt(trialVariance)
                * ((1 - EULER) * normalQuantile(1 - 1.0 / trials) + EULER * normalQuantile(1 - 1.0 / (trials * Math.E)));
        double spread = StrictMath.sqrt(Math.max(1e-12, 1 - s.skew() * s.sharpe() + (s.kurtosis() - 1) / 4 * s.sharpe() * s.sharpe()));
        return normalCdf((s.sharpe() - luck) * StrictMath.sqrt(s.bars() - 1.0) / spread);
    }

    /** What the deflated Sharpe needs from a return series. {@code kurtosis} is 3 for a normal one. */
    public record Shape(int bars, double sharpe, double skew, double kurtosis) {}

    public static Shape shape(double[] r) {
        double m = mean(r);
        double var = moment(r, m, 2);
        return var < 1e-30 ? new Shape(r.length, 0, 0, 3)
                : new Shape(r.length, sharpe(r), moment(r, m, 3) / StrictMath.pow(var, 1.5), moment(r, m, 4) / (var * var));
    }

    public static double variance(double[] x) {
        return x.length < 2 ? 0 : moment(x, mean(x), 2) * x.length / (x.length - 1);
    }

    /**
     * Was the timing good, or only the exposure? Slides the same sequence of weights along the prices and says how often
     * a slide does at least as well. The weights keep their shape, so it compares against equally long and equally
     * frequent positions. {@code weights[i]} is held while {@code assetReturns[i]} happens.
     */
    public static double timingPValue(double[] weights, double[] assetReturns, double costRate) {
        int n = weights.length;
        double actual = shifted(weights, assetReturns, costRate, 0);
        int shifts = Math.min(n - 1, 2_000);
        int asGood = 0;
        for (int k = 1; k <= shifts; k++) {
            int by = (int) ((long) k * (n - 1) / shifts);
            if (shifted(weights, assetReturns, costRate, by) >= actual - 1e-12) {
                asGood++;
            }
        }
        return (asGood + 1.0) / (shifts + 1.0);
    }

    private static double shifted(double[] w, double[] r, double cost, int by) {
        double log = 0;
        double held = 0;
        for (int i = 0; i < r.length; i++) {
            double target = w[(i + by) % w.length];
            log += StrictMath.log1p(-Math.abs(target - held) * cost) + StrictMath.log1p(Math.max(-0.999999, target * r[i]));
            held = target;
        }
        return log;
    }

    /** Holm's correction. {@code tests} counts every hypothesis ever tried, not only the ones in {@code p}. */
    public static double[] holm(double[] p, int tests) {
        Integer[] order = new Integer[p.length];
        Arrays.setAll(order, i -> i);
        Arrays.sort(order, (a, b) -> Double.compare(p[a], p[b]));
        double[] out = new double[p.length];
        double floor = 0;
        for (int rank = 0; rank < order.length; rank++) {
            floor = Math.max(floor, Math.min(1, p[order[rank]] * (Math.max(tests, p.length) - rank)));
            out[order[rank]] = floor;
        }
        return out;
    }

    /**
     * Probability of backtest overfitting (combinatorially symmetric cross-validation, Bailey et al., 2015): over every
     * way of splitting the window in two halves of {@code blocks / 2} blocks, how often the variant that won one half
     * ends in the lower half of the ranking in the other.
     *
     * @param variants one return series per variant, all over the same bars
     */
    public static double overfittingProbability(List<double[]> variants, int blocks) {
        int n = variants.get(0).length;
        int bad = 0;
        int splits = 0;
        for (int mask = 0; mask < 1 << blocks; mask++) {
            if (Integer.bitCount(mask) != blocks / 2) {
                continue;
            }
            double[] in = new double[variants.size()];
            double[] out = new double[variants.size()];
            for (int v = 0; v < variants.size(); v++) {
                in[v] = sharpe(pick(variants.get(v), n, blocks, mask));
                out[v] = sharpe(pick(variants.get(v), n, blocks, ~mask));
            }
            int best = argMax(in);
            double below = 0;
            for (int v = 0; v < out.length; v++) {
                if (v != best) {
                    below += out[v] < out[best] ? 1 : out[v] == out[best] ? 0.5 : 0;
                }
            }
            splits++;
            bad += (below + 1) / (out.length + 1) <= 0.5 ? 1 : 0;
        }
        return (double) bad / splits;
    }

    private static double[] pick(double[] r, int n, int blocks, int mask) {
        double[] out = new double[n];
        int at = 0;
        for (int b = 0; b < blocks; b++) {
            if ((mask >> b & 1) == 1) {
                int from = (int) ((long) b * n / blocks);
                int to = (int) ((long) (b + 1) * n / blocks);
                System.arraycopy(r, from, out, at, to - from);
                at += to - from;
            }
        }
        return Arrays.copyOf(out, at);
    }

    static int argMax(double[] x) {
        int best = 0;
        for (int i = 1; i < x.length; i++) {
            if (x[i] > x[best]) {
                best = i;
            }
        }
        return best;
    }

    /** Percentiles 2.5, 50 and 97.5 of the total return, and how often the resample lost money. */
    public record Bootstrap(int resamples, int blockBars, double low, double median, double high, double lossProbability) {}

    /**
     * Circular block bootstrap of the total return. Blocks, not single bars: returns of a strategy that holds for weeks
     * are not independent, and shuffling them one by one would make the interval too narrow.
     */
    public static Bootstrap bootstrap(double[] r, int resamples, long seed) {
        int n = r.length;
        int block = Math.max(5, (int) StrictMath.round(2 * StrictMath.cbrt(n)));
        Random random = new Random(seed);
        double[] totals = new double[resamples];
        int losses = 0;
        for (int s = 0; s < resamples; s++) {
            double log = 0;
            for (int i = 0; i < n; i += block) {
                int from = random.nextInt(n);
                for (int j = 0; j < block && i + j < n; j++) {
                    log += StrictMath.log1p(r[(from + j) % n]);
                }
            }
            totals[s] = StrictMath.expm1(log);
            losses += totals[s] < 0 ? 1 : 0;
        }
        Arrays.sort(totals);
        return new Bootstrap(resamples, block, totals[(int) (resamples * 0.025)], totals[resamples / 2], totals[(int) (resamples * 0.975)],
                (double) losses / resamples);
    }

    /** What choosing the parameters with the past only would have made. */
    public record WalkForward(int folds, int firstTestBar, double strategyReturn, double assetReturn, List<Integer> chosen) {}

    /**
     * Anchored walk-forward: at each fold takes the variant with the best Sharpe so far and lives with it over the next
     * stretch, which it has not seen. The first 40 % only trains. Changing variant pays a full exit and entry.
     */
    public static WalkForward walkForward(List<double[]> variants, double[] assetReturns, int folds, double costRate) {
        int n = assetReturns.length;
        int first = (int) (n * 0.4);
        double value = 1;
        List<Integer> chosen = new ArrayList<>();
        for (int f = 0; f < folds; f++) {
            int from = first + (int) ((long) f * (n - first) / folds);
            int to = first + (int) ((long) (f + 1) * (n - first) / folds);
            double[] past = new double[variants.size()];
            for (int v = 0; v < past.length; v++) {
                past[v] = sharpe(Arrays.copyOf(variants.get(v), from));
            }
            int best = argMax(past);
            if (!chosen.isEmpty() && chosen.get(chosen.size() - 1) != best) {
                value *= (1 - costRate) * (1 - costRate);
            }
            chosen.add(best);
            value *= 1 + total(Arrays.copyOfRange(variants.get(best), from, to));
        }
        return new WalkForward(folds, first, value - 1, total(Arrays.copyOfRange(assetReturns, first, n)), chosen);
    }
}
