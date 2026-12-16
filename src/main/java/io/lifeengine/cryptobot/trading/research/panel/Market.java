package io.lifeengine.cryptobot.trading.research.panel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * Daily candles of many assets on one calendar, and which of them could be chosen on each day (CRYPTO-33). The universe is
 * computed here from the candles before the month starts; it is never read from a file, so it can be compared with one.
 */
public final class Market {

    static final int UNIVERSE = 20;
    static final int HISTORY = 200;
    static final int VOLUME_DAYS = 30;
    static final double MIN_VOLUME = 1_000_000;
    /** A silence is a suspension until it lasts longer than this. On the day it starts nobody knows which of the two it is. */
    static final int SUSPENSION = 7;

    final String[] assets;
    /** Epoch day of index 0. */
    final long firstDay;
    final int days;
    /** [asset][day]; a day without a candle carries the last close, has no open and no volume. */
    final double[][] open;
    final double[][] close;
    final double[][] volume;
    final int[] first;
    /** Last day on which the asset may still come back: {@link #SUSPENSION} days after its last candle. */
    final int[] last;
    /** [day] assets that can be held, most traded first; the array is shared by the days of a month. */
    final int[][] members;
    // running sums, so that a rule does not read its whole window again every day
    final double[][] sumClose;
    final double[][] sumReturn;
    final double[][] sumSquare;
    final double[][] sumGain;
    final double[][] sumVolume;
    /** What a learning strategy already worked out from this market, so that its neighbours do not do it again. */
    final Map<Object, Object> memo = new ConcurrentHashMap<>();

    Market(String[] assets, long firstDay, double[][] open, double[][] close, double[][] volume) {
        this.assets = assets;
        this.firstDay = firstDay;
        this.days = close[0].length;
        this.open = open;
        this.close = close;
        this.volume = volume;
        int n = assets.length;
        first = new int[n];
        last = new int[n];
        sumClose = new double[n][days + 1];
        sumReturn = new double[n][days + 1];
        sumSquare = new double[n][days + 1];
        sumGain = new double[n][days + 1];
        sumVolume = new double[n][days + 1];
        for (int a = 0; a < n; a++) {
            first[a] = days;
            last[a] = -1;
            for (int t = 0; t < days; t++) {
                if (!Double.isNaN(close[a][t])) {
                    first[a] = Math.min(first[a], t);
                    last[a] = t + SUSPENSION;
                }
            }
            for (int t = 0; t < days; t++) {
                boolean alive = t >= first[a] && t <= last[a];
                if (alive && Double.isNaN(close[a][t])) {
                    close[a][t] = close[a][t - 1];
                }
                double r = alive && t > first[a] ? close[a][t] / close[a][t - 1] - 1 : 0;
                sumClose[a][t + 1] = sumClose[a][t] + (alive ? close[a][t] : 0);
                sumReturn[a][t + 1] = sumReturn[a][t] + r;
                sumSquare[a][t + 1] = sumSquare[a][t] + r * r;
                sumGain[a][t + 1] = sumGain[a][t] + Math.max(0, r);
                sumVolume[a][t + 1] = sumVolume[a][t] + (volume[a][t] > 0 ? volume[a][t] : 0);
            }
        }
        members = universe();
    }

    private int[][] universe() {
        int[][] out = new int[days][];
        int[] current = new int[0];
        for (int t = 0; t < days; t++) {
            if (LocalDate.ofEpochDay(firstDay + t).getDayOfMonth() == 1) {
                current = eligible(t);
            }
            out[t] = current;
        }
        return out;
    }

    /** Reads only candles before {@code t}. */
    private int[] eligible(int t) {
        record Ranked(int asset, double volume) {}
        List<Ranked> ranked = new ArrayList<>();
        for (int a = 0; a < assets.length; a++) {
            if (t < HISTORY || first[a] > t - HISTORY) {
                continue;
            }
            boolean complete = true;
            for (int i = t - HISTORY; i < t && complete; i++) {
                complete = volume[a][i] > 0;
            }
            if (complete) {
                double[] recent = Arrays.copyOfRange(volume[a], t - VOLUME_DAYS, t);
                Arrays.sort(recent);
                double median = (recent[VOLUME_DAYS / 2 - 1] + recent[VOLUME_DAYS / 2]) / 2;
                if (median >= MIN_VOLUME) {
                    ranked.add(new Ranked(a, median));
                }
            }
        }
        ranked.sort(Comparator.comparingDouble((Ranked r) -> -r.volume()).thenComparing(r -> assets[r.asset()]));
        return ranked.stream().limit(UNIVERSE).mapToInt(Ranked::asset).toArray();
    }

