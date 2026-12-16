package io.lifeengine.cryptobot.trading.backtest;

import java.time.Duration;
import java.util.List;

/**
 * One version of a strategy (CRYPTO-23): what it is, what it expects to exploit and what it needs to run. A version
 * never changes; another parameter is another version.
 *
 * @param historyBars closed candles it must be given before its first decision
 * @param hypothesis why it could make money, written before looking at the result
 * @param family the same rule with other parameters, this version included: what tells a robust rule from a lucky
 *     number, and how many attempts its result has to be discounted for
 */
public record StrategySpec(String id, int version, Duration timeframe, int historyBars, String hypothesis, BacktestStrategy strategy,
        List<BacktestStrategy> family) {

    public StrategySpec {
        family = List.copyOf(family);
        if (version < 1 || historyBars < 0 || hypothesis == null || hypothesis.isBlank() || !strategy.id().equals(id)
                || family.stream().noneMatch(f -> Strategies.params(f).equals(Strategies.params(strategy)))) {
            throw new IllegalArgumentException("invalid strategy spec " + id + "@" + version);
        }
    }

    /** {@code donchian@1}: how a result names the exact rule that produced it. */
    public String ref() {
        return id + "@" + version;
    }

    public String params() {
        return Strategies.params(strategy);
    }
}
