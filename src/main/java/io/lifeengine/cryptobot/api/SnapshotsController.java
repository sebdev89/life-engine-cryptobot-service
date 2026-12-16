package io.lifeengine.cryptobot.api;

import io.lifeengine.cryptobot.application.MarketPrices;
import io.lifeengine.cryptobot.domain.MarketSnapshot;
import java.util.Locale;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Read-only endpoint that the runtime tools ({@code getCryptoPrice}, {@code getCryptoTicker24h}) call to source
 * market data. 503 {@code PRICE_UNAVAILABLE} or {@code PRICE_STALE} when there is no usable price.
 */
@RestController
@RequestMapping("/api/cryptobot/snapshots")
public class SnapshotsController {

    private final MarketPrices prices;

    public SnapshotsController(MarketPrices prices) {
        this.prices = prices;
    }

    @GetMapping(path = "/{symbol}", produces = "application/json")
    public Mono<MarketSnapshot> snapshot(@PathVariable("symbol") String symbol) {
        return prices.require(symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT));
    }
}
