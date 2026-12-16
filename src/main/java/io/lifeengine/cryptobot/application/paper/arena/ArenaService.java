package io.lifeengine.cryptobot.application.paper.arena;

import io.lifeengine.cryptobot.adapters.marketdata.ArsRateClient;
import io.lifeengine.cryptobot.adapters.marketdata.CoinbaseCandleHistory;
import io.lifeengine.cryptobot.application.paper.arena.ArenaRepository.Fx;
import io.lifeengine.cryptobot.application.paper.arena.ArenaRepository.Season;
import io.lifeengine.cryptobot.application.paper.arena.ArenaRepository.Tick;
import io.lifeengine.cryptobot.trading.backtest.BacktestResult;
import io.lifeengine.cryptobot.trading.backtest.BacktestStrategy.Holdings;
import io.lifeengine.cryptobot.trading.backtest.Backtester;
import io.lifeengine.cryptobot.trading.backtest.Execution;
import io.lifeengine.cryptobot.trading.backtest.FeeModel;
import io.lifeengine.cryptobot.trading.backtest.Performance;
import io.lifeengine.cryptobot.trading.backtest.PriceBar;
import io.lifeengine.cryptobot.trading.backtest.StrategySpec;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The arena (CRYPTO-25): every strategy of {@link ArenaSeason} trades every market with its own virtual portfolio, on each
 * daily candle after it closes, with the fill model of the backtester. No wallet, no signer, no chain, no money.
 *
 * <p>The state is what is stored: after any outage {@link #tick} applies the candles that closed meanwhile, oldest first,
 * and reaches the same rows it would have written on time.
 */
@Service
public class ArenaService {

    private static final Logger log = LoggerFactory.getLogger(ArenaService.class);
    private static final Duration DAY = Duration.ofDays(1);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    public static final String METRIC_EQUITY = "cryptobot.arena.equity.usd";
    public static final String METRIC_LAST_BAR = "cryptobot.arena.last.bar.epoch.seconds";

    private final CoinbaseCandleHistory history;
    private final ArsRateClient pesos;
    private final ArenaRepository repo;
    private final ArenaProperties props;
    private final MeterRegistry meters;
    private final Clock clock;
    private final Map<String, Tick> published = new ConcurrentHashMap<>();

    @Autowired
    public ArenaService(CoinbaseCandleHistory history, ArsRateClient pesos, ArenaRepository repo, ArenaProperties props, MeterRegistry meters) {
        this(history, pesos, repo, props, meters, Clock.systemUTC());
    }

    ArenaService(CoinbaseCandleHistory history, ArsRateClient pesos, ArenaRepository repo, ArenaProperties props, MeterRegistry meters,
            Clock clock) {
        this.history = history;
        this.pesos = pesos;
        this.repo = repo;
        this.props = props;
        this.meters = meters;
        this.clock = clock;
    }

    /** Applies every daily candle closed since the last one stored. Returns how many decisions were written. */
    public Mono<Integer> tick() {
        Instant lastClosed = clock.instant().truncatedTo(ChronoUnit.DAYS).minus(DAY);
        return season(lastClosed).flatMap(season -> fx()
                .then(repo.latest(season.id()).collectMap(Tick::portfolio))
                .flatMap(latest -> Flux.fromIterable(ArenaSeason.PRODUCTS)
                        // one market failing does not stop the others; it is retried on the next tick
                        .concatMap(product -> market(season, product, lastClosed, latest).onErrorResume(ex -> {
                            log.warn("arena_market_failed product={} error={}", product, ex.toString());
                            return Mono.just(0);
                        }))
                        .reduce(0, Integer::sum)));
    }

    /** The season, created on the first tick. Without a peso rate there is no capital, so it does not start. */
    private Mono<Season> season(Instant firstBar) {
        return repo.season(ArenaSeason.ID).switchIfEmpty(Mono.defer(() -> pesos.arsPerUsd().flatMap(rate -> repo.saveSeason(new Season(
                        ArenaSeason.ID, ArenaVerdict.CRITERIA, ArenaSeason.CAPITAL_ARS, rate.setScale(4, RoundingMode.HALF_EVEN), ArsRateClient.SOURCE,
                        ArenaSeason.CAPITAL_ARS.divide(rate, 6, RoundingMode.DOWN), FeeModel.DEFAULT.feeBps(), FeeModel.DEFAULT.slippageBps(),
                        firstBar, clock.instant().truncatedTo(ChronoUnit.MICROS)))
                .then(repo.season(ArenaSeason.ID)))));
    }

    /** One rate a day. Missing one only leaves the peso view older. */
    private Mono<Void> fx() {
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        return repo.latestFx().map(fx -> fx.day().equals(today)).defaultIfEmpty(false).flatMap(have -> have ? Mono.<Void>empty()
                : pesos.arsPerUsd().flatMap(rate -> repo.saveFx(new Fx(today, rate.setScale(4, RoundingMode.HALF_EVEN), ArsRateClient.SOURCE,
                                clock.instant().truncatedTo(ChronoUnit.MICROS))))
                        .onErrorResume(ex -> {
                            log.warn("arena_fx_failed error={}", ex.toString());
                            return Mono.empty();
                        }));
    }

    private Mono<Integer> market(Season season, String product, Instant lastClosed, Map<String, Tick> latest) {
        List<StrategySpec> entrants = ArenaSeason.entrants();
        Instant from = entrants.stream().map(s -> next(season, latest.get(s.ref() + "/" + product))).min(Instant::compareTo).orElseThrow();
        latest.values().stream().filter(t -> t.product().equals(product)).forEach(this::publish);
        if (from.isAfter(lastClosed)) {
            return Mono.just(0);
        }
        int lookback = entrants.stream().mapToInt(StrategySpec::historyBars).max().orElse(0);
        return history.closes(product, DAY, from.minus(DAY.multipliedBy(lookback)), lastClosed.plus(DAY)).flatMap(bars -> Flux
                .fromIterable(entrants)
                .concatMap(s -> advance(season, s, product, bars, latest.get(s.ref() + "/" + product)))
                .reduce(0, Integer::sum));
    }

    private static Instant next(Season season, Tick last) {
        return last == null ? season.firstBar() : last.barTime().plus(DAY);
    }

    private Mono<Integer> advance(Season season, StrategySpec spec, String product, List<PriceBar> bars, Tick last) {
        if (last != null && !last.params().equals(spec.params())) {
            log.error("arena_params_changed portfolio={} frozen={} now={}", last.portfolio(), last.params(), spec.params());
            return Mono.just(0);
        }
        List<Tick> out = new ArrayList<>();
        Tick state = last;
        for (int i = 0; i < bars.size(); i++) {
            if (!bars.get(i).time().isBefore(next(season, state))) {
                state = decide(season, spec, product, bars.subList(0, i + 1), state);
                out.add(state);
            }
        }
        return Flux.fromIterable(out).concatMap(t -> repo.append(t).doOnSuccess(v -> publish(t))).then(Mono.just(out.size()));
    }

    /** Pure: the same candles and the same previous row give the same next row. */
    private static Tick decide(Season season, StrategySpec spec, String product, List<PriceBar> seen, Tick before) {
        PriceBar bar = seen.get(seen.size() - 1);
        Holdings h = before == null ? Execution.allocate(season.initialUsd(), spec.strategy().initialSolWeight(), bar.close())
                : new Holdings(before.units(), before.usdc());
        int seq = before == null ? 0 : before.seq() + 1;
        BigDecimal signal = spec.strategy().decide(seq, seen, h);
        Execution.Fill fill = Execution.fill(h, signal, bar.close(), new FeeModel(season.feeBps(), season.slippageBps()));
        Performance.Mark mark = Backtester.mark(fill.after(), bar.close());
        return new Tick(season.id(), spec.ref(), product, bar.time(), seq, spec.params(), bar.close(),
                (signal == null ? BigDecimal.ZERO : signal).setScale(6, RoundingMode.DOWN), fill.traded(),
                fill.costUsd().setScale(6, RoundingMode.UP), fill.after().sol(), fill.after().usdc(), mark.equityUsd(),
                mark.solWeight().setScale(10, RoundingMode.HALF_EVEN));
    }

    private void publish(Tick t) {
        if (published.put(t.portfolio(), t) == null) {
            Gauge.builder(METRIC_EQUITY, () -> published.get(t.portfolio()).equityUsd()).tag("strategy", t.strategyRef()).tag("product", t.product())
                    .register(meters);
            Gauge.builder(METRIC_LAST_BAR, () -> published.get(t.portfolio()).barTime().getEpochSecond()).tag("strategy", t.strategyRef())
                    .tag("product", t.product()).register(meters);
        }
    }

    // ---- read side --------------------------------------------------------------------------------------------

    /** Return over the last candles, next to holding the asset over the same ones. USDC is 0 by definition. */
    public record Period(String name, int days, BigDecimal returnPct, BigDecimal holdPct) {}

    /**
     * @param resultArs profit or loss in pesos at today's rate, the peso's own move included
     * @param metrics the same measures as a backtest, from two candles on
     */
    public record Line(String strategy, String product, boolean benchmark, Instant lastBar, int candles, int missing, boolean holding,
            BigDecimal units, BigDecimal usdc, BigDecimal equityUsd, BigDecimal resultUsd, BigDecimal equityArs, BigDecimal resultArs,
            BigDecimal returnPct, BigDecimal costsUsd, int trades, Boolean beatsUsdc, Boolean beatsHold, List<Period> periods,
            BacktestResult metrics, ArenaVerdict verdict) {}

    /** @param usdcArs what the capital would be worth in pesos today if it had stayed in dollars */
    public record Report(boolean enabled, Season season, Fx fx, BigDecimal usdcArs, List<Line> lines, List<String> notes) {}

    public Mono<Report> report() {
        Mono<Optional<Fx>> fx = repo.latestFx().map(Optional::of).defaultIfEmpty(Optional.empty());
        return repo.season(ArenaSeason.ID).flatMap(season -> Mono.zip(repo.ticks(season.id()).collectList(), fx)
                        .map(t -> report(season, t.getT1(), t.getT2().orElse(null))))
                .defaultIfEmpty(new Report(props.enabled(), null, null, null, List.of(), List.of("The season has not started.")));
    }

    /** Every decision of one portfolio, oldest first. */
    public Flux<Tick> decisions(String strategy, String product) {
        return repo.ticks(ArenaSeason.ID).filter(t -> t.strategyRef().equals(strategy) && t.product().equals(product));
    }

    private Report report(Season season, List<Tick> all, Fx fx) {
        Map<String, List<Tick>> byPortfolio = new LinkedHashMap<>();
        all.forEach(t -> byPortfolio.computeIfAbsent(t.portfolio(), k -> new ArrayList<>()).add(t));
        Map<String, List<Tick>> candidates = new LinkedHashMap<>(byPortfolio);
        candidates.keySet().removeIf(k -> k.startsWith(ArenaSeason.HOLD));
        List<Line> lines = byPortfolio.values().stream()
                .map(ticks -> line(season, ticks, byPortfolio.get(ArenaSeason.HOLD + "/" + ticks.get(0).product()), candidates, fx))
                .sorted(java.util.Comparator.comparing(Line::returnPct).reversed().thenComparing(Line::strategy).thenComparing(Line::product))
                .toList();
        return new Report(props.enabled(), season, fx, fx == null ? null : ars(season.initialUsd(), fx), lines, List.of(
                "Virtual money. The ranking orders, it does not authorize: no code that can place an order reads it.",
                "Fills are simulated at the daily close with fixed costs: no order book, no delay, no failed trades.",
                "With " + candidates.size() + " portfolios running, one on top early on is expected by luck alone."));
    }

    private static Line line(Season season, List<Tick> ticks, List<Tick> hold, Map<String, List<Tick>> candidates, Fx fx) {
        Tick last = ticks.get(ticks.size() - 1);
        boolean benchmark = last.strategyRef().equals(ArenaSeason.HOLD);
        BigDecimal capital = season.initialUsd();
        BigDecimal costs = ticks.stream().map(Tick::costUsd).reduce(BigDecimal.ZERO, BigDecimal::add);
        int trades = (int) ticks.stream().filter(Tick::traded).count();
        Tick held = hold == null ? null : hold.stream().filter(t -> t.barTime().equals(last.barTime())).findFirst().orElse(null);
        List<Period> periods = new ArrayList<>();
        Map.of("day", 1, "week", 7, "month", 30).entrySet().stream().sorted(Map.Entry.comparingByValue()).forEach(p -> {
            BigDecimal own = over(ticks, last.barTime(), p.getValue());
            if (own != null) {
                periods.add(new Period(p.getKey(), p.getValue(), own, hold == null ? null : over(hold, last.barTime(), p.getValue())));
            }
        });
        BacktestResult metrics = ticks.size() < 2 ? null : Performance.measure(last.strategyRef(),
                ticks.stream().map(t -> new PriceBar(t.barTime(), t.close())).toList(), capital,
                ticks.stream().map(t -> new Performance.Mark(t.equityUsd(), t.weight())).toList(), trades, costs,
                new Holdings(last.units(), last.usdc()));
        return new Line(last.strategyRef(), last.product(), benchmark, last.barTime(), ticks.size(),
                ArenaVerdict.days(season.firstBar(), last.barTime()) + 1 - ticks.size(), last.units().signum() > 0, last.units(), last.usdc(),
                last.equityUsd(), last.equityUsd().subtract(capital), fx == null ? null : ars(last.equityUsd(), fx),
                fx == null ? null : ars(last.equityUsd(), fx).subtract(season.capitalArs()), pct(capital, last.equityUsd()), costs, trades,
                last.equityUsd().compareTo(capital) > 0,
                benchmark || held == null ? null : last.equityUsd().compareTo(held.equityUsd()) > 0, periods, metrics,
                benchmark || hold == null ? null : ArenaVerdict.of(ticks, hold, candidates, capital));
    }

    /** Null when the portfolio is younger than the period, or that candle is missing. */
    private static BigDecimal over(List<Tick> ticks, Instant end, int days) {
        BigDecimal from = at(ticks, end.minus(DAY.multipliedBy(days)));
        BigDecimal to = at(ticks, end);
        return from == null || to == null ? null : pct(from, to);
    }

    private static BigDecimal at(List<Tick> ticks, Instant time) {
        return ticks.stream().filter(t -> t.barTime().equals(time)).map(Tick::equityUsd).findFirst().orElse(null);
    }

    private static BigDecimal pct(BigDecimal from, BigDecimal to) {
        return to.subtract(from).multiply(HUNDRED).divide(from, 4, RoundingMode.HALF_EVEN);
    }

    private static BigDecimal ars(BigDecimal usd, Fx fx) {
        return usd.multiply(fx.arsPerUsd()).setScale(2, RoundingMode.HALF_EVEN);
    }
}
