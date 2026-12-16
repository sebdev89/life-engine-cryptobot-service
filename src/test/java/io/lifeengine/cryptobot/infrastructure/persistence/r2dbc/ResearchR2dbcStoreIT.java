package io.lifeengine.cryptobot.infrastructure.persistence.r2dbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lifeengine.cryptobot.application.research.ResearchRepository.ExperimentRow;
import io.lifeengine.cryptobot.application.research.ResearchRepository.StrategyRow;
import io.lifeengine.cryptobot.application.research.ResearchRepository.StudyRow;
import io.lifeengine.cryptobot.trading.backtest.PriceBar;
import io.lifeengine.cryptobot.trading.research.Dataset;
import io.r2dbc.postgresql.PostgresqlConnectionConfiguration;
import io.r2dbc.postgresql.PostgresqlConnectionFactory;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** CRYPTO-24 persistence against a real Postgres (Flyway V1..V19): round trips, and nothing stored can change. Opt-in ({@code *IT}). */
@Testcontainers
class ResearchR2dbcStoreIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("cryptobot_it").withUsername("cryptobot").withPassword("cryptobot");

    private static final UUID USER = UUID.fromString("00000000-0000-4000-8000-000000000030");
    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Dataset DATA = new Dataset("coinbase", "SOL-USD", Duration.ofDays(1),
            List.of(new PriceBar(T0, new BigDecimal("55.10")), new PriceBar(T0.plus(Duration.ofDays(1)), new BigDecimal("54.987"))));
    static DatabaseClient db;
    static ResearchR2dbcStore store;

    @BeforeAll
    static void migrateAndWire() {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").load().migrate();
        db = DatabaseClient.create(new PostgresqlConnectionFactory(PostgresqlConnectionConfiguration.builder()
                .host(POSTGRES.getHost()).port(POSTGRES.getFirstMappedPort()).database(POSTGRES.getDatabaseName())
                .username(POSTGRES.getUsername()).password(POSTGRES.getPassword()).build()));
        store = new ResearchR2dbcStore(db);
        store.saveDataset(DATA).block();
        store.saveStrategy(new StrategyRow("donchian@1", "entryBars=20", "h", 17)).block();
        store.saveExperiment(experiment("{\"a\":1}", "b".repeat(64))).block();
    }

    private static ExperimentRow experiment(String result, String hash) {
        return new ExperimentRow("a".repeat(64), DATA.hash(), "donchian@1", T0, 30, 20, "lab-1", 7, result, hash);
    }

    @Test
    @DisplayName("data, experiment and study come back exactly, and saving them again is harmless")
    void roundTrip() {
        store.saveDataset(DATA).block();
        store.saveStrategy(new StrategyRow("donchian@1", "entryBars=20", "h", 17)).block();
        store.saveExperiment(experiment("{\"a\":1}", "b".repeat(64))).block();
        StudyRow study = new StudyRow(UUID.randomUUID(), List.of("a".repeat(64)), "criteria-1", 22, 6, "[]", T0, USER);
        store.saveStudy(study).block();

        assertThat(store.dataset(DATA.hash()).block().hash()).isEqualTo(DATA.hash());
        assertThat(store.experiment("a".repeat(64)).block()).isEqualTo(experiment("{\"a\":1}", "b".repeat(64)));
        assertThat(store.study(study.id()).block()).isEqualTo(study);
        assertThat(store.studies(5).collectList().block()).contains(study);
        assertThat(store.triedOn("SOL-USD").collectList().block()).containsExactly(new StrategyRow("donchian@1", "entryBars=20", "h", 17));
        assertThat(store.triedOn("BTC-USD").collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("a version with other parameters, or the same inputs with another result, is an error")
    void conflictsAreErrors() {
        assertThatThrownBy(() -> store.saveStrategy(new StrategyRow("donchian@1", "entryBars=21", "h", 17)).block())
                .hasMessageContaining("other parameters");
        assertThatThrownBy(() -> store.saveExperiment(experiment("{\"a\":2}", "c".repeat(64))).block()).hasMessageContaining("another result");
    }

    @Test
    @DisplayName("the database itself refuses to edit or delete a result")
    void appendOnly() {
        for (String sql : List.of("UPDATE research_experiment SET result = '{}'", "DELETE FROM research_experiment",
                "UPDATE research_strategy SET params = 'x'", "DELETE FROM research_study WHERE true", "UPDATE research_dataset SET closes = ''")) {
            if (sql.contains("research_study")) {
                store.saveStudy(new StudyRow(UUID.randomUUID(), List.of("a".repeat(64)), "criteria-1", 1, 1, "[]", T0, USER)).block();
            }
            assertThatThrownBy(() -> db.sql(sql).fetch().rowsUpdated().block()).as(sql).hasMessageContaining("append-only");
        }
    }

    @Test
    @DisplayName("V20: a study older than the column stays and reads without author; a new one without author is refused by the database")
    void author() {
        String old = "INSERT INTO research_study (id, experiment_ids, criteria, trials, hypotheses, verdicts, created_at)"
                + " VALUES (gen_random_uuid(), 'x', 'criteria-1', 1, 1, '[]', now())";
        assertThatThrownBy(() -> db.sql(old).fetch().rowsUpdated().block()).hasMessageContaining("requested_by_required");

        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()).schemas("before_v20")
                .locations("classpath:db/migration").target("19").load().migrate();
        db.sql(old.replace("research_study", "before_v20.research_study")).fetch().rowsUpdated().block();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()).schemas("before_v20")
                .locations("classpath:db/migration").load().migrate();
        assertThat(db.sql("SELECT count(*) FROM before_v20.research_study WHERE requested_by IS NULL").map(r -> r.get(0, Long.class)).one().block())
                .isEqualTo(1);
    }
}
