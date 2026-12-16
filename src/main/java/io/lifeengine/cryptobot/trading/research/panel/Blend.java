package io.lifeengine.cryptobot.trading.research.panel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

/** Equal parts of several rules in one portfolio: what one buys another may sell, and only the difference is traded. */
record Blend(List<Rule> rules) implements Strategy {

    Blend {
        rules = List.copyOf(rules);
        if (rules.size() < 2 || rules.stream().anyMatch(r -> r.rebalance() != 1)) {
            throw new IllegalArgumentException("a blend needs two or more rules that decide every day");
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
        return rules.size();
    }

    @Override
    public void target(Market m, int t, boolean[][] on, double[] weights) {
        double[] one = new double[weights.length];
        Arrays.fill(weights, 0);
        for (int i = 0; i < rules.size(); i++) {
            rules.get(i).target(m, t, on[i], one);
            for (int a = 0; a < one.length; a++) {
                weights[a] += one[a] / rules.size();
            }
        }
    }

    /** Moves every rule to its neighbour number {@code k} at once. */
    @Override
    public List<Strategy> family() {
        LinkedHashSet<Strategy> out = new LinkedHashSet<>();
        int most = rules.stream().mapToInt(r -> r.family().size()).max().orElseThrow();
        for (int k = 0; k < most; k++) {
            int at = k;
            out.add(new Blend(rules.stream().map(r -> (Rule) r.family().get(at < r.family().size() ? at : 0)).toList()));
        }
        return new ArrayList<>(out);
    }
}
