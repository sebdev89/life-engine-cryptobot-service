package io.lifeengine.cryptobot.trading.backtest;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * A rule that reads the last {@link #WINDOW} closes and says what share of the portfolio should be in SOL. It starts
 * in USDC, and trades only to get in, to get out, or when a partial weight drifted more than 5 points. The answer
 * depends on that window alone, so a backtest and a live run that see the same candles decide the same.
 */
record SignalStrategy(String id, String params, Signal signal) implements BacktestStrategy {

    /** Daily closes a rule may read: a 200-day average, and an EMA 50 that has forgotten its seed. */
    static final int WINDOW = 250;
    private static final double DRIFT = 0.05;

    /** Target SOL weight in [0, 1] from closes, oldest first; 0 when there are not enough. */
    @FunctionalInterface
    interface Signal {
        double weight(List<Double> closes);
    }

    @Override
    public BigDecimal initialSolWeight() {
        return BigDecimal.ZERO;
    }

    @Override
    public BigDecimal decide(int index, PriceBar bar, Holdings holdings) {
        throw new UnsupportedOperationException(id + " needs the closes before this bar");
    }

    @Override
    public BigDecimal decide(int index, List<PriceBar> history, Holdings h) {
        double target = target(history);
        BigDecimal close = history.get(history.size() - 1).close();
        BigDecimal solUsd = h.sol().multiply(close);
        if (target <= 0) {
            return solUsd.negate();
        }
        if (target >= 1) {
            return h.usdc();
        }
        BigDecimal equity = h.equityUsd(close);
        if (equity.signum() <= 0 || Math.abs(solUsd.doubleValue() / equity.doubleValue() - target) <= DRIFT) {
            return BigDecimal.ZERO;
        }
        return equity.multiply(BigDecimal.valueOf(target)).subtract(solUsd).setScale(6, RoundingMode.DOWN);
    }

    double target(List<PriceBar> history) {
        return signal.weight(history.subList(Math.max(0, history.size() - WINDOW), history.size()).stream()
                .map(b -> b.close().doubleValue()).toList());
    }
}
