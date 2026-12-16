package io.lifeengine.cryptobot.application.research;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lifeengine.cryptobot.adapters.marketdata.CoinbaseCandleHistory;
import io.lifeengine.cryptobot.application.backtest.BacktestProperties;
import io.lifeengine.cryptobot.application.research.ResearchService.Request;
import io.lifeengine.cryptobot.application.research.ResearchService.Study;
import io.lifeengine.cryptobot.testsupport.InMemoryResearchRepository;
import io.lifeengine.cryptobot.trading.backtest.PriceBar;
import io.lifeengine.cryptobot.trading.backtest.StrategyRegistry;
import io.lifeengine.cryptobot.trading.research.Verdict;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

class ResearchServiceTest {

    private static final UUID USER = UUID.fromString("00000000-0000-4000-8000-000000000030");
    private static final Instant FROM = Instant.parse("2025-01-01T00:00:00Z");
    private static final Instant TO = FROM.plus(Duration.ofDays(400));

    private final CoinbaseCandleHistory history = Mockito.mock(CoinbaseCandleHistory.class);
    private final InMemoryResearchRepository repo = new InMemoryResearchRepository();
    private final ResearchService service = new ResearchService(history, repo,
            new BacktestProperties("http://localhost", "SOL-USD", Duration.ofSeconds(1), 5_000), Clock.fixed(TO.plusSeconds(60), ZoneOffset.UTC));

    @BeforeEach
    void prices() {
        Mockito.when(history.closes(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    Random r = new Random(9);
                    List<PriceBar> out = new ArrayList<>();
                    double p = 100;
                    for (Instant t = inv.getArgument(2); t.isBefore(inv.getArgument(3)); t = t.plus(Duration.ofDays(1))) {
                        p *= Math.exp(0.03 * r.nextGaussian());
                        out.add(new PriceBar(t, BigDecimal.valueOf(Math.round(p * 100) / 100.0)));
                    }
                    return Mono.just(out);
                });
    }

    private static Request request(String... strategies) {
        return new Request(FROM, TO, List.of(strategies), null, null);
    }

    @Test
    @DisplayName("a study keeps its data, every result and its verdict, and replays byte by byte without the network")
    void storedAndReplayed() {
        Study s = service.run(request(), USER).block();

        assertThat(s.experiments()).hasSize(5);
        assertThat(s.dataset().bars()).isEqualTo(650);
        assertThat(s.tradedFrom()).isEqualTo(FROM);
        assertThat(repo.experiments).hasSize(5);
        Mockito.clearInvocations(history);
        assertThat(service.study(s.id()).block()).isEqualTo(s);
        assertThat(service.replay(s.id()).block().identical()).isTrue();
        Mockito.verifyNoInteractions(history);
    }

    @Test
    @DisplayName("a stored result that was tampered with does not survive the replay")
    void replayCatchesTampering() {
        Study s = service.run(request("donchian@1"), USER).block();
        repo.experiments.replaceAll((id, e) -> new ResearchRepository.ExperimentRow(e.id(), e.datasetHash(), e.strategyRef(), e.tradedFrom(),
                e.feeBps(), e.slippageBps(), e.engine(), e.seed(), e.result().replaceFirst("\"lookAheadFree\":true", "\"lookAheadFree\":false"), "x"));
        assertThat(service.replay(s.id()).block().differences()).containsExactly("donchian@1");
    }

    @Test
    @DisplayName("every attempt counts: the next study is discounted for the strategies of the previous one, and repeating adds none")
    void trialsAccumulate() {
        int donchian = StrategyRegistry.find("donchian@1").orElseThrow().family().size();
        int sma = StrategyRegistry.find("sma-rotation@1").orElseThrow().family().size();
        assertThat(service.run(request("donchian@1"), USER).block().trials()).isEqualTo(ResearchService.UNREGISTERED_TRIALS + donchian);
        assertThat(service.run(request("donchian@1"), USER).block().trials()).isEqualTo(ResearchService.UNREGISTERED_TRIALS + donchian);
        Study second = service.run(request("sma-rotation@1"), USER).block();
        assertThat(second.trials()).isEqualTo(ResearchService.UNREGISTERED_TRIALS + donchian + sma);
        assertThat(second.hypotheses()).isEqualTo(ResearchService.UNREGISTERED_TRIALS + 2);
        assertThat(second.verdicts()).extracting(Verdict::outcome).containsExactly("REJECTED");
        assertThat(repo.experiments).hasSize(2);
    }

    @Test
    @DisplayName("CRYPTO-30: a study keeps who ran it, the author does not change the result, and without one nothing is stored")
    void author() {
        UUID other = UUID.fromString("00000000-0000-4000-8000-000000000031");
        Study mine = service.run(request("donchian@1"), USER).block();
        Study theirs = service.run(request("donchian@1"), other).block();
        assertThat(service.study(mine.id()).block().requestedBy()).isEqualTo(USER);
        assertThat(service.study(theirs.id()).block().requestedBy()).isEqualTo(other);
        assertThat(theirs.experiments()).isEqualTo(mine.experiments());
        assertThat(service.replay(theirs.id()).block().identical()).isTrue();
        assertThatThrownBy(() -> service.run(request("donchian@1"), null).block()).hasMessageContaining("requestedBy");
        assertThat(service.studies(10).collectList().block()).hasSize(2);
    }

    @Test
    @DisplayName("when the exchange does not answer, the study fails and stores nothing: there is no substitute price")
    void noDataNoStudy() {
        Mockito.doReturn(Mono.error(new IllegalStateException("coinbase 503"))).when(history)
                .closes(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        assertThatThrownBy(() -> service.run(request("donchian@1"), USER).block()).hasMessageContaining("coinbase 503");
        assertThat(repo.datasets).isEmpty();
        assertThat(repo.experiments).isEmpty();
        assertThat(service.studies(10).collectList().block()).isEmpty();
    }

    @Test
    void badRequests() {
        assertThatThrownBy(() -> service.run(request("donchian"), USER).block()).hasMessageContaining("not a version");
        assertThatThrownBy(() -> service.run(request("hold-sol@1"), USER).block()).hasMessageContaining("benchmarks");
        assertThatThrownBy(() -> service.run(request("donchian@1", "dca@1"), USER).block()).hasMessageContaining("one candle size");
        assertThatThrownBy(() -> service.run(new Request(FROM, TO.plus(Duration.ofDays(3)), null, null, null), USER).block()).hasMessageContaining("future");
        assertThatThrownBy(() -> service.run(new Request(FROM, null, null, null, null), USER).block()).hasMessageContaining("required");
        Mockito.verifyNoInteractions(history);
    }

    @Test
    @DisplayName("a candle still open at `to` is not part of the data")
    void openCandleIsLeftOut() {
        Study s = service.run(new Request(FROM, TO.minusSeconds(3_600), List.of("donchian@1"), null, null), USER).block();
        assertThat(s.dataset().lastBar()).isEqualTo(TO.minus(Duration.ofDays(2)));
    }
}
