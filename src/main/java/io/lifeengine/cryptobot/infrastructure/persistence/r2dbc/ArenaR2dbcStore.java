package io.lifeengine.cryptobot.infrastructure.persistence.r2dbc;

import io.lifeengine.cryptobot.application.paper.arena.ArenaRepository;
import io.r2dbc.spi.Row;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** (V20, CRYPTO-25): {@code arena_season}, {@code arena_tick} and {@code arena_fx}. */
@Profile("!test")
@Component
public class ArenaR2dbcStore implements ArenaRepository {

    private static final String TICK = "season_id, strategy_ref, product, bar_time, seq, params, close, signal_usd, traded, cost_usd, units, usdc,"
            + " equity_usd, weight";

    private final DatabaseClient db;

    public ArenaR2dbcStore(DatabaseClient db) {
        this.db = db;
    }

    @Override
    public Mono<Season> season(String id) {
        return db.sql("SELECT * FROM arena_season WHERE id = :id").bind("id", id)
                .map((r, m) -> new Season(r.get("id", String.class), r.get("criteria", String.class), r.get("capital_ars", BigDecimal.class),
                        r.get("ars_per_usd", BigDecimal.class), r.get("fx_source", String.class), r.get("initial_usd", BigDecimal.class),
                        r.get("fee_bps", Integer.class), r.get("slippage_bps", Integer.class), r.get("first_bar", Instant.class),
                        r.get("created_at", Instant.class)))
                .one();
    }

    @Override
    public Mono<Void> saveSeason(Season s) {
        return db.sql("INSERT INTO arena_season (id, criteria, capital_ars, ars_per_usd, fx_source, initial_usd, fee_bps, slippage_bps, first_bar,"
                        + " created_at) VALUES (:id, :criteria, :capital, :rate, :source, :usd, :fee, :slip, :first, :at) ON CONFLICT DO NOTHING")
                .bind("id", s.id()).bind("criteria", s.criteria()).bind("capital", s.capitalArs()).bind("rate", s.arsPerUsd())
                .bind("source", s.fxSource()).bind("usd", s.initialUsd()).bind("fee", s.feeBps()).bind("slip", s.slippageBps())
                .bind("first", s.firstBar()).bind("at", s.createdAt()).then();
    }

    @Override
    public Flux<Tick> ticks(String seasonId) {
        return db.sql("SELECT " + TICK + " FROM arena_tick WHERE season_id = :id ORDER BY strategy_ref, product, bar_time").bind("id", seasonId)
                .map((r, m) -> tick(r)).all();
    }

    @Override
    public Flux<Tick> latest(String seasonId) {
        return db.sql("SELECT DISTINCT ON (strategy_ref, product) " + TICK
                        + " FROM arena_tick WHERE season_id = :id ORDER BY strategy_ref, product, bar_time DESC")
                .bind("id", seasonId).map((r, m) -> tick(r)).all();
    }

    @Override
    public Mono<Void> append(Tick t) {
        return db.sql("INSERT INTO arena_tick (" + TICK + ") VALUES (:season, :strategy, :product, :bar, :seq, :params, :close, :signal, :traded,"
                        + " :cost, :units, :usdc, :equity, :weight)")
                .bind("season", t.seasonId()).bind("strategy", t.strategyRef()).bind("product", t.product()).bind("bar", t.barTime())
                .bind("seq", t.seq()).bind("params", t.params()).bind("close", t.close()).bind("signal", t.signalUsd()).bind("traded", t.traded())
                .bind("cost", t.costUsd()).bind("units", t.units()).bind("usdc", t.usdc()).bind("equity", t.equityUsd()).bind("weight", t.weight())
                .then();
    }

    @Override
    public Mono<Fx> latestFx() {
        return db.sql("SELECT day, ars_per_usd, source, observed_at FROM arena_fx ORDER BY day DESC LIMIT 1")
                .map((r, m) -> new Fx(r.get("day", LocalDate.class), r.get("ars_per_usd", BigDecimal.class), r.get("source", String.class),
                        r.get("observed_at", Instant.class)))
                .one();
    }

    @Override
    public Mono<Void> saveFx(Fx f) {
        return db.sql("INSERT INTO arena_fx (day, ars_per_usd, source, observed_at) VALUES (:day, :rate, :source, :at) ON CONFLICT DO NOTHING")
                .bind("day", f.day()).bind("rate", f.arsPerUsd()).bind("source", f.source()).bind("at", f.observedAt()).then();
    }

    private static Tick tick(Row r) {
        return new Tick(r.get("season_id", String.class), r.get("strategy_ref", String.class), r.get("product", String.class),
                r.get("bar_time", Instant.class), r.get("seq", Integer.class), r.get("params", String.class), r.get("close", BigDecimal.class),
                r.get("signal_usd", BigDecimal.class), Boolean.TRUE.equals(r.get("traded", Boolean.class)), r.get("cost_usd", BigDecimal.class),
                r.get("units", BigDecimal.class), r.get("usdc", BigDecimal.class), r.get("equity_usd", BigDecimal.class),
                r.get("weight", BigDecimal.class));
    }
}
