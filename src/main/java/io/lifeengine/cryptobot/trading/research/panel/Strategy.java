package io.lifeengine.cryptobot.trading.research.panel;

import java.util.List;

/** Something that chooses weights at a close: a {@link Rule} or a {@link Blend} of them. */
interface Strategy {

    int top();

    int rebalance();

    /** Rules inside, each with its own memory of what it was in. */
    int parts();

    void target(Market m, int t, boolean[][] on, double[] weights);

    /** Itself first, then its neighbours. */
    List<Strategy> family();
}
