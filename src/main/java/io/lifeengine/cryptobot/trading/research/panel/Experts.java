package io.lifeengine.cryptobot.trading.research.panel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Learns as it goes: every day gives more money to the rules that did better lately, cash being one of them (which earns nothing and
 * loses nothing). The share of a rule grows with {@code exp(speed x its net log return)}, where a day counts half after {@code halfLife}
 * days. With speed 0 it is the plain mix of the same rules and cash, what learning has to improve on.
 */
record Experts(List<Rule> rules, double speed, int halfLife) implements Strategy {

    private static final double COST = PanelBacktest.FEE + PanelBacktest.SLIPPAGE;

    private record Key(List<Rule> rules) {}

    /** What each rule wanted at each close and its net log return of that day, both worked out only with what was known then. */
    private record Track(int from, double[][][] weights, double[][] gain) {}

    Experts {
        rules = List.copyOf(rules);
        if (rules.size() < 2 || rules.stream().anyMatch(r -> r.rebalance() != 1) || speed < 0 || halfLife < 2) {
            throw new IllegalArgumentException("needs two or more rules that decide every day");
        }
    }

    @Override
    public int top() {
        return rules.stream().mapToInt(Rule::top).max().orElseThrow();
    }

    @Override
    public int rebalance() {
        return 1;
    }

    @Override
    public int parts() {
        return 1;
    }

    @Override
    public void target(Market m, int t, boolean[][] on, double[] weights) {
        Track track = (Track) m.memo.computeIfAbsent(new Key(rules), k -> track(m));
        double[] past = new double[rules.size() + 1]; // the last one is cash
        double day = 1;
        for (int i = t; i > track.from() && day > 1e-4; i--) {
            for (int r = 0; r < rules.size(); r++) {
                past[r] += day * track.gain()[r][i - track.from()];
            }
            day *= Math.pow(0.5, 1.0 / halfLife);
        }
        double most = Arrays.stream(past).max().orElseThrow();
        double[] share = Arrays.stream(past).map(x -> Math.exp(speed * (x - most))).toArray();
        double all = Arrays.stream(share).sum();
        Arrays.fill(weights, 0);
        for (int r = 0; t >= track.from() && r < rules.size(); r++) {
            double[] wanted = track.weights()[r][t - track.from()];
            int[] members = m.members[t];
            for (int i = 0; i < members.length; i++) {
                weights[members[i]] += share[r] / all * wanted[i];
            }
        }
    }

    private Track track(Market m) {
        int from = m.firstDayWith(Selection.START_ASSETS);
        double[][][] wants = new double[rules.size()][m.days - from][];
        double[][] gain = new double[rules.size()][m.days - from];
        for (int r = 0; r < rules.size(); r++) {
            boolean[] on = new boolean[m.assets.length];
            double[] before = new double[m.assets.length];
            double[] now = new double[m.assets.length];
            for (int t = from; t < m.days; t++) {
                rules.get(r).target(m, t, on, now);
                double moved = 0;
                double x = 0;
                for (int a = 0; a < now.length; a++) {
                    if (before[a] > 0) {
                        x += before[a] * m.dailyReturn(a, t);
                    }
                    moved += Math.abs(now[a] - before[a]);
                }
                gain[r][t - from] = t == from ? 0 : Math.log(Math.max(1e-6, 1 + x - COST * moved));
                int[] members = m.members[t];
                wants[r][t - from] = Arrays.stream(members).mapToDouble(a -> now[a]).toArray();
                System.arraycopy(now, 0, before, 0, now.length);
            }
        }
        return new Track(from, wants, gain);
    }

    @Override
    public List<Strategy> family() {
        LinkedHashSet<Strategy> out = new LinkedHashSet<>();
        out.add(this);
        if (speed > 0) {
            for (double x : new double[] {0.5, 2}) {
                out.add(new Experts(rules, speed * x, halfLife));
            }
            for (double x : new double[] {0.66, 1.5}) {
                out.add(new Experts(rules, speed, (int) Math.round(halfLife * x)));
            }
        }
        for (int k = 1; k < 5; k++) {
            int at = k;
            out.add(new Experts(rules.stream().map(r -> (Rule) r.family().get(Math.min(at, r.family().size() - 1))).toList(), speed, halfLife));
        }
        return new ArrayList<>(out);
    }
}
