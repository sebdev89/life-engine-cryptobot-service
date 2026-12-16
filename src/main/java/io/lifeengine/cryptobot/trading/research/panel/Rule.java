package io.lifeengine.cryptobot.trading.research.panel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * A hypothesis an agent may propose: one of ten rules and its numbers, the vocabulary of
 * {@code scripts/research/hypothesis.schema.json}. Long or cash. {@link #target} reads closes up to the day it decides on.
 */
public record Rule(Kind kind, int lookback, int second, double enter, double exit, int hold, int top, boolean inverseVolatility, int rebalance)
        implements Strategy {

    public enum Kind {
        RETURN_SIGN, ABOVE_AVERAGE, AVERAGE_CROSS, CHANNEL_BREAKOUT, RELATIVE_STRENGTH, RSI, PULLBACK_IN_TREND, RATIO_ZSCORE, VOLATILITY_SQUEEZE,
        RISK_ADJUSTED_STRENGTH
    }

    static final int VOLATILITY_DAYS = 30;
    private static final double[] SCALES = {0.8, 1, 1.25};

    public Rule {
        boolean ok = lookback >= 2 && lookback <= 200 && second >= 0 && second <= 200 && top >= 1 && top <= Market.UNIVERSE
                && rebalance >= 1 && rebalance <= 30 && switch (kind) {
                    case RETURN_SIGN, ABOVE_AVERAGE -> true;
                    case AVERAGE_CROSS -> lookback < second;
                    case CHANNEL_BREAKOUT -> second >= 2 && second <= lookback;
                    case RELATIVE_STRENGTH, RISK_ADJUSTED_STRENGTH -> hold >= 1 && hold < top;
                    case RSI -> enter > 0 && enter < exit && exit < 100;
                    case PULLBACK_IN_TREND -> second >= 20 && enter > 0 && enter < exit && exit < 100;
                    case RATIO_ZSCORE -> enter > 0 && Math.abs(exit) < enter && top >= 2;
                    case VOLATILITY_SQUEEZE -> enter > 0 && enter <= 50 && second >= 2;
                };
        if (!ok) {
            throw new IllegalArgumentException("not a valid rule: " + kind + " " + lookback + " " + second + " " + enter + " " + exit + " " + hold + " top " + top);
        }
    }

    private boolean ranks() {
        return kind == Kind.RELATIVE_STRENGTH || kind == Kind.RISK_ADJUSTED_STRENGTH;
    }

    @Override
    public int parts() {
        return 1;
    }

    @Override
    public void target(Market m, int t, boolean[][] on, double[] weights) {
        target(m, t, on[0], weights);
    }

    /** The assets to hold from the next open, with their weights; the rest is cash. {@code on} is what the rule was already in. */
    void target(Market m, int t, boolean[] on, double[] weights) {
        Arrays.fill(weights, 0);
        int[] all = m.members[t];
        int n = Math.min(top, all.length);
        boolean[] next = new boolean[on.length];
        if (ranks()) {
            strongest(m, t, all, n, next);
        } else if (kind == Kind.RATIO_ZSCORE) {
            ratio(m, t, all, on, next);
        } else {
            for (int i = 0; i < n; i++) {
                next[all[i]] = m.last[all[i]] >= t && m.first[all[i]] <= t - lookback && signal(m, all[i], t, on[all[i]]);
            }
        }
        System.arraycopy(next, 0, on, 0, on.length);
        double slots = ranks() ? hold : kind == Kind.RATIO_ZSCORE ? 1 : n;
        double total = 0;
        if (inverseVolatility) {
            for (int i = 0; i < n; i++) {
                total += 1 / Math.max(1e-4, m.deviation(all[i], t, VOLATILITY_DAYS));
            }
        }
        for (int i = 0; i < n; i++) {
            int a = all[i];
            if (on[a]) {
                // with inverse volatility a slot is worth more for a calm asset, and all of them together never pass 100 %
                weights[a] = inverseVolatility ? Math.min(1, n / slots / Math.max(1e-4, m.deviation(a, t, VOLATILITY_DAYS)) / total) : 1 / slots;
            }
        }
        double sum = Arrays.stream(weights).sum();
        if (sum > 1) {
            for (int i = 0; i < n; i++) {
                weights[all[i]] /= sum;
            }
        }
    }

    private boolean signal(Market m, int a, int t, boolean on) {
        double[] c = m.close[a];
        return switch (kind) {
            case RETURN_SIGN -> 100 * (c[t] / c[t - lookback] - 1) > enter
                    && (second == 0 || t - second >= m.first[a] && 100 * (c[t] / c[t - second] - 1) > enter);
            case ABOVE_AVERAGE -> c[t] > average(m, a, t, lookback);
            case AVERAGE_CROSS -> t - second >= m.first[a] && average(m, a, t, lookback) > average(m, a, t, second);
            case CHANNEL_BREAKOUT -> on ? c[t] >= lowest(c, t, second) : c[t] > highest(c, t, lookback);
            case RSI -> on ? rsi(m, a, t) <= exit : rsi(m, a, t) < enter;
            case PULLBACK_IN_TREND -> t - second >= m.first[a] && (on ? rsi(m, a, t) <= exit : c[t] > average(m, a, t, second) && rsi(m, a, t) < enter);
            case VOLATILITY_SQUEEZE -> on ? c[t] >= lowest(c, t, second) : t - second >= m.first[a] && c[t] > highest(c, t, second) && calm(m, a, t);
            case RELATIVE_STRENGTH, RISK_ADJUSTED_STRENGTH, RATIO_ZSCORE -> throw new IllegalStateException();
        };
    }

    private void strongest(Market m, int t, int[] all, int n, boolean[] next) {
        double[] past = new double[n];
        for (int i = 0; i < n; i++) {
            int a = all[i];
            past[i] = m.last[a] >= t && m.first[a] <= t - lookback ? m.close[a][t] / m.close[a][t - lookback] - 1 : -1;
            if (kind == Kind.RISK_ADJUSTED_STRENGTH && past[i] > 0) {
                past[i] /= Math.max(1e-4, m.deviation(a, t, lookback));
            }
        }
        for (int k = 0; k < hold; k++) {
            int best = -1;
            for (int i = 0; i < n; i++) {
                if (past[i] > 0 && !next[all[i]] && (best < 0 || past[i] > past[best])) {
                    best = i;
                }
            }
            if (best >= 0) {
                next[all[best]] = true;
            }
        }
    }

    private void ratio(Market m, int t, int[] all, boolean[] on, boolean[] next) {
        if (all.length < 2) {
            return;
        }
        int a = all[0];
        int b = all[1];
        if (m.last[a] < t || m.last[b] < t || Math.max(m.first[a], m.first[b]) > t - lookback) {
            return;
        }
        double mean = 0;
        double square = 0;
        for (int i = t - lookback + 1; i <= t; i++) {
            double r = Math.log(m.close[a][i] / m.close[b][i]);
            mean += r / lookback;
            square += r * r / lookback;
        }
        double deviation = Math.sqrt(Math.max(0, square - mean * mean));
        double z = deviation < 1e-12 ? 0 : (Math.log(m.close[a][t] / m.close[b][t]) - mean) / deviation;
        next[a] = z < -enter || on[a] && z < -exit;
        next[b] = z > enter || on[b] && z > exit;
    }

    private static double average(Market m, int a, int t, int n) {
        return (m.sumClose[a][t + 1] - m.sumClose[a][t + 1 - n]) / n;
    }

    /** Of the {@code n} closes before {@code t}. */
    private static double highest(double[] c, int t, int n) {
        double x = c[t - 1];
        for (int i = t - n; i < t; i++) {
            x = Math.max(x, c[i]);
        }
        return x;
    }

    private static double lowest(double[] c, int t, int n) {
        double x = c[t - 1];
        for (int i = t - n; i < t; i++) {
            x = Math.min(x, c[i]);
        }
        return x;
    }

    /** Share of the gains in all the movement of the window, in percent (Cutler's form: plain averages of daily returns). */
    private double rsi(Market m, int a, int t) {
        double gain = m.sumGain[a][t + 1] - m.sumGain[a][t + 1 - lookback];
        double loss = gain - (m.sumReturn[a][t + 1] - m.sumReturn[a][t + 1 - lookback]);
        return gain + loss < 1e-12 ? 50 : 100 * gain / (gain + loss);
    }

    /** Today's volatility against the one of each of the last 200 days that had enough history, 60 at least. */
    private boolean calm(Market m, int a, int t) {
        double now = m.deviation(a, t, lookback);
        int below = 0;
        int seen = 0;
        for (int i = t - 1; i >= t - Market.HISTORY && i - lookback >= m.first[a]; i--) {
            seen++;
            below += m.deviation(a, i, lookback) < now ? 1 : 0;
        }
        return seen >= 60 && 100.0 * below / seen <= enter;
    }

    /** The rule itself first, then the ones with numbers a fifth away. An edge that only exists at one number is not one. */
    @Override
    public List<Strategy> family() {
        Set<Strategy> out = new LinkedHashSet<>();
        out.add(this);
        for (double x : SCALES) {
            for (double y : SCALES) {
                int look = Math.clamp(Math.round(lookback * x), 2, 200);
                int other = second == 0 ? 0 : Math.clamp(Math.round(second * y), 2, 200);
                double in = second == 0 || kind == Kind.PULLBACK_IN_TREND ? enter * (kind == Kind.PULLBACK_IN_TREND ? x : y) : enter;
                int kept = ranks() ? Math.clamp(Math.round(hold * y), 1, top - 1) : hold;
                try {
                    out.add(new Rule(kind, kind == Kind.PULLBACK_IN_TREND ? lookback : look, other, in, exit, kept, top, inverseVolatility, rebalance));
                } catch (IllegalArgumentException e) {
                    // a neighbour outside the vocabulary is not a neighbour
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** Any rule of the vocabulary, as a careless agent would draw it. */
    static Rule random(Random r) {
        while (true) {
            Kind kind = Kind.values()[r.nextInt(Kind.values().length)];
            int look = (int) Math.round(Math.exp(Math.log(3) + r.nextDouble() * Math.log(180 / 3.0)));
            int second = (int) Math.round(Math.exp(Math.log(3) + r.nextDouble() * Math.log(180 / 3.0)));
            boolean oscillator = kind == Kind.RSI || kind == Kind.PULLBACK_IN_TREND;
            double enter = switch (kind) {
                case RETURN_SIGN -> r.nextInt(3) * 5;
                case RSI, PULLBACK_IN_TREND -> 15 + r.nextInt(30);
                case RATIO_ZSCORE -> 1 + r.nextInt(4) * 0.5;
                case VOLATILITY_SQUEEZE -> 10 + r.nextInt(30);
                default -> 0;
            };
            boolean usesSecond = kind != Kind.ABOVE_AVERAGE && kind != Kind.RELATIVE_STRENGTH && kind != Kind.RISK_ADJUSTED_STRENGTH && kind != Kind.RSI && kind != Kind.RATIO_ZSCORE
                    && (kind != Kind.RETURN_SIGN || r.nextBoolean());
            try {
                return new Rule(kind, oscillator ? 2 + r.nextInt(20) : look, usesSecond ? second : 0, enter, oscillator ? 50 + r.nextInt(30) : 0,
                        kind == Kind.RELATIVE_STRENGTH || kind == Kind.RISK_ADJUSTED_STRENGTH ? 1 + r.nextInt(5) : 0, 2 + r.nextInt(19), r.nextBoolean(), new int[] {1, 1, 5, 7, 14, 30}[r.nextInt(6)]);
            } catch (IllegalArgumentException e) {
                // draw again
            }
        }
    }
}
