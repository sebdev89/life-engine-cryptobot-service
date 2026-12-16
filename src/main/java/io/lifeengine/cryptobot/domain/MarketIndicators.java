package io.lifeengine.cryptobot.domain;

import java.time.Instant;
import java.util.Map;

/**
 * Indicator values with their provenance. Either {@code values} is filled and {@code source}, {@code timeframe} and
 * {@code asOf} (close of the last candle used) say what it was computed from, or it is empty and
 * {@code unavailableReason} says why.
 */
public record MarketIndicators(Map<String, Double> values, String source, String timeframe, Instant asOf, String unavailableReason) {

    public MarketIndicators {
        values = values == null ? Map.of() : Map.copyOf(values);
    }

    public static MarketIndicators unavailable(String reason) {
        return new MarketIndicators(Map.of(), null, null, null, reason);
    }
}
