package io.lifeengine.cryptobot.application.research;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.lifeengine.cryptobot.adapters.marketdata.CoinbaseCandleHistory;
import io.lifeengine.cryptobot.application.backtest.BacktestProperties;
import io.lifeengine.cryptobot.application.backtest.BacktestService;
import io.lifeengine.cryptobot.application.research.ResearchRepository.ExperimentRow;
import io.lifeengine.cryptobot.application.research.ResearchRepository.StrategyRow;
import io.lifeengine.cryptobot.application.research.ResearchRepository.StudyRow;
import io.lifeengine.cryptobot.trading.backtest.FeeModel;
import io.lifeengine.cryptobot.trading.backtest.PriceBar;
import io.lifeengine.cryptobot.trading.backtest.StrategyRegistry;
import io.lifeengine.cryptobot.trading.backtest.StrategySpec;
import io.lifeengine.cryptobot.trading.research.Dataset;
import io.lifeengine.cryptobot.trading.research.Experiment;
import io.lifeengine.cryptobot.trading.research.Laboratory;
import io.lifeengine.cryptobot.trading.research.Verdict;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * The laboratory (CRYPTO-24): fetches closed candles, runs each strategy over the same data, stores everything and judges
 * the group. A study is evidence for a person to read. It starts no paper portfolio and cannot reach an order.
 */
@Service
public class ResearchService {

    private static final Logger log = LoggerFactory.getLogger(ResearchService.class);
    static final long SEED = 20_261_215L;
    /**
     * Rules of the 2026-12-15 screening that never became a version (SMA 50, MACD, 30-day momentum, Bollinger, volatility
     * alone). They were tried on this market, so they count when discounting for luck.
     */
    static final int UNREGISTERED_TRIALS = 5;

    private final CoinbaseCandleHistory history;
    private final ResearchRepository repo;
    private final String product;
    private final Clock clock;
    /** Own mapper: the stored bytes are hashed, so they cannot depend on how the API is configured. */
    private final ObjectMapper json = JsonMapper.builder().addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();

    @Autowired
    public ResearchService(CoinbaseCandleHistory history, ResearchRepository repo, BacktestProperties backtest) {
        this(history, repo, backtest, Clock.systemUTC());
    }

    ResearchService(CoinbaseCandleHistory history, ResearchRepository repo, BacktestProperties backtest, Clock clock) {
        this.history = history;
        this.repo = repo;
        this.product = backtest.product();
        this.clock = clock;
    }

    /** @param strategies versions to compare, all on the same candle size; empty = every daily one */
    public record Request(Instant from, Instant to, List<String> strategies, Integer feeBps, Integer slippageBps) {}

    public record DatasetInfo(String hash, String source, String product, long granularitySeconds, Instant firstBar, Instant lastBar, int bars,
            long missingBars) {}

    /**
     * @param requestedBy user id of whoever ran it, from the verified token; null in studies older than CRYPTO-30
     * @param trials variants tried on this market up to this study, the losing ones included
     * @param caveats what the numbers cannot say
     */
    public record Study(UUID id, Instant createdAt, UUID requestedBy, DatasetInfo dataset, Instant tradedFrom, FeeModel fees, String engine, String criteria,
            int trials, int hypotheses, List<Verdict> verdicts, List<Experiment> experiments, List<String> caveats) {}

    public record Replay(UUID studyId, boolean identical, List<String> differences) {}

