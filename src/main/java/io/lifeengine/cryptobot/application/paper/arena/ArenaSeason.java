package io.lifeengine.cryptobot.application.paper.arena;

import io.lifeengine.cryptobot.trading.backtest.StrategyRegistry;
import io.lifeengine.cryptobot.trading.backtest.StrategySpec;
import java.math.BigDecimal;
import java.util.List;

/**
 * What competes in a season, fixed before its first candle: {@code ArenaSeasonTest} pins it. A new strategy, market or
 * rule is a new season with its own benchmarks, never a late entry in a running one.
 */
public final class ArenaSeason {

    public static final String ID = "arena-1";
    public static final BigDecimal CAPITAL_ARS = new BigDecimal("100000.00");
    public static final List<String> PRODUCTS = List.of("SOL-USD", "BTC-USD", "ETH-USD");
    /** Buying the asset on the first candle and never selling. */
    public static final String HOLD = "hold-sol@1";
    public static final List<String> STRATEGIES =
            List.of("donchian@1", "sma-rotation@1", "ema-cross@1", "rsi-reversion@1", "sma-vol-target@1");

    private ArenaSeason() {}

    /** The candidates and the benchmark that holds the asset. Holding USDC needs no portfolio: it is the capital. */
    static List<StrategySpec> entrants() {
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(HOLD), STRATEGIES.stream())
                .map(ref -> StrategyRegistry.find(ref).orElseThrow()).toList();
    }
}
