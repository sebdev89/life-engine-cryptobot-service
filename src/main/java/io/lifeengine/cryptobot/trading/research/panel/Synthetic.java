package io.lifeengine.cryptobot.trading.research.panel;

import java.time.LocalDate;
import java.util.Random;

/**
 * Invented markets in which the truth is known: crashes, calm and wild months, coins that appear and die, one factor that moves
 * them all, and an edge only if one is planted. They are what certifies the laboratory.
 */
final class Synthetic {

    private static final int ASSETS = 30;

    private Synthetic() {}

    /**
     * @param premium yearly reward of the market per unit of variance; 0 makes every price unpredictable and worthless to hold
     * @param momentum daily return added to what rose over the last 90 days and taken from what fell. The planted edge
     */
    static Market market(long seed, int days, double premium, double momentum) {
        Random r = new Random(seed);
        double[][] open = new double[ASSETS][days];
        double[][] close = new double[ASSETS][days];
        double[][] volume = new double[ASSETS][days];
        double[] wild = new double[days];
        double[] market = new double[days];
        double level = 0;
        for (int t = 0; t < days; t++) {
            level = 0.97 * level + 0.12 * r.nextGaussian();
            wild[t] = 0.03 * Math.exp(level - 0.12);
            market[t] = wild[t] * fat(r) + premium * wild[t] * wild[t];
        }
        for (int a = 0; a < ASSETS; a++) {
            double beta = a == 0 ? 1 : 0.8 + 0.6 * r.nextDouble();
            double own = a == 0 ? 0.004 : 0.02 + 0.02 * r.nextDouble();
            int born = a < 15 ? 0 : r.nextInt(days / 2);
            int dies = a < 8 || r.nextDouble() < 0.7 ? days : born + 300 + r.nextInt(days);
            double size = Math.exp(21 - 0.15 * a + 0.5 * r.nextGaussian());
            double drift = 0;
            for (int t = 0; t < days; t++) {
                double x = beta * market[t] + own * wild[t] / 0.03 * fat(r);
                double gap = 0.001 * r.nextGaussian();
                double busy = Math.exp(0.4 * r.nextGaussian());
                drift = 0.98 * drift + 0.06 * r.nextGaussian();
                if (t < born || t >= dies) {
                    open[a][t] = close[a][t] = volume[a][t] = Double.NaN;
                    continue;
                }
                double before = t == born ? 100 : close[a][t - 1];
                double planted = momentum == 0 || t - 91 < born ? 0 : close[a][t - 1] > close[a][t - 91] ? momentum : -momentum;
                open[a][t] = before * (1 + gap);
                close[a][t] = before * (1 + Math.clamp(x + planted, -0.9, 3));
                volume[a][t] = size * Math.exp(drift) * busy;
            }
        }
        String[] names = new String[ASSETS];
        for (int a = 0; a < ASSETS; a++) {
            names[a] = "S" + (a + 10);
        }
        return new Market(names, LocalDate.of(2018, 6, 1).toEpochDay(), open, close, volume);
    }

    /**
     * Real days in a random order: real crashes and real correlation between coins, and no day that says anything about the next.
     * Only the assets alive in the whole window, which is cut in pieces of {@code piece} days.
     */
    static Market shuffled(Market real, int from, int to, int piece, long seed) {
        int[] assets = java.util.stream.IntStream.range(0, real.assets.length).filter(a -> real.first[a] < from && real.last[a] >= to)
                .filter(a -> (real.sumVolume[a][to] - real.sumVolume[a][from]) / (to - from) > 5_000_000).toArray();
        Random r = new Random(seed);
        int days = to - from;
        double[][] open = new double[assets.length][days];
        double[][] close = new double[assets.length][days];
        double[][] volume = new double[assets.length][days];
        int source = 0;
        for (int t = 0; t < days; t++) {
            source = t % piece == 0 ? from + r.nextInt(days) : source + 1 < to ? source + 1 : from;
            for (int i = 0; i < assets.length; i++) {
                int a = assets[i];
                double before = t == 0 ? 100 : close[i][t - 1];
                double gap = Double.isNaN(real.open[a][source]) ? 1 : real.open[a][source] / real.close[a][source - 1];
                open[i][t] = before * gap;
                close[i][t] = before * real.close[a][source] / real.close[a][source - 1];
                volume[i][t] = Math.max(1, real.volume[a][from + t]);
            }
        }
        String[] names = java.util.Arrays.stream(assets).mapToObj(a -> real.assets[a]).toArray(String[]::new);
        return new Market(names, real.firstDay + from, open, close, volume);
    }

    /** Student t with 4 degrees of freedom, scaled to variance 1: days of 5 and 6 deviations do happen. */
    private static double fat(Random r) {
        double chi = 0;
        for (int i = 0; i < 4; i++) {
            double g = r.nextGaussian();
            chi += g * g;
        }
        return r.nextGaussian() / Math.sqrt(chi / 4) / Math.sqrt(2);
    }
}
