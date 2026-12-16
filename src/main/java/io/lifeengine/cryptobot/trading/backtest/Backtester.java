package io.lifeengine.cryptobot.trading.backtest;

import io.lifeengine.cryptobot.trading.backtest.BacktestStrategy.Holdings;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Replays a SOL/USD close series through a {@link BacktestStrategy} and measures it net of costs (KAN-1216,
 * CryptoBot v2). Deterministic by construction: BigDecimal arithmetic with a fixed MathContext, SOL
 * truncated to lamports (9 decimals) and USDC to its 6 decimals, rounding always against the strategy. Same
 * bars, strategy and fees → byte-identical result.
 *
 * <p>The capital is allocated for free at the first close (see {@link FeeModel}); then, at every close (the
 * first included), the strategy decides and the trade fills per {@link Execution}, the same model paper trading
 * uses. Equity is marked at each close after the trade and measured by {@link Performance}.
 */
public final class Backtester {

    private Backtester() {}

    public static BacktestResult run(List<PriceBar> bars, BacktestStrategy strategy, BigDecimal initialUsd, FeeModel fees) {
        return run(bars, 0, strategy, initialUsd, fees);
    }

    /**
     * Same, trading and measuring only from {@code start} on: the bars before it are history a rule that looks back may
     * read (a 200-day average needs 200 days before its first decision) and no money moves on them.
     */
    public static BacktestResult run(List<PriceBar> series, int start, BacktestStrategy strategy, BigDecimal initialUsd, FeeModel fees) {
        return trace(series, start, strategy, initialUsd, fees).result();
    }

    /** One fill: what it added to (or took from) each side. */
    public record Trade(int bar, BigDecimal sol, BigDecimal usdc) {}

    /** A run bar by bar: the marks after each close and every fill, for the statistics a summary cannot give. */
    public record Trace(BacktestResult result, List<Performance.Mark> marks, List<Trade> trades) {}

    /** {@link #run} keeping the whole path. */
    public static Trace trace(List<PriceBar> series, int start, BacktestStrategy strategy, BigDecimal initialUsd, FeeModel fees) {
        Objects.requireNonNull(strategy, "strategy");
        Objects.requireNonNull(fees, "fees");
        if (initialUsd == null || initialUsd.signum() <= 0) {
            throw new IllegalArgumentException("initialUsd must be positive: " + initialUsd);
        }
        if (series == null || start < 0 || series.size() - start < 2) {
            throw new IllegalArgumentException("a backtest needs at least 2 bars");
        }
        for (int i = 1; i < series.size(); i++) {
            if (!series.get(i).time().isAfter(series.get(i - 1).time())) {
                throw new IllegalArgumentException("bars must be strictly increasing in time (index " + i + ")");
            }
        }
        List<PriceBar> bars = series.subList(start, series.size());

        Holdings h = Execution.allocate(initialUsd, strategy.initialSolWeight(), bars.get(0).close());
        BigDecimal capital = initialUsd.setScale(Execution.USD_SCALE, RoundingMode.DOWN);
        BigDecimal costs = BigDecimal.ZERO;
        int trades = 0;
        List<Performance.Mark> marks = new ArrayList<>(bars.size());
        List<Trade> fills = new ArrayList<>();
        for (int i = 0; i < bars.size(); i++) {
            PriceBar bar = bars.get(i);
            Execution.Fill fill = Execution.fill(h, strategy.decide(i, series.subList(0, start + i + 1), h), bar.close(), fees);
            if (fill.traded()) {
                fills.add(new Trade(i, fill.after().sol().subtract(h.sol()), fill.after().usdc().subtract(h.usdc())));
            }
            h = fill.after();
            costs = costs.add(fill.costUsd());
            trades += fill.traded() ? 1 : 0;
            marks.add(mark(h, bar.close()));
        }
        return new Trace(Performance.measure(strategy.id(), bars, capital, marks, trades, costs, h), marks, fills);
    }

    /** Equity after the trade and the share of it in SOL (0 when the equity is 0). */
    public static Performance.Mark mark(Holdings h, BigDecimal close) {
        BigDecimal equity = Execution.equity(h, close);
        BigDecimal weight = equity.signum() > 0 ? h.sol().multiply(close).divide(equity, Execution.MC) : BigDecimal.ZERO;
        return new Performance.Mark(equity, weight);
    }
}
