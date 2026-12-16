package io.lifeengine.cryptobot.trading.research;

import io.lifeengine.cryptobot.trading.backtest.BacktestReport;
import java.util.List;

/**
 * Everything measured about one strategy version over one dataset. It depends only on its inputs, so running it again
 * gives the same bytes. Percentages are 12.5 = 12.5 %. A value that the data cannot support is null, never a guess.
 *
 * @param full the whole traded window next to holding SOL and holding USDC
 * @param returns per-bar Sharpe and shape of the returns, for the deflated Sharpe
 * @param outOfSample the last 40 % alone, starting with fresh capital
 * @param timingP chance that the same positions at other dates do as well ({@link Statistics#timingPValue})
 * @param overfittingProbability over the family ({@link Statistics#overfittingProbability})
 * @param dailySharpes per-bar Sharpe of every variant: what the study needs to discount for luck
 */
public record Experiment(
        String strategyRef,
        String params,
        String hypothesis,
        boolean lookAheadFree,
        Statistics.Shape returns,
        BacktestReport full,
        Trades trades,
        BacktestReport outOfSample,
        BacktestReport doubleCost,
        Neighbours neighbours,
        Forward walkForward,
        Double overfittingProbability,
        double timingP,
        Interval bootstrap,
        String bootstrapUnavailable,
        List<Double> dailySharpes) {

    /**
     * @param cagrPct compounded yearly growth, for the strategy and for SOL
     * @param profitFactor money won over money lost across sales plus the open position; null when nothing lost
     * @param roundTrips times the position went back to zero
     */
    public record Trades(double cagrPct, double solCagrPct, Double profitFactor, int roundTrips, Double winRatePct, double openPnlUsd) {}

    /** How many of the variants beat each benchmark, and the spread of their returns. */
    public record Neighbours(int variants, int beatUsdc, int beatBoth, double worstPct, double medianPct, double bestPct) {}

    public record Forward(int folds, double strategyPct, double solPct, List<String> chosenParams) {}

    /** 95 % interval of the total return under a block bootstrap. */
    public record Interval(int resamples, int blockBars, double lowPct, double medianPct, double highPct, double lossProbability) {}
}
