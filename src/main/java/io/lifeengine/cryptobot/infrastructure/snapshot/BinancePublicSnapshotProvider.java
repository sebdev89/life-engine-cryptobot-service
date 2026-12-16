package io.lifeengine.cryptobot.infrastructure.snapshot;

import io.lifeengine.cryptobot.application.MarketSnapshotProvider;
import io.lifeengine.cryptobot.domain.MarketSnapshot;
import io.lifeengine.cryptobot.infrastructure.binance.BinancePublicClient;
import java.time.Clock;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Phase-1 Binance-backed provider. Activated by setting
 * {@code cryptobot.snapshot.provider=binance-public}. Empty on any Binance
 * failure: a real provider never answers with a demo price.
 */
@Component
@ConditionalOnProperty(name = "cryptobot.snapshot.provider", havingValue = "binance-public")
public class BinancePublicSnapshotProvider implements MarketSnapshotProvider {

    public static final String ID = "binance-public";

    private final BinancePublicClient binance;
    private final Clock clock = Clock.systemUTC();

    public BinancePublicSnapshotProvider(BinancePublicClient binance) {
        this.binance = binance;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Mono<MarketSnapshot> snapshot(String symbol) {
        return binance
                .ticker24h(symbol)
                .filter(t -> t.lastPrice().signum() > 0)
                .map(t -> MarketSnapshot.market(
                        symbol,
                        ID,
                        t.lastPrice().doubleValue(),
                        t.change24hPct().doubleValue(),
                        t.baseVolume24h().doubleValue(),
                        t.quoteVolume24h().doubleValue(),
                        quoteOf(symbol),
                        t.closeTime(),
                        Instant.now(clock)));
    }

    private static String quoteOf(String symbol) {
        for (String quote : new String[] {"USDT", "USDC", "BTC", "ETH", "BNB"}) {
            if (symbol.endsWith(quote) && symbol.length() > quote.length()) {
                return quote;
            }
        }
        return null;
    }
}
