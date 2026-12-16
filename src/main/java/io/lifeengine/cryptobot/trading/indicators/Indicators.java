package io.lifeengine.cryptobot.trading.indicators;

import java.util.List;

/**
 * RSI and EMA over closed prices, oldest first (CRYPTO-22). Pure functions: they refuse a series that is too short
 * instead of returning a guess.
 */
public final class Indicators {

    private Indicators() {}

    /** Wilder's RSI: the first average is simple over {@code period} changes, then smoothed. 50 when nothing moved. */
    public static double rsi(List<Double> closes, int period) {
        require(closes, period, period + 1);
        double gain = 0;
        double loss = 0;
        for (int i = 1; i <= period; i++) {
            double d = closes.get(i) - closes.get(i - 1);
            gain += Math.max(d, 0) / period;
            loss += Math.max(-d, 0) / period;
        }
        for (int i = period + 1; i < closes.size(); i++) {
            double d = closes.get(i) - closes.get(i - 1);
            gain = (gain * (period - 1) + Math.max(d, 0)) / period;
            loss = (loss * (period - 1) + Math.max(-d, 0)) / period;
        }
        return gain + loss == 0 ? 50 : 100 * gain / (gain + loss);
    }

    /** Exponential moving average seeded with the simple average of the first {@code period} closes. */
    public static double ema(List<Double> closes, int period) {
        require(closes, period, period);
        double ema = closes.subList(0, period).stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        double k = 2.0 / (period + 1);
        for (int i = period; i < closes.size(); i++) {
            ema += k * (closes.get(i) - ema);
        }
        return ema;
    }

    private static void require(List<Double> closes, int period, int min) {
        if (period < 1 || closes.size() < min) {
            throw new IllegalArgumentException("need at least " + min + " closes for period " + period + ", got " + closes.size());
        }
    }
}
