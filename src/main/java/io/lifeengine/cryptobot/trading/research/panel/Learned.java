package io.lifeengine.cryptobot.trading.research.panel;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Holds the assets a model expects to do best over the next {@code horizon} days. The model is fitted on the first day of each quarter
 * with the weeks whose result was already known, and needs a year of them: until then, cash. EQUAL does not learn: it is the plain
 * average of the four price features, what RIDGE (linear) and TREES (boosted, pairs of features) have to improve on.
 *
 * <p>Features and results are places in the ranking of that day, from -0.5 to 0.5, so no single jump decides a fit.
 *
 * @param strength RIDGE: penalty, as a share of the variance of a feature; TREES: how much of each tree is kept; EQUAL: 0
 */
record Learned(Model model, int hold, int top, int horizon, double strength) implements Strategy {

    enum Model { EQUAL, RIDGE, TREES }

    static final int FEATURES = 7;
    private static final int PRICE_FEATURES = 4;
    private static final int MIN_WEEKS = 52;
    private static final int TREES = 60;
    private static final int CUTS = 9;
    private static final int MIN_LEAF = 100;

    record Day(int t, int[] assets, double[][] features) {}

    record Sample(double[] features, double result) {}

    record Tree(int feature, double cut, int[] childFeature, double[] childCut, double[] value) {
        double of(double[] x) {
            int side = x[feature] > cut ? 1 : 0;
            return value[2 * side + (x[childFeature[side]] > childCut[side] ? 1 : 0)];
        }
    }

    private record FitKey(Model model, int top, int horizon, double strength, int day) {}

    private record DayKey(int top, int day) {}

    Learned {
        if (hold < 1 || hold >= top || top > Market.UNIVERSE || horizon < 2 || horizon > 30 || strength < 0) {
            throw new IllegalArgumentException("not a valid model");
        }
    }

    @Override
    public int rebalance() {
        return 7;
    }

    @Override
    public int parts() {
        return 1;
    }

    @Override
    public void target(Market m, int t, boolean[][] on, double[] weights) {
        Arrays.fill(weights, 0);
        Object fit = fit(m, quarter(m, t));
        Day day = day(m, t);
        if (fit == null || day.assets().length <= hold) {
            return;
        }
        Integer[] order = new Integer[day.assets().length];
        double[] score = new double[order.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
            score[i] = score(fit, day.features()[i]);
        }
        Arrays.sort(order, (x, y) -> Double.compare(score[y], score[x]));
        for (int k = 0; k < hold; k++) {
            if (score[order[k]] > 0) {
                weights[day.assets()[order[k]]] = 1.0 / hold;
            }
        }
    }

    private static int quarter(Market m, int t) {
        LocalDate d = m.date(t);
        return Math.max(0, m.index(LocalDate.of(d.getYear(), (d.getMonthValue() - 1) / 3 * 3 + 1, 1)));
    }

    private Day day(Market m, int t) {
        return (Day) m.memo.computeIfAbsent(new DayKey(top, t), k -> measure(m, t));
    }

    private Day measure(Market m, int t) {
        int[] assets = Arrays.stream(m.members[t]).limit(top).filter(a -> m.last[a] >= t && m.first[a] <= t - 200).toArray();
        double[][] x = new double[assets.length][FEATURES];
        for (int i = 0; i < assets.length; i++) {
            int a = assets[i];
            double[] c = m.close[a];
            double v = Math.max(1e-4, m.deviation(a, t, 30));
            double high = 0;
            for (int d = t - 89; d <= t; d++) {
                high = Math.max(high, c[d]);
            }
            x[i] = new double[] {(c[t] / c[t - 7] - 1) / v, (c[t] / c[t - 30] - 1) / v, (c[t] / c[t - 90] - 1) / v,
                (c[t] / ((m.sumClose[a][t + 1] - m.sumClose[a][t - 199]) / 200) - 1) / v, v / Math.max(1e-4, m.deviation(a, t, 90)),
                (m.sumVolume[a][t + 1] - m.sumVolume[a][t - 6]) / Math.max(1, m.sumVolume[a][t + 1] - m.sumVolume[a][t - 89]), c[t] / high};
        }
        for (int f = 0; f < FEATURES; f++) {
            double[] column = new double[x.length];
            for (int i = 0; i < x.length; i++) {
                column[i] = x[i][f];
            }
            double[] place = places(column);
            for (int i = 0; i < x.length; i++) {
                x[i][f] = place[i];
            }
        }
        return new Day(t, assets, x);
    }

