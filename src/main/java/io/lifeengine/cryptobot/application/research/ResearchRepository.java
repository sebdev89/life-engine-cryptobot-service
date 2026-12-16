package io.lifeengine.cryptobot.application.research;

import io.lifeengine.cryptobot.trading.research.Dataset;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Append-only store of the laboratory. Saving what is already there is a no-op; saving something different is an error. */
public interface ResearchRepository {

    record StrategyRow(String ref, String params, String hypothesis, int variants) {}

    /** @param id SHA-256 of the inputs; {@code result} is the JSON whose SHA-256 is {@code resultHash} */
    record ExperimentRow(String id, String datasetHash, String strategyRef, Instant tradedFrom, int feeBps, int slippageBps, String engine,
            long seed, String result, String resultHash) {}

    /** @param requestedBy user id from the verified token; null only in studies older than V20 */
    record StudyRow(UUID id, List<String> experimentIds, String criteria, int trials, int hypotheses, String verdicts, Instant createdAt,
            UUID requestedBy) {}

    /** Errors when the version exists with other parameters. */
    Mono<Void> saveStrategy(StrategyRow row);

    Mono<Void> saveDataset(Dataset dataset);

    Mono<Dataset> dataset(String hash);

    /** Errors when the same inputs already gave another result. */
    Mono<Void> saveExperiment(ExperimentRow row);

    Mono<ExperimentRow> experiment(String id);

    /** The versions ever tried on a market, whatever the dates and the result. */
    Flux<StrategyRow> triedOn(String product);

    Mono<Void> saveStudy(StudyRow row);

    Mono<StudyRow> study(UUID id);

    /** Newest first. */
    Flux<StudyRow> studies(int limit);
}