    /** @param requestedBy who runs it; a study without an author is not stored */
    public Mono<Study> run(Request r, UUID requestedBy) {
        List<StrategySpec> specs;
        FeeModel fees;
        Duration candle;
        try {
            specs = specs(r.strategies());
            candle = specs.get(0).timeframe();
            fees = new FeeModel(r.feeBps() == null ? FeeModel.DEFAULT.feeBps() : r.feeBps(),
                    r.slippageBps() == null ? FeeModel.DEFAULT.slippageBps() : r.slippageBps());
            if (requestedBy == null) {
                throw new IllegalArgumentException("requestedBy is required");
            }
            if (r.from() == null || r.to() == null) {
                throw new IllegalArgumentException("from and to are required");
            }
            if (r.to().isAfter(clock.instant())) {
                throw new IllegalArgumentException("to is in the future: the last candle would not be closed");
            }
        } catch (IllegalArgumentException ex) {
            return Mono.error(ex);
        }
        int lookback = specs.stream().mapToInt(StrategySpec::historyBars).max().orElse(0);
        return history.closes(product, candle, r.from().minus(candle.multipliedBy(lookback)), r.to())
                // the candle that contains `to` is still open
                .map(bars -> bars.stream().filter(b -> !b.time().plus(candle).isAfter(r.to())).toList())
                .publishOn(Schedulers.boundedElastic())
                .flatMap(bars -> {
                    Dataset data = new Dataset(BacktestService.SOURCE, product, candle, bars);
                    int start = firstAtOrAfter(bars, r.from());
                    List<Experiment> experiments = specs.stream().map(s -> Laboratory.run(data, start, s, fees, SEED)).toList();
                    List<ExperimentRow> rows = experiments.stream().map(e -> row(data, bars.get(start).time(), fees, e)).toList();
                    return repo.saveDataset(data)
                            .thenMany(Flux.fromIterable(specs).concatMap(s -> repo.saveStrategy(
                                    new StrategyRow(s.ref(), s.params(), s.hypothesis(), s.family().size()))))
                            .thenMany(Flux.fromIterable(rows).concatMap(repo::saveExperiment))
                            .then(Mono.defer(() -> repo.triedOn(product).collectList()))
                            .flatMap(tried -> {
                                int trials = UNREGISTERED_TRIALS + tried.stream().mapToInt(StrategyRow::variants).sum();
                                int hypotheses = UNREGISTERED_TRIALS + tried.size();
                                List<Verdict> verdicts = Verdict.of(experiments, data.missingBars(), trials, hypotheses);
                                StudyRow study = new StudyRow(UUID.randomUUID(), rows.stream().map(ExperimentRow::id).toList(), Verdict.CRITERIA,
                                        trials, hypotheses, write(verdicts), clock.instant().truncatedTo(ChronoUnit.MICROS), requestedBy);
                                return repo.saveStudy(study).thenReturn(view(study, data, rows, experiments, verdicts));
                            });
                })
                .doOnNext(s -> log.info("research_study id={} requested_by={} dataset={} trials={} verdicts={}", s.id(), s.requestedBy(), s.dataset().hash(), s.trials(),
                        s.verdicts().stream().map(v -> v.strategyRef() + "=" + v.outcome()).toList()));
    }

    public Mono<Study> study(UUID id) {
        return load(id).map(l -> view(l.study(), l.data(), l.rows(), l.rows().stream().map(x -> read(x.result(), Experiment.class)).toList(),
                read(l.study().verdicts(), new TypeReference<List<Verdict>>() {})));
    }

    public Flux<StudyRow> studies(int limit) {
        return repo.studies(Math.clamp(limit, 1, 200));
    }

    /** Runs a stored study again from the stored prices, without the network, and compares every byte. */
    public Mono<Replay> replay(UUID id) {
        return load(id).publishOn(Schedulers.boundedElastic()).map(l -> {
            List<String> differences = new ArrayList<>();
            if (!l.data().hash().equals(l.rows().get(0).datasetHash())) {
                differences.add("dataset");
            }
            List<Experiment> again = new ArrayList<>();
            for (ExperimentRow row : l.rows()) {
                StrategySpec spec = StrategyRegistry.find(row.strategyRef()).orElseThrow();
                FeeModel fees = new FeeModel(row.feeBps(), row.slippageBps());
                Experiment e = Laboratory.run(l.data(), firstAtOrAfter(l.data().bars(), row.tradedFrom()), spec, fees, row.seed());
                again.add(e);
                ExperimentRow fresh = row(l.data(), row.tradedFrom(), fees, e);
                if (!fresh.id().equals(row.id()) || !fresh.resultHash().equals(row.resultHash())) {
                    differences.add(row.strategyRef());
                }
            }
            if (!write(Verdict.of(again, l.data().missingBars(), l.study().trials(), l.study().hypotheses())).equals(l.study().verdicts())) {
                differences.add("verdicts");
            }
            return new Replay(id, differences.isEmpty(), differences);
        });
    }