    /** From -0.5 for the lowest to 0.5 for the highest; equal values share the middle of their places. */
    static double[] places(double[] x) {
        double[] out = new double[x.length];
        for (int i = 0; i < x.length; i++) {
            int below = 0;
            int same = 0;
            for (double y : x) {
                below += y < x[i] ? 1 : 0;
                same += y == x[i] ? 1 : 0;
            }
            out[i] = x.length == 1 ? 0 : (below + (same - 1) / 2.0) / (x.length - 1) - 0.5;
        }
        return out;
    }

    /** The weeks whose result was known at the close of day {@code until}. */
    List<Sample> samples(Market m, int until) {
        List<Sample> out = new ArrayList<>();
        for (int t = Math.toIntExact(Math.floorMod(-m.firstDay, 7L)); t + horizon <= until; t += 7) {
            Day day = m.members[t].length < Selection.START_ASSETS ? null : day(m, t);
            if (day == null || day.assets().length < 2) {
                continue;
            }
            double[] result = new double[day.assets().length];
            for (int i = 0; i < result.length; i++) {
                int a = day.assets()[i];
                int end = Math.min(t + horizon, m.last[a]);
                double value = m.close[a][end] / m.close[a][t] * (end < t + horizon ? 1 - PanelBacktest.DELISTING_LOSS : 1);
                result[i] = (value - 1) / Math.max(1e-4, m.deviation(a, t, 30));
            }
            double[] place = places(result);
            for (int i = 0; i < place.length; i++) {
                out.add(new Sample(day.features()[i], place[i]));
            }
        }
        return out;
    }

    private static final Object NOTHING = new Object();

    /** Null while there is not a year of known weeks. */
    private Object fit(Market m, int until) {
        Object x = m.memo.get(new FitKey(model, top, horizon, strength, until));
        if (x == null) {
            x = NOTHING;
            int weeks = 0;
            for (int t = Math.toIntExact(Math.floorMod(-m.firstDay, 7L)); t + horizon <= until; t += 7) {
                weeks += m.members[t].length >= Selection.START_ASSETS ? 1 : 0;
            }
            if (weeks >= MIN_WEEKS) {
                x = switch (model) {
                    case EQUAL -> new double[] {0.25, 0.25, 0.25, 0.25, 0, 0, 0};
                    case RIDGE -> ridge(samples(m, until), strength);
                    case TREES -> trees(samples(m, until), strength);
                };
            }
            m.memo.put(new FitKey(model, top, horizon, strength, until), x);
        }
        return x == NOTHING ? null : x;
    }

    private static double score(Object fit, double[] x) {
        double y = 0;
        if (fit instanceof double[] slope) {
            for (int f = 0; f < FEATURES; f++) {
                y += slope[f] * x[f];
            }
        } else {
            for (Object tree : (List<?>) fit) {
                y += ((Tree) tree).of(x);
            }
        }
        return y;
    }

    static double[] ridge(List<Sample> samples, double penalty) {
        double[][] a = new double[FEATURES][FEATURES + 1];
        for (Sample s : samples) {
            for (int i = 0; i < FEATURES; i++) {
                for (int j = 0; j < FEATURES; j++) {
                    a[i][j] += s.features()[i] * s.features()[j];
                }
                a[i][FEATURES] += s.features()[i] * s.result();
            }
        }
        for (int i = 0; i < FEATURES; i++) {
            a[i][i] += penalty * samples.size() / 12;
        }
        for (int i = 0; i < FEATURES; i++) { // the penalty keeps every pivot away from zero
            for (int r = 0; r < FEATURES; r++) {
                double k = r == i ? 0 : a[r][i] / a[i][i];
                for (int j = i; k != 0 && j <= FEATURES; j++) {
                    a[r][j] -= k * a[i][j];
                }
            }
        }
        double[] out = new double[FEATURES];
        for (int i = 0; i < FEATURES; i++) {
            out[i] = a[i][FEATURES] / a[i][i];
        }
        return out;
    }

