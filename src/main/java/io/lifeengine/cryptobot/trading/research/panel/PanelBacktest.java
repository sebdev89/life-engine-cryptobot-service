package io.lifeengine.cryptobot.trading.research.panel;

/**
 * Trades a {@link Strategy} over a {@link Market}: decided at a close, filled at the next open, never more than a hundredth of
 * what the asset trades in a day. Returns are per day and net.
 */
final class PanelBacktest {

    static final double FEE = 0.003;
    static final double SLIPPAGE = 0.002;
    /** Extra slippage of an order as large as a day of trading; it grows with the square root of the share. */
    static final double IMPACT = 0.05;
    static final double MAX_SHARE = 0.01;
    static final double MIN_ORDER = 10;
    /** A position is left alone until it is this far from its target. */
    static final double BAND = 0.2;
    /** What is lost, on top of costs, when an asset stops trading while it is held. */
    static final double DELISTING_LOSS = 0.1;

    /**
     * @param returns one per day after {@code start}
     * @param exposure share of the equity in assets at each close
     * @param exits positions closed completely
     * @param weights what it wants to hold after the last decision
     */
    record Result(double[] returns, double[] exposure, int exits, double turnover, double costs, int limited, double[] weights) {}

    private PanelBacktest() {}

    static Result run(Market m, Strategy strategy, int start, int end, double capital, double costFactor) {
        Strategy rule = strategy.fresh();
        int assets = m.assets.length;
        double[] units = new double[assets];
        double[] weights = new double[assets];
        boolean[][] on = new boolean[rule.parts()][assets];
        double[] returns = new double[end - start];
        double[] exposure = new double[end - start];
        double cash = capital;
        double equity = capital;
        double turnover = 0;
        double costs = 0;
        int exits = 0;
        int limited = 0;
        for (int t = start; t < end; t++) {
            boolean decides = (t - start) % rule.rebalance() == 0;
            if (decides) {
                rule.target(m, t, on, weights);
            }
            int next = t + 1;
            double atOpen = cash;
            for (int a = 0; a < assets; a++) {
                if (units[a] > 0 && m.last[a] < next) {
                    double value = units[a] * m.close[a][m.last[a]];
                    double cost = value * Math.min(1, DELISTING_LOSS + (FEE + SLIPPAGE) * costFactor);
                    cash += value - cost;
                    atOpen += value - cost;
                    costs += cost;
                    units[a] = 0;
                    exits++;
                } else if (units[a] > 0) {
                    atOpen += units[a] * price(m, a, next);
                }
            }
            if (decides) {
                for (int side = 0; side < 2; side++) { // sells first: they pay for the buys
                    for (int a = 0; a < assets; a++) {
                        if (units[a] == 0 && weights[a] == 0 || m.last[a] < next || Double.isNaN(m.open[a][next])
                                || !(m.volume[a][next] > 0)) {
                            continue;
                        }
                        double price = m.open[a][next];
                        double now = units[a] * price;
                        double wanted = weights[a] * atOpen - now;
                        boolean leaves = weights[a] == 0;
                        if (wanted < 0 != (side == 0) || !leaves && Math.abs(wanted) < Math.max(MIN_ORDER, BAND * weights[a] * atOpen)) {
                            continue;
                        }
                        double daily = (m.sumVolume[a][t + 1] - m.sumVolume[a][Math.max(0, t + 1 - Market.VOLUME_DAYS)]) / Market.VOLUME_DAYS;
                        double size = Math.min(Math.abs(wanted), side == 0 ? now : cash);
                        if (size > MAX_SHARE * daily) {
                            size = MAX_SHARE * daily;
                            limited++;
                        }
                        if (size < MIN_ORDER && !leaves) {
                            continue;
                        }
                        double rate = (FEE + SLIPPAGE + IMPACT * Math.sqrt(daily <= 0 ? 0 : size / daily)) * costFactor;
                        turnover += size;
                        costs += size * rate;
                        if (side == 0) {
                            units[a] -= size / price;
                            cash += size * (1 - rate);
                            if (size >= now * (1 - 1e-9)) {
                                units[a] = 0;
                                exits++;
                            }
                        } else {
                            units[a] += size * (1 - rate) / price;
                            cash -= size;
                        }
                    }
                }
            }
            double held = 0;
            for (int a = 0; a < assets; a++) {
                if (units[a] > 0) {
                    held += units[a] * m.close[a][next];
                }
            }
            returns[t - start] = (cash + held) / equity - 1;
            equity = cash + held;
            exposure[t - start] = held / equity;
        }
        return new Result(returns, exposure, exits, turnover / capital, costs, limited, weights);
    }

    private static double price(Market m, int a, int t) {
        return Double.isNaN(m.open[a][t]) ? m.close[a][t] : m.open[a][t];
    }

    /** Equal parts of the {@code top} most traded, set again every day and for free: harder to beat than the one that can be bought. */
    static double[] basket(Market m, int top, int start, int end) {
        double[] out = new double[end - start];
        for (int t = start; t < end; t++) {
            int n = Math.min(top, m.members[t].length);
            int alive = 0;
            for (int i = 0; i < n; i++) {
                int a = m.members[t][i];
                if (m.last[a] >= t) {
                    alive++;
                    out[t - start] += m.dailyReturn(a, t + 1);
                }
            }
            out[t - start] /= Math.max(1, alive);
        }
        return out;
    }
}
