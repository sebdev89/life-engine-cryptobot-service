package io.lifeengine.cryptobot.application;

import io.lifeengine.cryptobot.domain.MarketSnapshot;
import reactor.core.publisher.Mono;

/**
 * Where prices come from, chosen with {@code cryptobot.snapshot.provider}. No private API keys at any provider.
 * A provider of market data answers empty when it has no price; it never answers with a made-up one. Callers
 * read it through {@link MarketPrices}, which turns the empty answer and the stale price into an error.
 */
public interface MarketSnapshotProvider {

    String id();

    /** Whether every price of this provider is a demo value. */
    default boolean synthetic() {
        return false;
    }

    Mono<MarketSnapshot> snapshot(String symbol);
}
