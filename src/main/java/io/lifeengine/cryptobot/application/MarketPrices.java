package io.lifeengine.cryptobot.application;

import io.lifeengine.cryptobot.domain.MarketSnapshot;
import io.lifeengine.cryptobot.domain.MarketSnapshot.Freshness;
import io.lifeengine.cryptobot.domain.PriceUnavailableException;
import io.lifeengine.cryptobot.infrastructure.snapshot.SnapshotProviderProperties;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * The only door to a market price (CRYPTO-28). It fails closed: no price and a stale price are both errors, so
 * nothing downstream — the review, the Runtime tools — can reason over a number that is not the market's.
 *
 * <p>It also decides whether the rows the demo migration (V2) left in the database may be shown: only next to
 * demo prices. The Runtime drops the provenance of what it reads, so a label would not be enough there.
 */
@Service
public class MarketPrices {

    private static final Logger log = LoggerFactory.getLogger(MarketPrices.class);
    /** Every id of {@code V2__cryptobot_seed_demo.sql} starts with f1eee000-0001-7001. */
    private static final long DEMO_ROW = 0xf1eee00000017001L;

    private final MarketSnapshotProvider provider;
    private final SnapshotProviderProperties properties;

    public MarketPrices(MarketSnapshotProvider provider, SnapshotProviderProperties properties) {
        this.provider = provider;
        this.properties = properties;
    }

    public Mono<MarketSnapshot> require(String symbol) {
        return provider.snapshot(symbol)
                .map(s -> s.rated(properties.maxAge()))
                .switchIfEmpty(Mono.error(() -> new PriceUnavailableException(
                        PriceUnavailableException.UNAVAILABLE, "no market source has a price for " + symbol)))
                .flatMap(s -> s.freshness() == Freshness.STALE
                        ? Mono.error(new PriceUnavailableException(PriceUnavailableException.STALE, "the last price of " + symbol
                                + " from " + s.source() + " is from " + s.sourceTime() + ", older than " + properties.maxAge()))
                        : Mono.just(s))
                .doOnError(PriceUnavailableException.class, e -> log.warn("market_price_refused symbol={} code={} reason={}", symbol, e.code(), e.getMessage()));
    }

    public static boolean isDemoRow(UUID id) {
        return id != null && id.getMostSignificantBits() == DEMO_ROW;
    }

    public boolean mayShow(UUID id) {
        return provider.synthetic() || !isDemoRow(id);
    }
}
