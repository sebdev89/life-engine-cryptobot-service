package io.lifeengine.cryptobot.api;

import io.lifeengine.cryptobot.application.MarketObservationsService;
import io.lifeengine.cryptobot.application.MarketPrices;
import io.lifeengine.cryptobot.application.MarketSnapshotProvider;
import io.lifeengine.cryptobot.domain.MarketObservation;
import io.lifeengine.cryptobot.domain.MarketSnapshot;
import io.lifeengine.cryptobot.infrastructure.snapshot.DeterministicLocalSnapshotProvider;
import io.lifeengine.cryptobot.infrastructure.snapshot.SnapshotProviderProperties;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** What the Runtime tools read over HTTP: no stale price, no made-up price, no demo row beside a real one. */
class MarketDataHonestyTest {

    private static final UUID DEMO = UUID.fromString("f1eee000-0001-7001-8005-000000000001");
    private static final UUID REAL = UUID.fromString("0a1b2c3d-0001-7001-8005-000000000001");

    private static WebTestClient web(MarketSnapshotProvider provider) {
        MarketPrices prices = new MarketPrices(provider, new SnapshotProviderProperties("x", null, null));
        MarketObservationsService service = Mockito.mock(MarketObservationsService.class);
        Mockito.when(service.findRecentBySymbol("BTCUSDT", null)).thenReturn(Flux.just(observation(DEMO, 67_800), observation(REAL, 45_000)));
        return WebTestClient.bindToController(new SnapshotsController(prices), new MarketObservationsController(service, prices))
                .controllerAdvice(new MarketPriceExceptionHandler()).build();
    }

    private static MarketObservation observation(UUID id, int price) {
        return new MarketObservation(id, "BTCUSDT", "BINANCE", Instant.EPOCH, "1h", BigDecimal.valueOf(price), null, null, null, null, null, Instant.EPOCH);
    }

    private static MarketSnapshotProvider market(Mono<MarketSnapshot> answer) {
        MarketSnapshotProvider p = Mockito.mock(MarketSnapshotProvider.class);
        Mockito.when(p.snapshot("BTCUSDT")).thenReturn(answer);
        return p;
    }

    private static Mono<MarketSnapshot> tradedAgo(long seconds) {
        Instant now = Instant.now();
        return Mono.just(MarketSnapshot.market("BTCUSDT", "coinbase:BTC-USD", 45_000, 1, 2d, null, "USD", now.minusSeconds(seconds), now));
    }

    @Test
    @DisplayName("the fields the Runtime reads keep their names; the new ones say time, unit, freshness and origin")
    void keepsTheContract() {
        web(market(tradedAgo(10))).get().uri("/api/cryptobot/snapshots/btcusdt").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.symbol").isEqualTo("BTCUSDT").jsonPath("$.price").isEqualTo(45_000).jsonPath("$.priceChangePct24h").isEqualTo(1)
                .jsonPath("$.volumeBase24h").isEqualTo(2).jsonPath("$.observedAt").exists().jsonPath("$.source").isEqualTo("coinbase:BTC-USD")
                .jsonPath("$.sourceTime").exists().jsonPath("$.readAt").exists().jsonPath("$.quoteCurrency").isEqualTo("USD")
                .jsonPath("$.freshness").isEqualTo("FRESH").jsonPath("$.synthetic").isEqualTo(false);
    }

    @Test
    void aStaleOrMissingPriceIs503WithItsReason() {
        web(market(tradedAgo(900))).get().uri("/api/cryptobot/snapshots/BTCUSDT").exchange().expectStatus().isEqualTo(503).expectBody()
                .jsonPath("$.code").isEqualTo("PRICE_STALE").jsonPath("$.price").doesNotExist();
        web(market(Mono.empty())).get().uri("/api/cryptobot/snapshots/BTCUSDT").exchange().expectStatus().isEqualTo(503).expectBody()
                .jsonPath("$.code").isEqualTo("PRICE_UNAVAILABLE");
    }

    @Test
    @DisplayName("the demo observation is left out beside market prices, and labelled beside demo prices")
    void demoRowsNeverSitBesideRealPrices() {
        web(market(tradedAgo(10))).get().uri("/api/cryptobot/observations?symbol=BTCUSDT").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].id").isEqualTo(REAL.toString()).jsonPath("$[0].synthetic").isEqualTo(false);
        web(new DeterministicLocalSnapshotProvider()).get().uri("/api/cryptobot/observations?symbol=BTCUSDT").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(2).jsonPath("$[0].synthetic").isEqualTo(true);
    }
}
