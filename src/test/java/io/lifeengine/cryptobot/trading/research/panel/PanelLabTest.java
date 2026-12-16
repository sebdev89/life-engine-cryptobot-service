package io.lifeengine.cryptobot.trading.research.panel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PanelLabTest {

    private static final Rule MOMENTUM = new Rule(Rule.Kind.RETURN_SIGN, 90, 0, 0, 0, 0, 10, false, 1);
    private static final long FIRST = LocalDate.of(2020, 1, 1).toEpochDay();

    /** {@code price[asset][day]}; the open of a day is the close of the one before. */
    private static Market market(double[][] price, double volume) {
        int days = price[0].length;
        double[][] open = new double[price.length][days];
        double[][] traded = new double[price.length][days];
        String[] names = new String[price.length];
        for (int a = 0; a < price.length; a++) {
            names[a] = "A" + (a + 10);
            for (int t = 0; t < days; t++) {
                open[a][t] = Double.isNaN(price[a][t]) ? Double.NaN : t == 0 || Double.isNaN(price[a][t - 1]) ? price[a][t] : price[a][t - 1];
                traded[a][t] = Double.isNaN(price[a][t]) ? Double.NaN : volume * (price.length - a);
            }
        }
        return new Market(names, FIRST, open, price, traded);
    }

    private static double[] rising(int days, double daily) {
        double[] out = new double[days];
        for (int t = 0; t < days; t++) {
            out[t] = 100 * Math.pow(1 + daily, t);
        }
        return out;
    }

    @Test
    void theUniverseOfAMonthOnlyKnowsTheDaysBefore() {
        Market m = Synthetic.market(5, 900, 0, 0);
        int cut = m.index(LocalDate.of(2019, 10, 1));
        Market other = m.altered(cut);
        assertThat(m.members[cut]).isNotEmpty();
        for (int t = 0; t <= cut + 30; t++) {
            assertThat(other.members[t]).isEqualTo(m.members[t]);
        }
        assertThat(Arrays.equals(other.members[m.days - 1], m.members[m.days - 1])).isFalse();
    }

    @Test
    void aHoleOrLittleVolumeKeepsAnAssetOut() {
        double[][] price = {rising(260, 0.001), rising(260, 0.001)};
        price[1][150] = Double.NaN;
        int august = (int) (LocalDate.of(2020, 8, 1).toEpochDay() - FIRST);
        assertThat(market(price, 5e6).members[august]).containsExactly(0);
        assertThat(market(new double[][] {rising(260, 0.001)}, 5e5).members[august]).isEmpty();
    }

    @Test
    void buysAtTheNextOpenAndPaysForIt() {
        Market m = market(new double[][] {rising(300, 0.01)}, 1e12);
        Rule always = new Rule(Rule.Kind.ABOVE_AVERAGE, 5, 0, 0, 0, 0, 1, false, 1);
        int start = m.firstDayWith(1);
        PanelBacktest.Result x = PanelBacktest.run(m, always, start, start + 3, 1_000, 1);
        assertThat(x.returns()[0]).isCloseTo(0.995 * 1.01 - 1, within(1e-5)); // bought at the open, which is the close it decided on
        assertThat(x.returns()[1]).isCloseTo(0.01, within(1e-9)); // 0.5 % from its target: left alone
        assertThat(x.exits()).isZero();
        assertThat(PanelBacktest.run(m, always, start, start + 3, 1_000, 2).returns()[0]).isCloseTo(0.99 * 1.01 - 1, within(1e-5));
    }

    @Test
    void anAssetThatStopsTradingIsALossAndNotAnEscape() {
        double[][] price = {rising(300, 0.01)};
        Arrays.fill(price[0], 232, 300, Double.NaN);
        Market m = new Market(new String[] {"DEAD", "ALIVE"}, FIRST, new double[][] {price[0].clone(), rising(300, 0)},
                new double[][] {price[0], rising(300, 0)}, new double[][] {Arrays.stream(price[0]).map(p -> 1e12 * p / p).toArray(), filled(300, 1e11)});
        Rule rule = new Rule(Rule.Kind.ABOVE_AVERAGE, 5, 0, 0, 0, 0, 1, false, 1);
        PanelBacktest.Result x = PanelBacktest.run(m, rule, 225, 243, 1_000, 1);
        assertThat(x.returns()[239 - 226]).isCloseTo(-0.105, within(1e-3));
        assertThat(x.returns()[232 - 226]).isZero(); // it stays trapped while it could still come back
        assertThat(x.exits()).isEqualTo(1);
        assertThat(PanelBacktest.basket(m, 1, 225, 243)[239 - 226]).isEqualTo(-0.1);
    }

    @Test
    void whetherASuspendedAssetComesBackIsNotKnownWhileItIsSuspended() {
        double[][] dead = {rising(300, 0.01), rising(300, 0.002)};
        double[][] back = {dead[0].clone(), dead[1].clone()};
        Arrays.fill(dead[0], 240, 300, Double.NaN);
        Arrays.fill(back[0], 240, 246, Double.NaN);
        Rule rule = new Rule(Rule.Kind.ABOVE_AVERAGE, 5, 0, 0, 0, 0, 2, false, 1);
        double[] a = PanelBacktest.run(market(dead, 1e12), rule, 230, 250, 1_000, 1).returns();
        double[] b = PanelBacktest.run(market(back, 1e12), rule, 230, 250, 1_000, 1).returns();
        assertThat(Arrays.copyOf(a, 246 - 231)).isEqualTo(Arrays.copyOf(b, 246 - 231));
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void nothingTradesOnADayWithoutVolume() {
        double[][] price = {rising(300, 0.01)};
        double[] volume = filled(300, 1e12);
        volume[231] = 0;
        Market m = new Market(new String[] {"A"}, FIRST, new double[][] {price[0].clone()}, price, new double[][] {volume});
        assertThat(PanelBacktest.run(m, new Rule(Rule.Kind.ABOVE_AVERAGE, 5, 0, 0, 0, 0, 1, false, 1), 230, 231, 1_000, 1).turnover()).isZero();
    }

    /** Ordinary least squares with independent errors has a known standard error for its intercept; a large mean makes it much wider. */
    @Test
    void notKnowingTheSlopeMakesTheEdgeLessCertain() {
        Random r = new Random(3);
        int n = 20_000;
        double[] basket = new double[n];
        double[] leader = new double[n];
        double[] y = new double[n];
        for (int i = 0; i < n; i++) {
            basket[i] = 0.05 + 0.05 * r.nextGaussian();
            leader[i] = 0.05 * r.nextGaussian();
            y[i] = 0.5 * basket[i] + 0.01 * r.nextGaussian();
        }
        Selection.Trial x = Selection.explain(new PanelBacktest.Result(y, y, 0, 0, 0, 0, null), basket, leader);
        assertThat(x.error()).isCloseTo(0.01 * Math.sqrt(2.0 / n), within(0.15 * 0.01 * Math.sqrt(2.0 / n)));
        assertThat(Math.abs(Arrays.stream(x.noise()).sum())).isLessThan(1e-9);
    }

    @Test
    void choosingWithThePastDoesNotReadWhatCameAfter() {
        Market m = Synthetic.market(11, 1_500, 1.2, 0.003);
        int start = m.firstDayWith(10);
        double[] basket = PanelBacktest.basket(m, 10, start, m.days - 1);
        double[] flat = new double[basket.length];
        int half = (int) (basket.length * 0.4);
        double[] good = new double[basket.length];
        double[] bad = new double[basket.length];
        Random r = new Random(5);
        for (int i = 0; i < good.length; i++) {
            good[i] = (i < half ? 0.01 : -0.01) + 0.001 * r.nextGaussian();
            bad[i] = -good[i];
        }
        List<Selection.Trial> family = java.util.stream.Stream.of(good, bad)
                .map(y -> Selection.explain(new PanelBacktest.Result(y, y, 0, 0, 0, 0, null), basket, flat)).toList();
        assertThat(Selection.walkForward(family, basket, flat)).isNegative(); // it followed the one that had been good
    }

    @Test
    void everyCampaignCanStillApproveSomething() {
        for (int c : new int[] {1, 10, 32, 100}) {
            assertThat(1.0 / (Selection.resamples(c) + 1)).isLessThan(Selection.allowance(c) / 10);
        }
    }

    private static double[] filled(int n, double v) {
        double[] out = new double[n];
        Arrays.fill(out, v);
        return out;
    }

    @Test
    void anOrderIsNeverMoreThanAHundredthOfTheVolume() {
        Market m = market(new double[][] {rising(300, 0.01)}, 2e6);
        Rule always = new Rule(Rule.Kind.ABOVE_AVERAGE, 5, 0, 0, 0, 0, 1, false, 1);
        PanelBacktest.Result x = PanelBacktest.run(m, always, 230, 231, 100_000, 1);
        assertThat(x.limited()).isEqualTo(1);
        assertThat(x.turnover() * 100_000).isCloseTo(20_000, within(1e-6));
    }

    @Test
    void beingInvestedInARisingMarketIsNotAnEdge() {
        Market m = Synthetic.market(3, 1_500, 3, 0);
        int start = m.firstDayWith(10);
        double[] basket = PanelBacktest.basket(m, 20, start, m.days - 1);
        double[] half = Arrays.stream(basket).map(x -> x / 2).toArray();
        Selection.Trial x = Selection.explain(new PanelBacktest.Result(half, half, 0, 0, 0, 0, null), basket, PanelBacktest.basket(m, 1, start, m.days - 1));
        assertThat(x.mean()).isCloseTo(0, within(1e-12));
    }

    @Test
    void findsAPlantedEdgeAndRejectsTheSameRuleWithoutIt() {
        for (double planted : new double[] {0.006, 0}) {
            Market m = Synthetic.market(11, 2_500, 1.2, planted);
            List<Selection.Finding> found =
                    Selection.campaign(m, Map.of("momentum", new Preserved(MOMENTUM, 10, 0)), Map.of(), List.of(), 1, m.firstDayWith(10), m.days - 1, 1);
            assertThat(found.get(0).outcome()).isEqualTo(planted > 0 ? "HOLDOUT_CANDIDATE" : "REJECTED");
            assertThat(found.get(0).checks().get(0).passed()).isTrue();
        }
    }

    @Test
    void moreAttemptsMakeTheSameResultLessConvincing() {
        Market m = Synthetic.market(11, 2_000, 0, 0.003);
        int start = m.firstDayWith(10);
        Random r = new Random(1);
        List<Selection.Trial> many = new java.util.ArrayList<>();
        for (int i = 0; i < 60; i++) {
            many.add(Selection.trial(m, Rule.random(r), start, m.days - 1, 1_000, 0));
        }
        double few = Selection.bestOfLuck(many.subList(0, 1), 2_000, 1)[1_900];
        assertThat(few).isCloseTo(1.645, within(0.25));
        assertThat(Selection.bestOfLuck(many, 2_000, 1)[1_900]).isGreaterThan(few + 0.5);
    }

    @Test
    void allTheCampaignsThatCanEverExistShareFivePercent() {
        double sum = 0;
        for (int c = 1; c < 100_000; c++) {
            sum += Selection.allowance(c);
        }
        assertThat(sum).isLessThan(0.05).isGreaterThan(0.0499);
    }

    @Test
    void aResultThatKnewTheFutureIsCaught() {
        Market m = Synthetic.market(2, 900, 0, 0);
        int start = m.firstDayWith(10);
        PanelBacktest.Result x = PanelBacktest.run(m, MOMENTUM, start, m.days - 1, Selection.CAPITAL, 1);
        assertThat(Selection.lookAheadFree(m, MOMENTUM, start, m.days - 1, 1, x)).isTrue();
        x.returns()[5] += 1e-9;
        assertThat(Selection.lookAheadFree(m, MOMENTUM, start, m.days - 1, 1, x)).isFalse();
    }

    @Test
    void neverInvestsMoreThanItHas() {
        Random r = new Random(4);
        Market m = Synthetic.market(8, 900, 0, 0);
        for (int i = 0; i < 150; i++) {
            Rule rule = Rule.random(r);
            PanelBacktest.Result x = PanelBacktest.run(m, rule, m.firstDayWith(10), m.days - 1, 1_000, 1);
            assertThat(Arrays.stream(x.exposure()).allMatch(e -> e >= 0 && e <= 1 + 1e-9)).as(rule.toString()).isTrue();
            assertThat(rule.family()).startsWith(rule).doesNotHaveDuplicates();
        }
    }

    @Test
    void aBlendOfARuleWithItselfIsThatRuleAndOneOfTwoHoldsHalfOfEach() {
        Market m = Synthetic.market(8, 900, 0, 0);
        int start = m.firstDayWith(10);
        Rule a = new Rule(Rule.Kind.CHANNEL_BREAKOUT, 55, 20, 0, 0, 0, 20, true, 1);
        assertThat(PanelBacktest.run(m, new Blend(List.of(a, a)), start, m.days - 1, 1_000, 1).returns())
                .containsExactly(PanelBacktest.run(m, a, start, m.days - 1, 1_000, 1).returns(), within(1e-12));
        double[] blend = new double[m.assets.length];
        double[] one = new double[m.assets.length];
        double[] two = new double[m.assets.length];
        new Blend(List.of(a, MOMENTUM)).target(m, start, new boolean[2][m.assets.length], blend);
        a.target(m, start, new boolean[1][m.assets.length], one);
        MOMENTUM.target(m, start, new boolean[1][m.assets.length], two);
        for (int i = 0; i < blend.length; i++) {
            assertThat(blend[i]).isCloseTo((one[i] + two[i]) / 2, within(1e-12));
        }
        assertThat(new Blend(List.of(a, MOMENTUM)).family()).hasSizeGreaterThan(5).doesNotHaveDuplicates();
        assertThatThrownBy(() -> new Blend(List.of(a))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theSameRiseWithLessNoiseRanksHigher() {
        double[] calm = rising(300, 0.004);
        double[] wild = new double[300];
        for (int t = 0; t < 300; t++) {
            wild[t] = 100 * Math.pow(1.005, t) * (t % 2 == 0 ? 1 : 1.08);
        }
        Market m = market(new double[][] {wild, calm}, 1e12);
        double[] w = new double[2];
        new Rule(Rule.Kind.RELATIVE_STRENGTH, 30, 0, 0, 0, 1, 2, false, 1).target(m, 250, new boolean[1][2], w);
        assertThat(w).containsExactly(1, 0);
        new Rule(Rule.Kind.RISK_ADJUSTED_STRENGTH, 30, 0, 0, 0, 1, 2, false, 1).target(m, 250, new boolean[1][2], w);
        assertThat(w).containsExactly(0, 1);
    }

    @Test
    void aRuleOutsideTheVocabularyDoesNotExist() {
        assertThatThrownBy(() -> new Rule(Rule.Kind.AVERAGE_CROSS, 50, 20, 0, 0, 0, 10, false, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Rule(Rule.Kind.RELATIVE_STRENGTH, 50, 0, 0, 0, 10, 10, false, 1)).isInstanceOf(IllegalArgumentException.class);
    }

    /** {@code scripts/research/reference/engine.py} was written by another agent from docs/RESEARCH-LAB-2.md, without seeing this code; only `preserve` was added here. */
    @Test
    void anotherEngineGetsTheSameReturns(@TempDir Path dir) throws Exception {
        Market m = Synthetic.market(21, 700, 0, 0);
        Path panel = dir.resolve("panel.csv.gz");
        write(m, panel);
        List<String> command = new java.util.ArrayList<>(List.of("python3", "-I", "scripts/research/reference/engine.py", panel.toString()));
        Random r = new Random(9);
        List<Strategy> rules = new java.util.ArrayList<>();
        while (rules.size() < 90) {
            List<Rule> parts = new java.util.ArrayList<>();
            for (int wanted = rules.size() % 4 < 3 ? 1 : 2 + r.nextInt(2); parts.size() < wanted; ) {
                Rule rule = Rule.random(r);
                boolean weighsOne = rule.kind() == Rule.Kind.RATIO_ZSCORE && rule.inverseVolatility(); // of one asset there is nothing to weigh
                if (!weighsOne && (wanted == 1 || rule.rebalance() == 1)) {
                    parts.add(rule);
                }
            }
            Path file = dir.resolve(rules.size() + ".json");
            Map<String, Object> idea = new java.util.HashMap<>(parts.size() == 1 ? json(parts.get(0)) : Map.of("parts", parts.stream().map(PanelLabTest::json).toList()));
            if (rules.size() >= 60) {
                idea.put("preserve", Map.of("volatility", 5 + r.nextInt(30), "filterDays", r.nextInt(3) * 60));
            }
            new ObjectMapper().writeValue(file.toFile(), idea);
            command.add(file.toString());
            command.add(dir.resolve(rules.size() + ".csv").toString());
            rules.add(PanelLab.strategy(new ObjectMapper().valueToTree(idea)));
        }
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        assertThat(p.waitFor()).as(new String(p.getInputStream().readAllBytes())).isZero();
        Market read = Market.read(panel);
        int start = read.firstDayWith(Selection.START_ASSETS);
        for (int i = 0; i < rules.size(); i++) {
            double[] ours = PanelBacktest.run(read, rules.get(i), start, read.days - 1, 1_000, 1).returns();
            double[] theirs = Files.readAllLines(dir.resolve(i + ".csv")).stream().mapToDouble(l -> Double.parseDouble(l.split(",")[1])).toArray();
            assertThat(theirs).as(rules.get(i).toString()).containsExactly(ours, within(1e-9));
        }
    }

    private static Map<String, Object> json(Rule rule) {
        return Map.of("signal", Map.of("kind", rule.kind().name().toLowerCase(), "lookbackDays", rule.lookback(), "secondDays", rule.second(), "enter",
                rule.enter(), "exit", rule.exit(), "hold", rule.hold()), "universeTop", rule.top(), "sizing",
                rule.inverseVolatility() ? "inverse_volatility" : "equal", "rebalanceDays", rule.rebalance());
    }

    private static void write(Market m, Path file) throws IOException {
        try (Writer w = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(file)))) {
            for (int a = 0; a < m.assets.length; a++) {
                for (int t = m.first[a]; t < m.days && m.volume[a][t] > 0; t++) {
                    double high = Math.max(m.open[a][t], m.close[a][t]);
                    double low = Math.min(m.open[a][t], m.close[a][t]);
                    w.write(m.assets[a] + "," + (m.firstDay + t) * 86_400 + "," + m.open[a][t] + "," + high + "," + low + "," + m.close[a][t] + "," + m.volume[a][t] + "\n");
                }
            }
        }
    }
}