    private record Loaded(StudyRow study, Dataset data, List<ExperimentRow> rows) {}

    private Mono<Loaded> load(UUID id) {
        return repo.study(id)
                .switchIfEmpty(Mono.error(() -> new NoSuchElementException("no study " + id)))
                .flatMap(s -> Flux.fromIterable(s.experimentIds()).concatMap(repo::experiment).collectList()
                        .flatMap(rows -> repo.dataset(rows.get(0).datasetHash()).map(d -> new Loaded(s, d, rows))));
    }

    private static List<StrategySpec> specs(List<String> refs) {
        List<StrategySpec> specs = refs == null || refs.isEmpty()
                ? StrategyRegistry.all().stream().filter(s -> s.timeframe().equals(Duration.ofDays(1))).toList()
                : refs.stream().distinct().map(ref -> StrategyRegistry.find(ref)
                        .orElseThrow(() -> new IllegalArgumentException("'" + ref + "' is not a version (id@number)"))).toList();
        if (specs.stream().anyMatch(s -> s.id().startsWith("hold-"))) {
            throw new IllegalArgumentException("hold-sol and hold-usdc are the benchmarks of every study, not candidates");
        }
        if (specs.stream().map(StrategySpec::timeframe).distinct().count() != 1) {
            throw new IllegalArgumentException("a study compares strategies on one candle size");
        }
        return specs;
    }

    private static int firstAtOrAfter(List<PriceBar> bars, Instant from) {
        return (int) bars.stream().filter(b -> b.time().isBefore(from)).count();
    }

    private ExperimentRow row(Dataset data, Instant tradedFrom, FeeModel fees, Experiment e) {
        String result = write(e);
        String id = Dataset.sha256(String.join("\n", data.hash(), e.strategyRef(), e.params(), tradedFrom.toString(),
                fees.feeBps() + "+" + fees.slippageBps(), Laboratory.ENGINE, String.valueOf(SEED)));
        return new ExperimentRow(id, data.hash(), e.strategyRef(), tradedFrom, fees.feeBps(), fees.slippageBps(), Laboratory.ENGINE, SEED,
                result, Dataset.sha256(result));
    }

    private static Study view(StudyRow s, Dataset d, List<ExperimentRow> rows, List<Experiment> experiments, List<Verdict> verdicts) {
        ExperimentRow first = rows.get(0);
        return new Study(s.id(), s.createdAt(), s.requestedBy(),
                new DatasetInfo(d.hash(), d.source(), d.product(), d.granularity().toSeconds(), d.from(), d.to(), d.bars().size(), d.missingBars()),
                first.tradedFrom(), new FeeModel(first.feeBps(), first.slippageBps()), first.engine(), s.criteria(), s.trials(), s.hypotheses(),
                verdicts, experiments, List.of(
                        "The first versions were picked after seeing SOL up to 2026-12-14, so their out-of-sample stretch is not unseen data."
                                + " Only candles after that date are.",
                        "Fills are simulated at the close with fixed costs: no order book, no delay, no failed trades.",
                        "PAPER_CANDIDATE means worth watching in paper trading. It never authorizes real money."));
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T read(String value, Class<T> type) {
        return read(value, new TypeReference<T>() {
            @Override
            public java.lang.reflect.Type getType() {
                return type;
            }
        });
    }

    private <T> T read(String value, TypeReference<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
