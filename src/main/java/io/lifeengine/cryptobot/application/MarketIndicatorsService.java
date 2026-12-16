package io.lifeengine.cryptobot.application;

import io.lifeengine.cryptobot.adapters.marketdata.CoinbaseCandleHistory;
import io.lifeengine.cryptobot.domain.MarketIndicators;
import io.lifeengine.cryptobot.domain.MarketSnapshot;
import io.lifeengine.cryptobot.infrastructure.snapshot.DeterministicLocalSnapshotProvider;
import io.lifeengine.cryptobot.trading.backtest.PriceBar;
import io.lifeengine.cryptobot.trading.indicators.Indicators;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * RSI 14, EMA 9 and EMA 21 of a market review, computed from Coinbase's closed hourly candles (CRYPTO-22; before,
 * they were made up from the 24 h change and the price). The answer always says where the numbers come from, and
 * when they cannot be computed it carries no number and the reason. It never fails a review.
 */
@Service
public class MarketIndicatorsService {

    private static final Logger log = LoggerFactory.getLogger(MarketIndicatorsService.class);
    static final Duration CANDLE = Duration.ofHours(1);
    /** Long enough for Wilder's smoothing to forget its seed. */
    static final int CANDLES = 200;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    /** Priced in USD: a USDT or USDC pair is measured on the USD market, and {@code source} says so. */
    private static final Map<String, String> PRODUCTS = Map.of("BTC", "BTC-USD", "ETH", "ETH-USD", "SOL", "SOL-USD");

    private final CoinbaseCandleHistory history;
    private final Clock clock;

    @Autowired
    public MarketIndicatorsService(CoinbaseCandleHistory history) {
        this(history, Clock.systemUTC());
    }

    MarketIndicatorsService(CoinbaseCandleHistory history, Clock clock) {
        this.history = history;
        this.clock = clock;
    }

    public Mono<MarketIndicators> forSnapshot(MarketSnapshot snapshot) {
        if (DeterministicLocalSnapshotProvider.ID.equals(snapshot.source())) {
            return Mono.just(MarketIndicators.unavailable("the price is a local demo value, not market data"));
        }
        Optional<String> product = product(snapshot.symbol());
        if (product.isEmpty()) {
            return Mono.just(MarketIndicators.unavailable("no candle source for " + snapshot.symbol()));
        }
        long g = CANDLE.toSeconds();
        Instant to = Instant.ofEpochSecond(clock.instant().getEpochSecond() / g * g);
        return history.closes(product.get(), CANDLE, to.minusSeconds(g * CANDLES), to)
                .timeout(TIMEOUT)
                .map(bars -> compute(product.get(), bars, to))
                .onErrorResume(ex -> {
                    log.warn("market_indicators_failed product={} error={}", product.get(), ex.toString());
                    return Mono.just(MarketIndicators.unavailable("candle source did not answer"));
                });
    }

    private static MarketIndicators compute(String product, List<PriceBar> bars, Instant to) {
        long g = CANDLE.toSeconds();
        // the candle that just closed may not be published yet; one candle of delay is fine, more is stale
        if (bars.size() < CANDLES - 1 || bars.get(bars.size() - 1).time().isBefore(to.minusSeconds(2 * g))) {
            return MarketIndicators.unavailable("not enough recent candles");
        }
        for (int i = 1; i < bars.size(); i++) {
            if (!bars.get(i).time().equals(bars.get(i - 1).time().plusSeconds(g))) {
                return MarketIndicators.unavailable("candles are missing in the window");
            }
        }
        List<Double> closes = bars.stream().map(b -> b.close().doubleValue()).toList();
        Map<String, Double> values = new LinkedHashMap<>();
        values.put("rsi14", round(Indicators.rsi(closes, 14), 2));
        values.put("ema9", round(Indicators.ema(closes, 9), 4));
        values.put("ema21", round(Indicators.ema(closes, 21), 4));
        return new MarketIndicators(values, "coinbase:" + product, "1h", bars.get(bars.size() - 1).time().plusSeconds(g), null);
    }

    static Optional<String> product(String symbol) {
        for (String quote : List.of("USDT", "USDC", "USD")) {
            if (symbol.endsWith(quote)) {
                return Optional.ofNullable(PRODUCTS.get(symbol.substring(0, symbol.length() - quote.length())));
            }
        }
        return Optional.empty();
    }

    private static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }
}
