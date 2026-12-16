package io.lifeengine.cryptobot.application;

import static org.assertj.core.api.Assertions.assertThat;

import io.lifeengine.cryptobot.adapters.marketdata.CoinbaseCandleHistory;
import io.lifeengine.cryptobot.domain.MarketIndicators;
import io.lifeengine.cryptobot.domain.MarketSnapshot;
import io.lifeengine.cryptobot.trading.backtest.PriceBar;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

/** CRYPTO-22: indicators come from real closed candles with their provenance, or there is no number at all. */
class MarketIndicatorsServiceTest {

    private static final Instant HOUR = Instant.parse("2026-12-15T20:00:00Z");
    private final CoinbaseCandleHistory history = Mockito.mock(CoinbaseCandleHistory.class);
    private final MarketIndicatorsService service = new MarketIndicatorsService(history, Clock.fixed(HOUR.plusSeconds(120), ZoneOffset.UTC));
    private List<PriceBar> bars;

    @BeforeEach
    void candles() {
        bars = new ArrayList<>();
        for (int i = 200; i >= 1; i--) {
            bars.add(new PriceBar(HOUR.minusSeconds(i * 3600L), BigDecimal.valueOf(300 - i)));
        }
        Mockito.when(history.closes(ArgumentMatchers.eq("SOL-USD"), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenAnswer(inv -> Mono.just(List.copyOf(bars)));
    }

    private MarketIndicators of(String symbol, String source) {
        return service.forSnapshot("deterministic-local".equals(source) ? MarketSnapshot.demo(symbol, source, 100, 1, 1, HOUR)
                : MarketSnapshot.market(symbol, source, 100, 1, 1d, null, "USD", HOUR, HOUR)).block();
    }

    private void assertUnavailable(MarketIndicators ind, String reason) {
        assertThat(ind.values()).isEmpty();
        assertThat(ind.source()).isNull();
        assertThat(ind.unavailableReason()).contains(reason);
    }

    @Test
    @DisplayName("values, market, timeframe and the close of the last candle used")
    void computedWithProvenance() {
        MarketIndicators ind = of("SOLUSDT", "solana-public");
        assertThat(ind.values()).containsOnlyKeys("rsi14", "ema9", "ema21").containsEntry("rsi14", 100.0)
                // on a line of slope 1 the EMA lags (n − 1) / 2 behind the last close, 299
                .containsEntry("ema9", 295.0).containsEntry("ema21", 289.0);
        assertThat(ind.source()).isEqualTo("coinbase:SOL-USD");
        assertThat(ind.timeframe()).isEqualTo("1h");
        assertThat(ind.asOf()).isEqualTo(HOUR);
        assertThat(ind.unavailableReason()).isNull();
    }

    @Test
    @DisplayName("a demo price never gets real-looking indicators, and the network is not touched")
    void demoPrice() {
        assertUnavailable(of("SOLUSDT", "deterministic-local"), "demo value");
        Mockito.verifyNoInteractions(history);
    }

    @Test
    void unknownMarket() {
        assertUnavailable(of("DOGEUSDT", "binance-public"), "no candle source");
        assertUnavailable(of("ETHBTC", "binance-public"), "no candle source");
    }

    @Test
    @DisplayName("the newest candle may be late; an older end is stale, and a hole is a hole")
    void lateStaleAndHoles() {
        bars.remove(199);
        assertThat(of("SOLUSDC", "solana-public").asOf()).isEqualTo(HOUR.minusSeconds(3600));
        bars.remove(198);
        assertUnavailable(of("SOLUSDC", "solana-public"), "not enough recent candles");
        candles();
        bars.remove(100);
        assertUnavailable(of("SOLUSDC", "solana-public"), "missing");
    }

    @Test
    @DisplayName("the source failing does not fail the review")
    void sourceDown() {
        Mockito.when(history.closes(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.error(new IllegalStateException("503")));
        assertUnavailable(of("SOLUSDT", "solana-public"), "did not answer");
    }
}