    LocalDate date(int t) {
        return LocalDate.ofEpochDay(firstDay + t);
    }

    int index(LocalDate date) {
        return (int) (date.toEpochDay() - firstDay);
    }

    /** First day with at least {@code size} assets to choose from. */
    int firstDayWith(int size) {
        for (int t = 0; t < days; t++) {
            if (members[t].length >= size) {
                return t;
            }
        }
        throw new IllegalArgumentException("the universe never reaches " + size + " assets");
    }

    /** {@code close[t] / close[t - 1] - 1}; an asset given up for dead is sold at a loss. */
    double dailyReturn(int a, int t) {
        return t > last[a] ? -PanelBacktest.DELISTING_LOSS : close[a][t] / close[a][t - 1] - 1;
    }

    /** Standard deviation of the last {@code n} daily returns, the one of day {@code t} included. */
    double deviation(int a, int t, int n) {
        double mean = (sumReturn[a][t + 1] - sumReturn[a][t + 1 - n]) / n;
        double square = (sumSquare[a][t + 1] - sumSquare[a][t + 1 - n]) / n;
        return Math.sqrt(Math.max(0, square - mean * mean));
    }

    /** The same market with everything from day {@code cut} replaced by something else. */
    Market altered(int cut) {
        double[][] o = copy(open);
        double[][] c = copy(close);
        double[][] v = copy(volume);
        for (int a = 0; a < assets.length; a++) {
            for (int t = 0; t < days; t++) {
                c[a][t] = Double.isNaN(o[a][t]) ? Double.NaN : c[a][t]; // a repeated close is not a candle
            }
            for (int t = cut; t < days; t++) {
                double factor = (a + t) % 2 == 0 ? 3 : 0.4;
                o[a][t] *= factor;
                c[a][t] *= factor;
                v[a][t] *= a % 3 + 0.5;
            }
        }
        return new Market(assets, firstDay, o, c, v);
    }

    private static double[][] copy(double[][] x) {
        return Arrays.stream(x).map(double[]::clone).toArray(double[][]::new);
    }

    /** Reads {@code asset,epochSecond,open,high,low,close,quoteVolume} lines, one file after the other. */
    static Market read(Path... files) {
        Map<String, TreeMap<Integer, double[]>> rows = new TreeMap<>();
        for (Path file : files) {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8))) {
                for (String line = in.readLine(); line != null; line = in.readLine()) {
                    String[] f = line.split(",");
                    int day = Math.toIntExact(Long.parseLong(f[1]) / 86_400);
                    if (rows.computeIfAbsent(f[0], k -> new TreeMap<>())
                            .put(day, new double[] {Double.parseDouble(f[2]), Double.parseDouble(f[5]), Double.parseDouble(f[6])}) != null) {
                        throw new IllegalArgumentException("two candles for " + f[0] + " on " + LocalDate.ofEpochDay(day));
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        int from = rows.values().stream().mapToInt(TreeMap::firstKey).min().orElseThrow();
        int to = rows.values().stream().mapToInt(TreeMap::lastKey).max().orElseThrow();
        int n = rows.size();
        double[][][] x = new double[3][n][to - from + 1];
        for (double[][] field : x) {
            for (double[] asset : field) {
                Arrays.fill(asset, Double.NaN);
            }
        }
        int a = 0;
        for (TreeMap<Integer, double[]> candles : rows.values()) {
            for (Map.Entry<Integer, double[]> c : candles.entrySet()) {
                for (int k = 0; k < 3; k++) {
                    x[k][a][c.getKey() - from] = c.getValue()[k];
                }
            }
            a++;
        }
        return new Market(rows.keySet().toArray(String[]::new), from, x[0], x[1], x[2]);
    }
}