    static List<Tree> trees(List<Sample> samples, double kept) {
        double[] left = samples.stream().mapToDouble(Sample::result).toArray();
        List<Tree> out = new ArrayList<>();
        for (int k = 0; k < TREES; k++) {
            double[] root = split(samples, left, -1, 0, 0);
            if (root == null) {
                break;
            }
            int[] feature = new int[2];
            double[] cut = new double[2];
            double[] value = new double[4];
            for (int side = 0; side < 2; side++) {
                double[] child = split(samples, left, (int) root[0], root[1], side);
                feature[side] = child == null ? 0 : (int) child[0];
                cut[side] = child == null ? 1 : child[1];
                value[2 * side] = kept * (child == null ? root[2 + side] : child[2]);
                value[2 * side + 1] = kept * (child == null ? root[2 + side] : child[3]);
            }
            Tree tree = new Tree((int) root[0], root[1], feature, cut, value);
            out.add(tree);
            for (int i = 0; i < left.length; i++) {
                left[i] -= tree.of(samples.get(i).features());
            }
        }
        return out;
    }

    /** {feature, cut, mean below, mean above} of the cut that explains most, among the samples on one side of the parent; null if none. */
    private static double[] split(List<Sample> samples, double[] left, int parent, double parentCut, int side) {
        double[][] sum = new double[FEATURES][CUTS + 1];
        int[][] count = new int[FEATURES][CUTS + 1];
        for (int i = 0; i < left.length; i++) {
            double[] x = samples.get(i).features();
            if (parent >= 0 && (x[parent] > parentCut ? 1 : 0) != side) {
                continue;
            }
            for (int f = 0; f < FEATURES; f++) {
                int bin = 0;
                while (bin < CUTS && x[f] > cut(bin)) {
                    bin++;
                }
                sum[f][bin] += left[i];
                count[f][bin]++;
            }
        }
        double[] best = null;
        double most = 0;
        for (int f = 0; f < FEATURES; f++) {
            double all = Arrays.stream(sum[f]).sum();
            int n = Arrays.stream(count[f]).sum();
            double below = 0;
            int under = 0;
            for (int bin = 0; bin < CUTS; bin++) {
                below += sum[f][bin];
                under += count[f][bin];
                if (under < MIN_LEAF || n - under < MIN_LEAF) {
                    continue;
                }
                double gain = below * below / under + (all - below) * (all - below) / (n - under) - all * all / n;
                if (gain > most) {
                    most = gain;
                    best = new double[] {f, cut(bin), below / under, (all - below) / (n - under)};
                }
            }
        }
        return best;
    }

    private static double cut(int bin) {
        return (bin + 1.0) / (CUTS + 1) - 0.5;
    }

    @Override
    public List<Strategy> family() {
        LinkedHashSet<Strategy> out = new LinkedHashSet<>();
        out.add(this);
        for (int h : new int[] {hold - 1, hold + 1}) {
            if (h >= 1 && h < top) {
                out.add(new Learned(model, h, top, horizon, strength));
            }
        }
        if (model != Model.EQUAL) {
            for (int h : new int[] {Math.max(2, (int) Math.round(horizon * 0.7)), (int) Math.round(horizon * 1.4)}) {
                out.add(new Learned(model, hold, top, h, strength));
            }
            for (double x : new double[] {0.5, 2}) {
                out.add(new Learned(model, hold, top, horizon, strength * x));
            }
        }
        return new ArrayList<>(out);
    }
}
