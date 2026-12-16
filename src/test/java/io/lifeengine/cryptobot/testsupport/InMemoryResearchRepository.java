package io.lifeengine.cryptobot.testsupport;

import io.lifeengine.cryptobot.application.research.ResearchRepository;
import io.lifeengine.cryptobot.trading.research.Dataset;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Same rules as the tables: first write wins, a different second write is an error. */
public class InMemoryResearchRepository implements ResearchRepository {

    public final Map<String, StrategyRow> strategies = new TreeMap<>();
    public final Map<String, Dataset> datasets = new ConcurrentHashMap<>();
    public final Map<String, ExperimentRow> experiments = new ConcurrentHashMap<>();
    private final Map<UUID, StudyRow> studies = new ConcurrentHashMap<>();

    @Override
    public Mono<Void> saveStrategy(StrategyRow r) {
        StrategyRow old = strategies.putIfAbsent(r.ref(), r);
        return old == null || old.equals(r) ? Mono.empty() : Mono.error(new IllegalStateException(r.ref()));
    }

    @Override
    public Mono<Void> saveDataset(Dataset d) {
        datasets.putIfAbsent(d.hash(), d);
        return Mono.empty();
    }

    @Override
    public Mono<Dataset> dataset(String hash) {
        return Mono.justOrEmpty(datasets.get(hash));
    }

    @Override
    public Mono<Void> saveExperiment(ExperimentRow r) {
        ExperimentRow old = experiments.putIfAbsent(r.id(), r);
        return old == null || old.resultHash().equals(r.resultHash()) ? Mono.empty() : Mono.error(new IllegalStateException(r.id()));
    }

    @Override
    public Mono<ExperimentRow> experiment(String id) {
        return Mono.justOrEmpty(experiments.get(id));
    }

    @Override
    public Flux<StrategyRow> triedOn(String product) {
        return Flux.fromIterable(strategies.values().stream().filter(s -> experiments.values().stream()
                .anyMatch(e -> e.strategyRef().equals(s.ref()) && datasets.get(e.datasetHash()).product().equals(product))).toList());
    }

    @Override
    public Mono<Void> saveStudy(StudyRow row) {
        studies.put(row.id(), row);
        return Mono.empty();
    }

    @Override
    public Mono<StudyRow> study(UUID id) {
        return Mono.justOrEmpty(studies.get(id));
    }

    @Override
    public Flux<StudyRow> studies(int limit) {
        return Flux.fromStream(studies.values().stream().sorted(Comparator.comparing(StudyRow::createdAt).reversed()).limit(limit));
    }
}
