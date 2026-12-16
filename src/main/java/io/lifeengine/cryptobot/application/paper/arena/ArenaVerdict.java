package io.lifeengine.cryptobot.application.paper.arena;

import io.lifeengine.cryptobot.application.paper.arena.ArenaRepository.Tick;
import io.lifeengine.cryptobot.trading.research.Statistics;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Whether a strategy proved itself on candles nobody had seen, written before the first one. It is judged once, at the
 * first candle where it has enough days and trades, and later candles do not change the answer: looking every day and
 * stopping on a good one would turn luck into a pass.
 *
 * <p>{@code REVIEW} is the best it can say. It asks a person to look; nothing that can place an order reads it.
 */
public record ArenaVerdict(String status, int days, int trades, Instant judgedAt, Double deflatedSharpe, List<String> failed) {

    public static final String CRITERIA = "arena-criteria-1";
    static final int MIN_DAYS = 90;
    static final int MIN_TRADES = 20;
    static final double MIN_DEFLATED_SHARPE = 0.95;

    /**
     * @param ticks the portfolio, oldest first
     * @param hold the same market held from the same candle
     * @param candidates every candidate of the season: how many attempts the result is discounted for
     */
    static ArenaVerdict of(List<Tick> ticks, List<Tick> hold, Map<String, List<Tick>> candidates, BigDecimal capital) {
        Instant start = ticks.get(0).barTime();
        int trades = 0;
        for (Tick t : ticks) {
            trades += t.traded() ? 1 : 0;
            int days = days(start, t.barTime());
            if (days >= MIN_DAYS && trades >= MIN_TRADES) {
                return judge(t, days, trades, ticks, hold, candidates, capital);
            }
        }
        return new ArenaVerdict("RUNNING", days(start, ticks.get(ticks.size() - 1).barTime()), trades, null, null, List.of());
    }

    private static ArenaVerdict judge(Tick at, int days, int trades, List<Tick> ticks, List<Tick> hold, Map<String, List<Tick>> candidates,
            BigDecimal capital) {
        double[] sharpes = candidates.values().stream().map(c -> returns(until(c, at.barTime()), capital))
                .filter(r -> r.length > 1).mapToDouble(Statistics::sharpe).toArray();
        double dsr = Statistics.deflatedSharpe(Statistics.shape(returns(until(ticks, at.barTime()), capital)), candidates.size(),
                Statistics.variance(sharpes));
        List<Tick> held = until(hold, at.barTime());
        List<String> failed = new java.util.ArrayList<>();
        if (at.equityUsd().compareTo(capital) <= 0) {
            failed.add("beats USDC");
        }
        if (held.isEmpty() || at.equityUsd().compareTo(held.get(held.size() - 1).equityUsd()) <= 0) {
            failed.add("beats holding the asset");
        }
        if (at.seq() != days) {
            failed.add("complete data");
        }
        if (!(dsr >= MIN_DEFLATED_SHARPE)) {
            failed.add("Sharpe survives " + candidates.size() + " attempts");
        }
        return new ArenaVerdict(failed.isEmpty() ? "REVIEW" : "REJECTED", days, trades, at.barTime(), Math.round(dsr * 1e4) / 1e4, failed);
    }

    static int days(Instant from, Instant to) {
        return (int) Duration.between(from, to).toDays();
    }

    private static List<Tick> until(List<Tick> ticks, Instant end) {
        return ticks.stream().filter(t -> !t.barTime().isAfter(end)).toList();
    }

    private static double[] returns(List<Tick> ticks, BigDecimal capital) {
        return IntStream.range(0, ticks.size()).mapToDouble(i -> ticks.get(i).equityUsd().doubleValue()
                / (i == 0 ? capital : ticks.get(i - 1).equityUsd()).doubleValue() - 1).toArray();
    }
}
