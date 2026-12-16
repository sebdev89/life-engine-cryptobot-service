package io.lifeengine.cryptobot.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lifeengine.cryptobot.domain.MarketSnapshot;
import io.lifeengine.cryptobot.domain.MarketSnapshot.Freshness;
import io.lifeengine.cryptobot.domain.PriceUnavailableException;
import io.lifeengine.cryptobot.infrastructure.snapshot.DeterministicLocalSnapshotProvider;
import io.lifeengine.cryptobot.infrastructure.snapshot.SnapshotProviderProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class MarketPricesTest {

    private static final Instant NOW = Instant.parse("2026-12-16T05:30:00Z");
    private static final SnapshotProviderProperties PROPS = new SnapshotProviderProperties("x", null, null);

    private static MarketPrices reading(Mono<MarketSnapshot> answer) {
        return new MarketPrices(new MarketSnapshotProvider() {
            @Override
            public String id() {
                return "x";
            }

            @Override
            public Mono<MarketSnapshot> snapshot(String symbol) {
                return answer;
            }
        }, PROPS);
    }

    private static MarketPrices dated(Instant sourceTime) {
        return reading(Mono.just(MarketSnapshot.market("BTCUSDT", "coinbase:BTC-USD", 45_000, 1, 1d, null, "USD", sourceTime, NOW)));
    }

    private static void assertRefused(MarketPrices prices, String code) {
        assertThatThrownBy(() -> prices.require("BTCUSDT").block())
                .isInstanceOfSatisfying(PriceUnavailableException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    @Test
    @DisplayName("five minutes old is accepted, one second more is refused")
    void refusesAStalePrice() {
        assertThat(dated(NOW.minusSeconds(300)).require("BTCUSDT").block().freshness()).isEqualTo(Freshness.FRESH);
        assertRefused(dated(NOW.minusSeconds(301)), PriceUnavailableException.STALE);
    }

    @Test
    @DisplayName("without a source time, or with one in the future, the freshness is unknown, not fresh")
    void doesNotClaimFreshnessItCannotCheck() {
        assertThat(dated(null).require("BTCUSDT").block().freshness()).isEqualTo(Freshness.UNKNOWN);
        assertThat(dated(NOW.plusSeconds(61)).require("BTCUSDT").block().freshness()).isEqualTo(Freshness.UNKNOWN);
    }

    @Test
    void refusesWhenNoSourceAnswers() {
        assertRefused(reading(Mono.empty()), PriceUnavailableException.UNAVAILABLE);
    }

    @Test
    @DisplayName("a demo price says so and is never fresh")
    void labelsDemoPrices() {
        MarketSnapshot s = new MarketPrices(new DeterministicLocalSnapshotProvider(), PROPS).require("BTCUSDT").block();
        assertThat(s.synthetic()).isTrue();
        assertThat(s.sourceTime()).isNull();
        assertThat(s.freshness()).isEqualTo(Freshness.UNKNOWN);
    }

    @Test
    @DisplayName("every row of the demo migration is hidden next to market prices and shown next to demo ones")
    void keepsDemoRowsAwayFromMarketPrices() throws Exception {
        MarketPrices market = dated(NOW);
        MarketPrices demo = new MarketPrices(new DeterministicLocalSnapshotProvider(), PROPS);
        String sql = Files.readString(Path.of("src/main/resources/db/migration/V2__cryptobot_seed_demo.sql"));
        Matcher ids = Pattern.compile("\\('([0-9a-f-]{36})'::uuid").matcher(sql);
        int rows = 0;
        while (ids.find()) {
            UUID id = UUID.fromString(ids.group(1));
            assertThat(market.mayShow(id)).as("%s", id).isFalse();
            assertThat(demo.mayShow(id)).isTrue();
            rows++;
        }
        assertThat(rows).isEqualTo(12);
        assertThat(market.mayShow(UUID.randomUUID())).isTrue();
    }

    @Test
    void theLimitMustBePositive() {
        assertThatThrownBy(() -> new SnapshotProviderProperties("x", Duration.ZERO, null)).isInstanceOf(IllegalArgumentException.class);
    }
}
