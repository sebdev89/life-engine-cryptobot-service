package io.lifeengine.cryptobot.infrastructure.snapshot;

import io.lifeengine.cryptobot.solana.rpc.Base58;
import io.lifeengine.cryptobot.application.MarketIndicatorsService;
import io.lifeengine.cryptobot.application.MarketSnapshotProvider;
import io.lifeengine.cryptobot.domain.MarketSnapshot;
import io.lifeengine.cryptobot.infrastructure.solana.SolanaMarketProperties;
import io.lifeengine.cryptobot.infrastructure.solana.SolanaPublicClient;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Solana-backed {@link MarketSnapshotProvider}. Activated with
 * {@code cryptobot.snapshot.provider=solana-public}. Same contract as the Binance provider, so
 * the market-review pipeline ({@code crypto.market-review.v1}) runs on SOL/USDC unchanged.
 *
 * <p>Resolution order for a symbol: configured pool, or a raw pool address passed as the symbol (GeckoTerminal)
 * → Coinbase's last trade for BTC, ETH and SOL → Jupiter spot price of the base mint (no volume, no time) → empty.
 * The snapshot's {@code source} says which one answered; a demo price never does (CRYPTO-28).
 */
@Component
@ConditionalOnProperty(name = "cryptobot.snapshot.provider", havingValue = "solana-public")
public class SolanaSnapshotProvider implements MarketSnapshotProvider {

    public static final String ID = "solana-public";
    public static final String ID_JUPITER_ONLY = "solana-public:jupiter";

    private final SolanaPublicClient client;
    private final SolanaMarketProperties properties;
    private final CoinbaseTickerClient coinbase;
    private final Clock clock = Clock.systemUTC();

    public SolanaSnapshotProvider(SolanaPublicClient client, SolanaMarketProperties properties, CoinbaseTickerClient coinbase) {
        this.client = client;
        this.properties = properties;
        this.coinbase = coinbase;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Mono<MarketSnapshot> snapshot(String symbol) {
        String normalized = SolanaMarketProperties.normalizeSymbol(symbol);
        Optional<String> pool = properties.poolFor(normalized)
                .or(() -> Base58.isPublicKey(symbol == null ? "" : symbol.trim()) ? Optional.of(symbol.trim()) : Optional.empty());
        Mono<MarketSnapshot> fromPool = Mono.justOrEmpty(pool).flatMap(p -> poolSnapshot(normalized, p));
        Mono<MarketSnapshot> fromCoinbase = Mono.justOrEmpty(MarketIndicatorsService.product(normalized))
                .flatMap(product -> coinbase.snapshot(normalized, product));
        Mono<MarketSnapshot> fromJupiter = Mono.justOrEmpty(properties.baseMintFor(normalized))
                .flatMap(client::jupiterPrice)
                .filter(t -> t.priceUsd().signum() > 0)
                .map(t -> MarketSnapshot.market(normalized, ID_JUPITER_ONLY, t.priceUsd().doubleValue(), t.change24hPct().doubleValue(),
                        null, null, "USD", null, Instant.now(clock)));
        return fromPool.switchIfEmpty(fromCoinbase).switchIfEmpty(fromJupiter);
    }

    /** GeckoTerminal reports the volume in USD; the base volume is that amount at the current price. */
    private Mono<MarketSnapshot> poolSnapshot(String symbol, String pool) {
        return client.poolStats(pool)
                .filter(s -> s.priceUsd().signum() > 0)
                .flatMap(s -> client.lastTradeAt(pool).map(Optional::of).defaultIfEmpty(Optional.empty())
                        .map(at -> MarketSnapshot.market(symbol, ID, s.priceUsd().doubleValue(), s.change24hPct().doubleValue(),
                                s.volume24hUsd().doubleValue() / s.priceUsd().doubleValue(), s.volume24hUsd().doubleValue(), "USD",
                                at.orElse(null), Instant.now(clock))));
    }
}
