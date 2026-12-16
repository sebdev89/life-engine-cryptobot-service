package io.lifeengine.cryptobot.trading.research;

import java.util.ArrayList;
import java.util.List;

/**
 * Whether a strategy earned a place in paper trading. {@code PAPER_CANDIDATE} is the best it can say: nothing here
 * allows an order, and no code that can place one reads it. The criteria were written before running the first study;
 * changing one needs another {@link #CRITERIA} name.
 */
public record Verdict(String strategyRef, String outcome, double deflatedSharpe, double adjustedTimingP, List<Check> checks) {

    public static final String CRITERIA = "criteria-1";
    static final double SIGNIFICANCE = 0.05;
    static final double MAX_OVERFITTING = 0.2;
    static final double MIN_NEIGHBOURS = 0.7;
    static final int MIN_ROUND_TRIPS = 20;

    public record Check(String name, boolean passed, String measured) {}

    /**
     * @param trials every variant ever tried on this market, winners and losers
     * @param hypotheses every strategy ever tried on this market
     */
    public static List<Verdict> of(List<Experiment> experiments, long missingBars, int trials, int hypotheses) {
        double[] sharpes = experiments.stream().flatMap(e -> e.dailySharpes().stream()).mapToDouble(Double::doubleValue).toArray();
        double variance = Statistics.variance(sharpes);
        double[] adjusted = Statistics.holm(experiments.stream().mapToDouble(Experiment::timingP).toArray(), hypotheses);
        List<Verdict> out = new ArrayList<>();
        for (int i = 0; i < experiments.size(); i++) {
            Experiment e = experiments.get(i);
            double dsr = Laboratory.round(Statistics.deflatedSharpe(e.returns(), trials, variance));
            double p = Laboratory.round(adjusted[i]);
            Experiment.Neighbours nb = e.neighbours();
            Experiment.Forward wf = e.walkForward();
            List<Check> checks = List.of(
                    new Check("no look-ahead", e.lookAheadFree(), String.valueOf(e.lookAheadFree())),
                    new Check("complete data", missingBars == 0, missingBars + " candles missing"),
                    new Check("beats SOL and USDC", e.full().beatsDoingNothing(), e.full().strategy().returnPct() + " %"),
                    new Check("beats both out of sample", e.outOfSample().beatsDoingNothing(), e.outOfSample().strategy().returnPct() + " %"),
                    new Check("beats both at double cost", e.doubleCost().beatsDoingNothing(), e.doubleCost().strategy().returnPct() + " %"),
                    new Check("neighbours agree", nb.variants() > 1 && nb.beatBoth() >= MIN_NEIGHBOURS * nb.variants(),
                            nb.beatBoth() + " of " + nb.variants() + " beat both"),
                    new Check("walk-forward beats both", wf.strategyPct() > 0 && wf.strategyPct() > wf.solPct(), wf.strategyPct() + " %"),
                    new Check("low overfitting probability", e.overfittingProbability() != null && e.overfittingProbability() <= MAX_OVERFITTING,
                            String.valueOf(e.overfittingProbability())),
                    new Check("Sharpe survives " + trials + " trials", dsr >= 1 - SIGNIFICANCE, String.valueOf(dsr)),
                    new Check("timing beats luck after " + hypotheses + " hypotheses", p <= SIGNIFICANCE, "p=" + p),
                    new Check("enough round trips", e.trades().roundTrips() >= MIN_ROUND_TRIPS, String.valueOf(e.trades().roundTrips())));
            out.add(new Verdict(e.strategyRef(), checks.stream().allMatch(Check::passed) ? "PAPER_CANDIDATE" : "REJECTED", dsr, p, checks));
        }
        return out;
    }
}
