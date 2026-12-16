package io.lifeengine.cryptobot.trading.research.panel;

import io.lifeengine.cryptobot.trading.research.Statistics;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Decides which hypotheses of a campaign have an edge, counting the search that found them (CRYPTO-33), and that it keeps the capital (CRYPTO-34).
 *
 * <p>The edge is what is left after explaining a strategy with the basket it chooses from and with the most traded asset:
 * being invested while the market rises is not one. Its significance is measured against the best of <b>every variant ever
 * tried</b>, resampled together, so a thousand attempts need a better result than ten. Campaign {@code c} may spend
 * {@code 5 % / (c (c + 1))}; all the campaigns that will ever exist add up to 5 %.
 *
 * <p>The criteria of an edge were written before any strategy was run on real prices and have not moved. Those of risk were added, as
 * extra conditions, before campaign 3. Changing one needs another {@link #CRITERIA}.
 */
final class Selection {

    static final String ENGINE = "lab-2";
    static final String CRITERIA = "criteria-3";
    static final double PROCESS_ERROR = 0.05;
    static final double CAPITAL = 1_000;
    static final int START_ASSETS = 10;
    static final int BLOCK = 20;
    static final double MIN_NEIGHBOURS = 0.7;
    static final int MIN_EXITS = 30;
    // preservation of capital, asked for before campaign 3
    static final double MAX_DRAWDOWN = 20;
    static final double MAX_VOLATILITY = 15;
    /** Yearly return for each point of the worst fall. */
    static final double MIN_RETURN_TO_DRAWDOWN = 0.5;
    /** One-sided 5 %: the bar for the part of a model that its simple twin does not already earn. */
    static final double MIN_T_OVER_TWIN = 1.645;
    private static final int FOLDS = 6;
    private static final double YEAR = 365;

    record Check(String name, boolean passed, String measured) {}

    /** @param edge yearly return not explained by the market, percent */
    record Finding(String id, Strategy rule, String outcome, double edge, double t, double adjustedP, double nominalP, double deflatedSharpe,
            double yearly, double sharpe, double drawdown, double volatility, double basketYearly, double basketSharpe, double basketDrawdown, double exposure,
            double turnoverPerYear, double edgeAt100k, Map<String, Double> edgeByRegime, List<Check> checks) {}

    /**
     * One variant: its returns and the part the market does not explain.
     *
     * @param noise how much each day moved the estimated mean, the uncertainty of the two slopes included; it adds up to zero
     * @param error standard error of the mean
     */
    record Trial(PanelBacktest.Result run, double[] edge, double[] noise, double mean, double error) {
        double t() {
            return error < 1e-12 ? 0 : mean / error;
        }
    }

    /** Least squares of {@code y} on the basket and the most traded asset, over the first {@code n} days. */
    record Fit(double toBasket, double toLeader, double meanBasket, double meanLeader, double tiltBasket, double tiltLeader) {
        static Fit of(double[] y, double[] basket, double[] leader, int n) {
            double my = 0;
            double mb = 0;
            double ml = 0;
            for (int i = 0; i < n; i++) {
                my += y[i] / n;
                mb += basket[i] / n;
                ml += leader[i] / n;
            }
            double bb = 0;
            double ll = 0;
            double bl = 0;
            double yb = 0;
            double yl = 0;
            for (int i = 0; i < n; i++) {
                double b = basket[i] - mb;
                double l = leader[i] - ml;
                bb += b * b;
                ll += l * l;
                bl += b * l;
                yb += (y[i] - my) * b;
                yl += (y[i] - my) * l;
            }
            double determinant = bb * ll - bl * bl;
            if (determinant > 1e-6 * bb * ll) {
                return new Fit((yb * ll - yl * bl) / determinant, (yl * bb - yb * bl) / determinant, mb, ml,
                        n * (mb * ll - ml * bl) / determinant, n * (ml * bb - mb * bl) / determinant);
            }
            return bb == 0 ? new Fit(0, 0, mb, ml, 0, 0) : new Fit(yb / bb, 0, mb, ml, n * mb / bb, 0);
        }

        double edge(double y, double basket, double leader) {
            return y - toBasket * basket - toLeader * leader;
        }
    }

    private Selection() {}

    /** Enough for the smallest allowed chance to be something that can be counted. */
    static int resamples(int campaign) {
        return (int) Math.max(20_000, Math.ceil(20 / allowance(campaign)));
    }

    static double allowance(int campaign) {
        return PROCESS_ERROR / (campaign * (campaign + 1.0));
    }

    static Trial trial(Market m, Strategy rule, int start, int end, double capital, double costFactor) {
        return explain(PanelBacktest.run(m, rule, start, end, capital, costFactor), PanelBacktest.basket(m, rule.top(), start, end),
                PanelBacktest.basket(m, 1, start, end));
    }

    static Trial explain(PanelBacktest.Result run, double[] basket, double[] leader) {
        double[] y = run.returns();
        int n = y.length;
        Fit fit = Fit.of(y, basket, leader, n);
        double[] edge = new double[n];
        for (int i = 0; i < n; i++) {
            edge[i] = fit.edge(y[i], basket[i], leader[i]);
        }
        double mean = Statistics.mean(edge);
        double[] noise = new double[n];
        for (int i = 0; i < n; i++) {
            noise[i] = (edge[i] - mean) * (1 - fit.tiltBasket() * (basket[i] - fit.meanBasket()) - fit.tiltLeader() * (leader[i] - fit.meanLeader()));
        }
        double variance = 0;
        for (int lag = 0; lag <= BLOCK; lag++) { // Newey-West: days near each other are not independent
            double c = 0;
            for (int i = lag; i < n; i++) {
                c += noise[i] * noise[i - lag];
            }
            variance += (lag == 0 ? 1 : 2 * (1 - lag / (BLOCK + 1.0))) * c / n;
        }
        return new Trial(run, edge, noise, mean, Math.sqrt(Math.max(0, variance) / n));
    }

    /**
     * For each resample of the days, the same days for every trial and with no edge left in any, the best t of all of them.
     * Sorted. How often it passes a real t is the chance that luck and this much searching made it.
     */
    static double[] bestOfLuck(List<Trial> trials, int resamples, long seed) {
        int n = trials.get(0).edge().length;
        List<double[]> sums = new ArrayList<>();
        for (Trial x : trials) {
            if (x.error() < 1e-12) {
                continue;
            }
            double[] sum = new double[n + BLOCK + 1];
            for (int i = 0; i < n + BLOCK; i++) {
                sum[i + 1] = sum[i] + x.noise()[i % n] / (n * x.error());
            }
            sums.add(sum);
        }
        Random random = new Random(seed);
        double[] best = new double[resamples];
        int[] from = new int[n / BLOCK];
        double scale = (double) n / (from.length * BLOCK);
        for (int s = 0; s < resamples; s++) {
            for (int i = 0; i < from.length; i++) {
                from[i] = random.nextInt(n);
            }
            double max = 0;
            for (double[] sum : sums) {
                double t = 0;
                for (int f : from) {
                    t += sum[f + BLOCK] - sum[f];
                }
                max = Math.max(max, t * scale);
            }
            best[s] = max;
        }
        Arrays.sort(best);
        return best;
    }

    static double chance(double[] best, double t) {
        int lo = 0;
        int hi = best.length;
        while (lo < hi) {
            int mid = (lo + hi) / 2;
            if (best[mid] < t) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return (best.length - lo + 1.0) / (best.length + 1.0);
    }

    /** @param before every trial of the earlier campaigns, so this one pays for them */
    static List<Finding> campaign(Market m, Map<String, Strategy> hypotheses, Map<String, String> twins, List<Trial> before, int campaign, int start, int end, long seed) {
        Map<String, List<Trial>> families = new LinkedHashMap<>();
        hypotheses.forEach((id, rule) -> families.put(id, rule.family().stream().map(r -> trial(m, r, start, end, CAPITAL, 1)).toList()));
        return campaign(m, hypotheses, families, twins, before, campaign, start, end, 1, resamples(campaign), seed);
    }

    static List<Finding> campaign(Market m, Map<String, Strategy> hypotheses, Map<String, List<Trial>> families, Map<String, String> twins, List<Trial> before, int campaign,
            int start, int end, double costFactor, int resamples, long seed) {
        List<Trial> all = new ArrayList<>(before);
        families.values().forEach(all::addAll);
        double[] luck = bestOfLuck(all, resamples, seed);
        double variance = Statistics.variance(all.stream().mapToDouble(x -> Statistics.sharpe(x.edge())).toArray());
        List<Finding> out = new ArrayList<>();
        hypotheses.forEach((id, rule) -> out.add(judge(m, id, rule, families.get(id), twins.containsKey(id) ? families.get(twins.get(id)).get(0) : null, luck, all.size(), variance, allowance(campaign), start, end, costFactor)));
        return out;
    }

    private static Finding judge(Market m, String id, Strategy rule, List<Trial> family, Trial twin, double[] luck, int trials, double variance, double allowance,
            int start, int end, double costFactor) {
        Trial x = family.get(0);
        double[] basket = PanelBacktest.basket(m, rule.top(), start, end);
        double p = chance(luck, x.t());
        Trial dear = trial(m, rule, start, end, CAPITAL, 2 * costFactor);
        long agree = family.stream().filter(f -> f.mean() > 0).count();
        double forward = walkForward(family, basket, PanelBacktest.basket(m, 1, start, end));
        double withoutBest = withoutBestYear(x.edge());
        double drawdown = drawdown(x.run().returns());
        double basketDrawdown = drawdown(basket);
        double yearly = yearly(x.run().returns());
        boolean clean = lookAheadFree(m, rule, start, end, costFactor, x.run());
        double volatility = round(100 * Math.sqrt(YEAR * Statistics.variance(x.run().returns())));
        List<Check> checks = new ArrayList<>(List.of(
                new Check("no look-ahead", clean, String.valueOf(clean)),
                new Check("edge beats the luck of " + trials + " trials", p <= allowance, "p=" + round(p) + ", allowed " + round(allowance)),
                new Check("makes money after costs", yearly > 0, yearly + " % a year"),
                new Check("edge survives double cost", dear.mean() > 0, percent(dear.mean()) + " %"),
                new Check("neighbours agree", family.size() > 1 && agree >= MIN_NEIGHBOURS * family.size(), agree + " of " + family.size()),
                new Check("edge when numbers are chosen with the past", forward > 0, percent(forward) + " %"),
                new Check("edge without its best year", withoutBest > 0, percent(withoutBest) + " %"),
                new Check("falls less than the basket", drawdown < basketDrawdown, drawdown + " % against " + basketDrawdown + " %"),
                new Check("enough closed positions", x.run().exits() >= MIN_EXITS, String.valueOf(x.run().exits())),
                new Check("never falls more than " + MAX_DRAWDOWN + " %", drawdown <= MAX_DRAWDOWN, drawdown + " %"),
                new Check("volatility under " + MAX_VOLATILITY + " % a year", volatility <= MAX_VOLATILITY, volatility + " %"),
                new Check("return pays for the falls", yearly >= MIN_RETURN_TO_DRAWDOWN * drawdown, yearly + " % a year for a fall of " + drawdown + " %")));
        if (twin != null) {
            double t = explain(x.run(), twin.run().returns(), PanelBacktest.basket(m, 1, start, end)).t();
            checks.add(new Check("adds to its simple twin", t >= MIN_T_OVER_TWIN, "t=" + round(t)));
        }
        return new Finding(id, rule, checks.stream().allMatch(Check::passed) ? "HOLDOUT_CANDIDATE" : "REJECTED", percent(x.mean()), round(x.t()), round(p),
                round(1 - Statistics.normalCdf(x.t())), round(Statistics.deflatedSharpe(Statistics.shape(x.edge()), trials, variance)), yearly,
                sharpe(x.run().returns()), drawdown, volatility, yearly(basket), sharpe(basket), basketDrawdown, round(Statistics.mean(x.run().exposure())),
                round(x.run().turnover() / (x.edge().length / YEAR)), percent(trial(m, rule, start, end, 100_000, 1).mean()),
                regimes(m, x.edge(), start), checks);
    }

    record Confirmation(String outcome, double edge, double t, double yearly, double basketYearly, double drawdown, double basketDrawdown, int exits,
            List<Check> checks) {}

    /**
     * The reserved days. They are too few to prove an edge alone, so they only confirm one that the research days already showed:
     * same direction, after costs, also at double cost, and falling less than the basket.
     */
    static Confirmation confirm(Market m, Strategy rule, int start, int end) {
        Trial x = trial(m, rule, start, end, CAPITAL, 1);
        double[] basket = PanelBacktest.basket(m, rule.top(), start, end);
        double dear = trial(m, rule, start, end, CAPITAL, 2).mean();
        double yearly = yearly(x.run().returns());
        double drawdown = drawdown(x.run().returns());
        List<Check> checks = List.of(
                new Check("edge in days nobody used", x.mean() > 0, percent(x.mean()) + " %"),
                new Check("edge survives double cost", dear > 0, percent(dear) + " %"),
                new Check("makes money after costs", yearly > 0, yearly + " % a year"),
                new Check("falls less than the basket", drawdown < drawdown(basket), drawdown + " % against " + drawdown(basket) + " %"),
                new Check("never falls more than " + MAX_DRAWDOWN + " %", drawdown <= MAX_DRAWDOWN, drawdown + " %"));
        return new Confirmation(checks.stream().allMatch(Check::passed) ? "PAPER_CANDIDATE" : "REJECTED", percent(x.mean()), round(x.t()), yearly,
                yearly(basket), drawdown, drawdown(basket), x.run().exits(), checks);
    }

    /** Decisions before a day must not change when everything from that day on does. */
    static boolean lookAheadFree(Market m, Strategy rule, int start, int end, double costFactor, PanelBacktest.Result original) {
        for (int quarter = 1; quarter < 4; quarter++) {
            int cut = start + (end - start) * quarter / 4;
            double[] other = PanelBacktest.run(m.altered(cut), rule, start, cut - 1, CAPITAL, costFactor).returns();
            if (!Arrays.equals(other, Arrays.copyOf(original.returns(), other.length))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Mean edge of living each sixth of the last 60 % with the variant that was best until then. What the market explains is also
     * measured with the days until then.
     */
    static double walkForward(List<Trial> family, double[] basket, double[] leader) {
        int n = basket.length;
        int first = (int) (n * 0.4);
        double sum = 0;
        for (int f = 0; f < FOLDS; f++) {
            int from = first + (n - first) * f / FOLDS;
            int to = first + (n - first) * (f + 1) / FOLDS;
            double[] best = null;
            Fit chosen = null;
            double score = 0;
            for (Trial x : family) {
                double[] y = x.run().returns();
                Fit fit = Fit.of(y, basket, leader, from);
                double[] past = new double[from];
                for (int i = 0; i < from; i++) {
                    past[i] = fit.edge(y[i], basket[i], leader[i]);
                }
                double s = Statistics.sharpe(past);
                if (best == null || s > score) {
                    best = y;
                    chosen = fit;
                    score = s;
                }
            }
            for (int i = from; i < to; i++) {
                sum += chosen.edge(best[i], basket[i], leader[i]);
            }
        }
        return sum / (n - first);
    }

    static double withoutBestYear(double[] edge) {
        int year = (int) YEAR;
        double total = Arrays.stream(edge).sum();
        double best = 0;
        for (int from = 0; from < edge.length; from += year) {
            best = Math.max(best, Arrays.stream(edge, from, Math.min(edge.length, from + year)).sum());
        }
        return (total - best) / Math.max(1, edge.length - year);
    }

    /** Yearly edge while the twenty most traded had risen, fallen or neither by 20 % in the previous 90 days. */
    private static Map<String, Double> regimes(Market m, double[] edge, int start) {
        double[] market = PanelBacktest.basket(m, Market.UNIVERSE, start, start + edge.length);
        Map<String, double[]> sums = new LinkedHashMap<>();
        for (String k : new String[] {"rising", "falling", "flat"}) {
            sums.put(k, new double[2]);
        }
        for (int i = 90; i < edge.length; i++) {
            double before = Statistics.total(Arrays.copyOfRange(market, i - 90, i));
            double[] s = sums.get(before > 0.2 ? "rising" : before < -0.2 ? "falling" : "flat");
            s[0] += edge[i];
            s[1]++;
        }
        Map<String, Double> out = new LinkedHashMap<>();
        sums.forEach((k, s) -> out.put(k, percent(s[0] / Math.max(1, s[1]))));
        return out;
    }

    static double drawdown(double[] r) {
        double value = 1;
        double top = 1;
        double worst = 0;
        for (double x : r) {
            value *= 1 + x;
            top = Math.max(top, value);
            worst = Math.max(worst, 1 - value / top);
        }
        return round(100 * worst);
    }

    static double yearly(double[] r) {
        return round(100 * (Math.pow(Math.max(0, 1 + Statistics.total(r)), YEAR / r.length) - 1));
    }

    static double sharpe(double[] r) {
        return round(Statistics.sharpe(r) * Math.sqrt(YEAR));
    }

    /** Mean per day to percent per year, without compounding. */
    static double percent(double daily) {
        return round(100 * YEAR * daily);
    }

    static double round(double x) {
        return Math.round(x * 1e4) / 1e4;
    }

    static int index(Market m, String date) {
        return m.index(LocalDate.parse(date));
    }
}
