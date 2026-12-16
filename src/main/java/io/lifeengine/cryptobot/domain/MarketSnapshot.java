package io.lifeengine.cryptobot.domain;

import java.time.Duration;
import java.time.Instant;

/**
 * One price read (CRYPTO-28).
 *
 * @param volumeBase24h  24 h volume in units of the base asset (SOL for SOLUSDC); {@code null} when the source has none
 * @param observedAt     {@code sourceTime} when the source dates its price, otherwise {@code readAt}
 * @param volumeQuote24h 24 h volume in {@code quoteCurrency}; {@code null} when the source has none
 * @param quoteCurrency  what {@code price} is measured in: a USDT or USDC pair may be priced on the USD market
 * @param sourceTime     when the market traded at that price, as the source says; {@code null} when it does not say
 * @param readAt         when this service asked
 * @param synthetic      a made-up demo value, never market data
 */
public record MarketSnapshot(
        String symbol,
        String source,
        double price,
        double priceChangePct24h,
        Double volumeBase24h,
        Instant observedAt,
        Double volumeQuote24h,
        String quoteCurrency,
        Instant sourceTime,
        Instant readAt,
        boolean synthetic,
        Freshness freshness) {

    /** {@code UNKNOWN}: the source gives no time, or gives one in the future. */
    public enum Freshness { FRESH, STALE, UNKNOWN }

    /** Clocks differ a little; a price dated later than this is not a price that can be trusted to be recent. */
    private static final Duration CLOCK_SKEW = Duration.ofMinutes(1);

    public static MarketSnapshot market(String symbol, String source, double price, double changePct24h,
            Double volumeBase24h, Double volumeQuote24h, String quoteCurrency, Instant sourceTime, Instant readAt) {
        return new MarketSnapshot(symbol, source, price, changePct24h, volumeBase24h, sourceTime == null ? readAt : sourceTime,
                volumeQuote24h, quoteCurrency, sourceTime, readAt, false, Freshness.UNKNOWN);
    }

    public static MarketSnapshot demo(String symbol, String source, double price, double changePct24h, double volumeBase24h, Instant readAt) {
        return new MarketSnapshot(symbol, source, price, changePct24h, volumeBase24h, readAt, null, null, null, readAt, true, Freshness.UNKNOWN);
    }

    /** The same read, with its freshness decided against the oldest price that is still acceptable. */
    public MarketSnapshot rated(Duration maxAge) {
        Freshness f = Freshness.UNKNOWN;
        if (!synthetic && sourceTime != null && !sourceTime.isAfter(readAt.plus(CLOCK_SKEW))) {
            f = sourceTime.isBefore(readAt.minus(maxAge)) ? Freshness.STALE : Freshness.FRESH;
        }
        return new MarketSnapshot(symbol, source, price, priceChangePct24h, volumeBase24h, observedAt, volumeQuote24h, quoteCurrency,
                sourceTime, readAt, synthetic, f);
    }
}
