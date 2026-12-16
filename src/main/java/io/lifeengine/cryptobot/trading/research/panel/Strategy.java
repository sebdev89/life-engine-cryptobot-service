package io.lifeengine.cryptobot.trading.research.panel;

import java.util.List;

/** Something that chooses weights at a close. */
interface Strategy {

    int top();

    int rebalance();

    /** Rules inside, each with its own memory of what it was in. */
    int parts();

    void target(Market m, int t, boolean[][] on, double[] weights);

    /** What runs: itself, unless it has to remember more than {@code on}. Each run asks for its own. */
    default Strategy fresh() {
        return this;
    }

    /** Itself first, then its neighbours. */
    List<Strategy> family();
}
