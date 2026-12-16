package io.lifeengine.cryptobot.trading.research.panel;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The same strategy with less of it when the risk is high: never more than the size that kept {@code volatility} percent a year over
 * the last 30 days, and nothing at all while the most traded asset is under its {@code filterDays} average (0: no filter). Both are
 * read every day, whatever the rhythm of the strategy inside. It never adds exposure.
 */
record Preserved(Strategy inner, double volatility, int filterDays) implements Strategy {

    static final int WINDOW = 30;

    Preserved {
        if (volatility <= 0 || volatility > 100 || filterDays < 0 || filterDays > Market.HISTORY || inner instanceof Preserved) {
            throw new IllegalArgumentException("not a valid limit: " + volatility + " % and " + filterDays + " days");
        }
    }

    @Override
    public int top() {
        return inner.top();
    }

    @Override
    public int rebalance() {
        return 1;
    }

    @Override
    public int parts() {
        return inner.parts();
    }

    @Override
    public void target(Market m, int t, boolean[][] on, double[] weights) {
        throw new IllegalStateException("needs the memory of fresh()");
    }

    /** One run: remembers what the strategy inside wanted on its last decision. */
    @Override
    public Strategy fresh() {
        Strategy once = inner.fresh();
        Preserved rule = this;
        return new Strategy() {
            private double[] wanted;
            private int since;

            @Override
            public int top() {
                return rule.top();
            }

            @Override
            public int rebalance() {
                return 1;
            }

            @Override
            public int parts() {
                return rule.parts();
            }

            @Override
            public List<Strategy> family() {
                return rule.family();
            }

            @Override
            public void target(Market m, int t, boolean[][] on, double[] weights) {
                if (wanted == null) {
                    wanted = new double[weights.length];
                    since = t;
                }
                if ((t - since) % inner.rebalance() == 0) {
                    once.target(m, t, on, wanted);
                }
                double share = share(m, t, wanted);
                for (int a = 0; a < weights.length; a++) {
                    weights[a] = share * wanted[a];
                }
            }
        };
    }

    double share(Market m, int t, double[] wanted) {
        if (filterDays > 0) {
            int leader = m.members[t].length == 0 ? -1 : m.members[t][0];
            if (leader < 0 || m.first[leader] > t - filterDays || m.last[leader] < t
                    || m.close[leader][t] <= (m.sumClose[leader][t + 1] - m.sumClose[leader][t + 1 - filterDays]) / filterDays) {
                return 0;
            }
        }
        double mean = 0;
        double square = 0;
        for (int i = t - WINDOW + 1; i <= t; i++) {
            double r = 0;
            for (int a = 0; a < wanted.length; a++) {
                if (wanted[a] > 0) {
                    r += wanted[a] * (m.sumReturn[a][i + 1] - m.sumReturn[a][i]);
                }
            }
            mean += r / WINDOW;
            square += r * r / WINDOW;
        }
        double yearly = 100 * Math.sqrt(Math.max(0, square - mean * mean) * 365);
        return yearly <= volatility ? 1 : volatility / yearly;
    }

    /** Itself, the neighbours of the strategy inside, and its own limits a fifth away. */
    @Override
    public List<Strategy> family() {
        LinkedHashSet<Strategy> out = new LinkedHashSet<>();
        inner.family().forEach(x -> out.add(new Preserved(x, volatility, filterDays)));
        for (double x : new double[] {0.8, 1.25}) {
            out.add(new Preserved(inner, volatility * x, filterDays));
            if (filterDays > 0) {
                out.add(new Preserved(inner, volatility, (int) Math.min(Market.HISTORY, Math.round(filterDays * x))));
            }
        }
        return new ArrayList<>(out);
    }
}
