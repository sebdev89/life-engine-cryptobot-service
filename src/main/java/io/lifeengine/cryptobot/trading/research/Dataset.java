package io.lifeengine.cryptobot.trading.research;

import io.lifeengine.cryptobot.trading.backtest.PriceBar;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The exact prices an experiment read. {@code hash} is the SHA-256 of source, product, candle size and every close, so
 * the same hash means the same data and one changed price gives another.
 */
public record Dataset(String source, String product, Duration granularity, List<PriceBar> bars) {

    public Dataset {
        bars = List.copyOf(bars);
        if (bars.isEmpty()) {
            throw new IllegalArgumentException("empty dataset");
        }
        for (int i = 1; i < bars.size(); i++) {
            if (!bars.get(i).time().isAfter(bars.get(i - 1).time())) {
                throw new IllegalArgumentException("candles must be strictly increasing in time (index " + i + ")");
            }
        }
    }

    public Instant from() {
        return bars.get(0).time();
    }

    public Instant to() {
        return bars.get(bars.size() - 1).time();
    }

    /** Candles between the first and the last that the source did not have. */
    public long missingBars() {
        return Duration.between(from(), to()).toSeconds() / granularity.toSeconds() + 1 - bars.size();
    }

    /** One {@code epochSecond,close} line per candle: what is hashed and what is stored, so a replay needs no network. */
    public String csv() {
        return bars.stream().map(b -> b.time().getEpochSecond() + "," + b.close().stripTrailingZeros().toPlainString())
                .collect(Collectors.joining("\n"));
    }

    public static Dataset parse(String source, String product, Duration granularity, String csv) {
        return new Dataset(source, product, granularity, csv.lines().map(l -> {
            int comma = l.indexOf(',');
            return new PriceBar(Instant.ofEpochSecond(Long.parseLong(l.substring(0, comma))), new BigDecimal(l.substring(comma + 1)));
        }).toList());
    }

    public String hash() {
        return sha256(source + "\n" + product + "\n" + granularity.toSeconds() + "\n" + csv());
    }

    public static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
