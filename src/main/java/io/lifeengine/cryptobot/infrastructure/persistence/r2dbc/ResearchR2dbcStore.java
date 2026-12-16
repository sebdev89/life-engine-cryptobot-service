package io.lifeengine.cryptobot.infrastructure.persistence.r2dbc;

import io.lifeengine.cryptobot.application.research.ResearchRepository;
import io.lifeengine.cryptobot.trading.research.Dataset;
import io.r2dbc.spi.Readable;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** (V19, CRYPTO-24): the append-only {@code research_*} tables. */
@Profile("!test")
@Component
public class ResearchR2dbcStore implements ResearchRepository {

    private static final String STUDY = "SELECT id, experiment_ids, criteria, trials, hypotheses, verdicts, created_at, requested_by FROM research_study";

    private final DatabaseClient db;

    public ResearchR2dbcStore(DatabaseClient db) {
        this.db = db;
    }

    @Override
    public Mono<Void> saveStrategy(StrategyRow r) {
        return db.sql("INSERT INTO research_strategy (ref, params, hypothesis, variants) VALUES (:ref, :params, :hypothesis, :variants)"
                        + " ON CONFLICT (ref) DO NOTHING")
                .bind("ref", r.ref()).bind("params", r.params()).bind("hypothesis", r.hypothesis()).bind("variants", r.variants())
                .fetch().rowsUpdated()
                .then(db.sql("SELECT params, variants FROM research_strategy WHERE ref = :ref").bind("ref", r.ref())
                        .map(row -> row.get("params", String.class) + "|" + row.get("variants", Integer.class)).one())
                .flatMap(stored -> stored.equals(r.params() + "|" + r.variants()) ? Mono.empty()
                        : Mono.error(new IllegalStateException("strategy version " + r.ref() + " is stored with other parameters")));
    }

    @Override
    public Mono<Void> saveDataset(Dataset d) {
        return db.sql("INSERT INTO research_dataset (hash, source, product, granularity_seconds, first_bar, last_bar, bars, closes)"
                        + " VALUES (:hash, :source, :product, :granularity, :first, :last, :bars, :closes) ON CONFLICT (hash) DO NOTHING")
                .bind("hash", d.hash()).bind("source", d.source()).bind("product", d.product())
                .bind("granularity", (int) d.granularity().toSeconds()).bind("first", d.from()).bind("last", d.to())
                .bind("bars", d.bars().size()).bind("closes", d.csv())
                .fetch().rowsUpdated().then();
    }

    @Override
    public Mono<Dataset> dataset(String hash) {
        return db.sql("SELECT source, product, granularity_seconds, closes FROM research_dataset WHERE hash = :hash").bind("hash", hash)
                .map(r -> Dataset.parse(r.get("source", String.class), r.get("product", String.class),
                        Duration.ofSeconds(r.get("granularity_seconds", Integer.class)), r.get("closes", String.class)))
                .one();
    }

    @Override
    public Mono<Void> saveExperiment(ExperimentRow r) {
        return db.sql("INSERT INTO research_experiment (id, dataset_hash, strategy_ref, traded_from, fee_bps, slippage_bps, engine, seed, result,"
                        + " result_hash) VALUES (:id, :dataset, :ref, :from, :fee, :slip, :engine, :seed, :result, :hash) ON CONFLICT (id) DO NOTHING")
                .bind("id", r.id()).bind("dataset", r.datasetHash()).bind("ref", r.strategyRef()).bind("from", r.tradedFrom())
                .bind("fee", r.feeBps()).bind("slip", r.slippageBps()).bind("engine", r.engine()).bind("seed", r.seed())
                .bind("result", r.result()).bind("hash", r.resultHash())
                .fetch().rowsUpdated()
                .then(experiment(r.id()))
                .flatMap(stored -> stored.resultHash().equals(r.resultHash()) ? Mono.empty()
                        : Mono.error(new IllegalStateException("experiment " + r.id() + " gave another result with the same inputs")));
    }

    @Override
    public Mono<ExperimentRow> experiment(String id) {
        return db.sql("SELECT id, dataset_hash, strategy_ref, traded_from, fee_bps, slippage_bps, engine, seed, result, result_hash"
                        + " FROM research_experiment WHERE id = :id").bind("id", id)
                .map(r -> new ExperimentRow(r.get("id", String.class), r.get("dataset_hash", String.class), r.get("strategy_ref", String.class),
                        r.get("traded_from", Instant.class), r.get("fee_bps", Integer.class), r.get("slippage_bps", Integer.class),
                        r.get("engine", String.class), r.get("seed", Long.class), r.get("result", String.class), r.get("result_hash", String.class)))
                .one();
    }

    @Override
    public Flux<StrategyRow> triedOn(String product) {
        return db.sql("SELECT ref, params, hypothesis, variants FROM research_strategy s WHERE EXISTS (SELECT 1 FROM research_experiment e"
                        + " JOIN research_dataset d ON d.hash = e.dataset_hash WHERE e.strategy_ref = s.ref AND d.product = :product) ORDER BY ref")
                .bind("product", product)
                .map(r -> new StrategyRow(r.get("ref", String.class), r.get("params", String.class), r.get("hypothesis", String.class),
                        r.get("variants", Integer.class)))
                .all();
    }

    @Override
    public Mono<Void> saveStudy(StudyRow s) {
        return db.sql("INSERT INTO research_study (id, experiment_ids, criteria, trials, hypotheses, verdicts, created_at, requested_by)"
                        + " VALUES (:id, :experiments, :criteria, :trials, :hypotheses, :verdicts, :at, :by)")
                .bind("id", s.id()).bind("experiments", String.join(",", s.experimentIds())).bind("criteria", s.criteria())
                .bind("trials", s.trials()).bind("hypotheses", s.hypotheses()).bind("verdicts", s.verdicts()).bind("at", s.createdAt()).bind("by", s.requestedBy())
                .fetch().rowsUpdated().then();
    }

    @Override
    public Mono<StudyRow> study(UUID id) {
        return db.sql(STUDY + " WHERE id = :id").bind("id", id).map(r -> study(r)).one();
    }

    @Override
    public Flux<StudyRow> studies(int limit) {
        return db.sql(STUDY + " ORDER BY created_at DESC LIMIT :limit").bind("limit", limit).map(r -> study(r)).all();
    }

    private static StudyRow study(Readable r) {
        return new StudyRow(r.get("id", UUID.class), List.of(r.get("experiment_ids", String.class).split(",")), r.get("criteria", String.class),
                r.get("trials", Integer.class), r.get("hypotheses", Integer.class), r.get("verdicts", String.class), r.get("created_at", Instant.class),
                r.get("requested_by", UUID.class));
    }
}
