package io.lifeengine.cryptobot.application.paper.arena;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** (V20, CRYPTO-25): seasons, their decisions and the peso rate. Everything is inserted once and never changed. */
public interface ArenaRepository {

    Mono<Season> season(String id);

    /** Kept as first written: a second call for the same id changes nothing. */
    Mono<Void> saveSeason(Season season);

    /** Every decision of a season, oldest first. */
    Flux<Tick> ticks(String seasonId);

    /** The last decision of each portfolio of a season. */
    Flux<Tick> latest(String seasonId);

    /** An error when that candle was already applied to that portfolio. */
    Mono<Void> append(Tick tick);

    Mono<Fx> latestFx();

    /** The first reading of a day stays. */
    Mono<Void> saveFx(Fx fx);

    record Season(String id, String criteria, BigDecimal capitalArs, BigDecimal arsPerUsd, String fxSource, BigDecimal initialUsd, int feeBps,
            int slippageBps, Instant firstBar, Instant createdAt) {}

    /** One decision and the portfolio after it. {@code seq} counts the candles applied, from 0. */
    record Tick(String seasonId, String strategyRef, String product, Instant barTime, int seq, String params, BigDecimal close,
            BigDecimal signalUsd, boolean traded, BigDecimal costUsd, BigDecimal units, BigDecimal usdc, BigDecimal equityUsd, BigDecimal weight) {

        public String portfolio() {
            return strategyRef + "/" + product;
        }
    }

    record Fx(LocalDate day, BigDecimal arsPerUsd, String source, Instant observedAt) {}
}
