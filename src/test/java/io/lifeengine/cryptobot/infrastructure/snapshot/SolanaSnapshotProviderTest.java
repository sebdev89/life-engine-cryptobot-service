package io.lifeengine.cryptobot.infrastructure.snapshot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.lifeengine.cryptobot.domain.MarketSnapshot;
import io.lifeengine.cryptobot.infrastructure.solana.SolanaMarketProperties;
import io.lifeengine.cryptobot.infrastructure.solana.SolanaPublicClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

/** Recorded GeckoTerminal, Coinbase Exchange and Jupiter responses; a route that is not served answers 503. */
class SolanaSnapshotProviderTest {

    private static final String POOL = "/api/v2/networks/solana/pools/" + SolanaMarketProperties.DEFAULT_SOL_USDC_POOL;
    private final Map<String, String> routes = new ConcurrentHashMap<>();
    private MockWebServer server;
    private SolanaSnapshotProvider provider;

    @BeforeEach
    void start() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest r) {
                String body = routes.get(r.getRequestUrl().encodedPath());
                return body == null ? new MockResponse().setResponseCode(503)
                        : new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
            }
        });
        server.start();
        String base = "http://localhost:" + server.getPort();
        SolanaMarketProperties props = new SolanaMarketProperties(base, base, Duration.ofSeconds(2), Map.of(), Map.of());
        provider = new SolanaSnapshotProvider(new SolanaPublicClient(WebClient.builder(), props), props,
                new CoinbaseTickerClient(WebClient.builder(), new SnapshotProviderProperties("solana-public", null, base)));
    }

    @AfterEach
    void stop() throws Exception {
        server.close();
    }

    private void pool() throws Exception {
        routes.put(POOL, Files.readString(Path.of("src/test/resources/solana/geckoterminal-pool.json")));
        routes.put(POOL + "/trades", """
                {"data":[{"attributes":{"block_timestamp":"2026-12-16T05:22:59Z"}},
                         {"attributes":{"block_timestamp":"2026-12-16T05:23:08Z"}},
                         {"attributes":{"block_timestamp":"2026-12-16T03:02:25Z"}}]}""");
    }

    private void coinbase(String product, String ticker, String open) {
        routes.put("/products/" + product + "/ticker", ticker);
        routes.put("/products/" + product + "/stats", "{\"open\":\"" + open + "\",\"volume\":\"1\"}");
    }

    @Test
    @DisplayName("SOL/USDC: price of the pool, dated by its newest trade, with each volume in its own unit")
    void pricesThePoolWithItsOwnTime() throws Exception {
        pool();
        Instant before = Instant.now();
        MarketSnapshot s = provider.snapshot("SOL/USDC").block();
        assertThat(s.symbol()).isEqualTo("SOLUSDC");
        assertThat(s.source()).isEqualTo(SolanaSnapshotProvider.ID);
        assertThat(s.price()).isCloseTo(103.2045, within(1e-4));
        assertThat(s.sourceTime()).isEqualTo("2026-12-16T05:23:08Z").isEqualTo(s.observedAt());
        assertThat(s.readAt()).isAfterOrEqualTo(before);
        assertThat(s.volumeQuote24h()).isCloseTo(46_369_586.819, within(1e-3));
        assertThat(s.quoteCurrency()).isEqualTo("USD");
        // 46.37 million dollars are 449,298 SOL at 103.20, not 46 million SOL
        assertThat(s.volumeBase24h()).isCloseTo(449_298, within(1d));
        assertThat(s.synthetic()).isFalse();
    }

    @Test
    @DisplayName("a trades page of 300 trades (~270 KB) still gives the time")
    void readsAFullTradesPage() throws Exception {
        pool();
        String filler = "{\"attributes\":{\"block_timestamp\":\"2026-12-16T05:00:00Z\",\"x\":\"" + "y".repeat(900) + "\"}},";
        routes.put(POOL + "/trades", "{\"data\":[" + filler.repeat(330) + "{\"attributes\":{\"block_timestamp\":\"2026-12-16T05:23:08Z\"}}]}");
        assertThat(provider.snapshot("SOLUSDC").block().sourceTime()).isEqualTo("2026-12-16T05:23:08Z");
    }

    @Test
    @DisplayName("without the trades there is a price but no source time; it is not replaced by the read time")
    void missingTradesLeaveTheTimeUnknown() throws Exception {
        pool();
        routes.remove(POOL + "/trades");
        MarketSnapshot s = provider.snapshot("SOLUSDC").block();
        assertThat(s.sourceTime()).isNull();
        assertThat(s.observedAt()).isEqualTo(s.readAt());
    }

    @Test
    @DisplayName("BTC and ETH come from Coinbase's last trade: price, time, base volume and 24 h change")
    void btcAndEthAreRealPrices() {
        coinbase("BTC-USD", "{\"volume\":\"19902.95012164\",\"price\":\"45014.35\",\"time\":\"2026-12-16T05:22:35.087451951Z\"}", "44407.22");
        coinbase("ETH-USD", "{\"volume\":\"145960.83\",\"price\":\"1409.14\",\"time\":\"2026-12-16T05:22:36Z\"}", "1373.84");
        MarketSnapshot btc = provider.snapshot("BTCUSDT").block();
        assertThat(btc.source()).isEqualTo("coinbase:BTC-USD");
        assertThat(btc.quoteCurrency()).isEqualTo("USD");
        assertThat(btc.price()).isEqualTo(45014.35);
        assertThat(btc.priceChangePct24h()).isCloseTo(1.3672, within(1e-4));
        assertThat(btc.volumeBase24h()).isEqualTo(19902.95012164);
        assertThat(btc.sourceTime()).isEqualTo("2026-12-16T05:22:35.087451951Z");
        assertThat(provider.snapshot("ETHUSDC").block().price()).isEqualTo(1409.14);
    }

    @Test
    @DisplayName("the pool fails or omits the 24 h change: SOL comes from Coinbase, then from Jupiter without volume or time")
    void fallsBackOnlyToOtherRealSources() throws Exception {
        pool();
        routes.put(POOL, routes.get(POOL).replace("\"h24\":\"1.982\"", "\"h24\":null"));
        coinbase("SOL-USD", "{\"volume\":\"900000\",\"price\":\"55.91\",\"time\":\"2026-12-16T05:22:35Z\"}", "55");
        assertThat(provider.snapshot("SOLUSDC").block().source()).isEqualTo("coinbase:SOL-USD");
        routes.clear();
        routes.put("/price/v3", Files.readString(Path.of("src/test/resources/solana/jupiter-price-v3.json")));
        MarketSnapshot s = provider.snapshot("SOLUSDC").block();
        assertThat(s.source()).isEqualTo(SolanaSnapshotProvider.ID_JUPITER_ONLY);
        assertThat(s.volumeBase24h()).isNull();
        assertThat(s.sourceTime()).isNull();
    }

    @Test
    @DisplayName("no source answers, the answer makes no sense or the pair is unknown: empty, never a demo price")
    void neverMakesAPriceUp() {
        assertThat(provider.snapshot("BTCUSDT").blockOptional()).isEmpty();
        assertThat(provider.snapshot("SOLUSDC").blockOptional()).isEmpty();
        assertThat(provider.snapshot("FOOBAR").blockOptional()).isEmpty();
        coinbase("BTC-USD", "{\"volume\":\"1\",\"price\":\"0\",\"time\":\"2026-12-16T05:22:35Z\"}", "44407.22");
        assertThat(provider.snapshot("BTCUSDT").blockOptional()).isEmpty();
        coinbase("BTC-USD", "{\"volume\":\"1\",\"price\":\"45000\"}", "44407.22");
        assertThat(provider.snapshot("BTCUSDT").blockOptional()).as("a ticker without a time").isEmpty();
    }

    @Test
    void aRawPoolAddressIsAcceptedAsSymbol() throws Exception {
        pool();
        assertThat(provider.snapshot(SolanaMarketProperties.DEFAULT_SOL_USDC_POOL).block().source()).isEqualTo(SolanaSnapshotProvider.ID);
    }
}
