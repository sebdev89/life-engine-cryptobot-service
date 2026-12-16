package io.lifeengine.cryptobot.infrastructure.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import io.lifeengine.cryptobot.domain.MarketSnapshot;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * Last trade of a Coinbase Exchange product, keyless: {@code /ticker} gives the price, the time of that trade and
 * the 24 h volume in the base asset; {@code /stats} gives the opening price of the 24 h. Empty if either fails.
 */
@Component
public class CoinbaseTickerClient {

    private static final Logger log = LoggerFactory.getLogger(CoinbaseTickerClient.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final WebClient webClient;

    public CoinbaseTickerClient(WebClient.Builder builder, SnapshotProviderProperties properties) {
        this.webClient = builder.clone().baseUrl(properties.coinbaseBaseUrl()).defaultHeader("Accept", "application/json").build();
    }

    /** {@code product} is quoted in USD, e.g. {@code BTC-USD}. */
    public Mono<MarketSnapshot> snapshot(String symbol, String product) {
        return Mono.zip(get("/products/{product}/ticker", product), get("/products/{product}/stats", product))
                .map(t -> map(symbol, product, t.getT1(), t.getT2()))
                .onErrorResume(e -> {
                    log.warn("coinbase_ticker_failed product={} error={}", product, e.toString());
                    return Mono.empty();
                });
    }

    private Mono<JsonNode> get(String path, String product) {
        return webClient.get().uri(path, product).retrieve().bodyToMono(JsonNode.class).timeout(TIMEOUT);
    }

    private static MarketSnapshot map(String symbol, String product, JsonNode ticker, JsonNode stats) {
        BigDecimal price = positive(ticker, "price");
        BigDecimal open = positive(stats, "open");
        double change = price.subtract(open).divide(open, MathContext.DECIMAL64).doubleValue() * 100;
        return MarketSnapshot.market(symbol, "coinbase:" + product, price.doubleValue(), change,
                positive(ticker, "volume").doubleValue(), null, "USD", Instant.parse(ticker.path("time").asText()), Instant.now());
    }

    private static BigDecimal positive(JsonNode n, String field) {
        BigDecimal v = new BigDecimal(n.path(field).asText());
        if (v.signum() <= 0) {
            throw new IllegalStateException(field + " is not positive");
        }
        return v;
    }
}
