package io.lifeengine.cryptobot.trading.research.panel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lifeengine.cryptobot.trading.research.Statistics;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class PreservationTest {

    private static final Rule MOMENTUM = new Rule(Rule.Kind.RETURN_SIGN, 30, 0, 0, 0, 0, 20, false, 1);
    private static final Rule AVERAGE = new Rule(Rule.Kind.ABOVE_AVERAGE, 50, 0, 0, 0, 0, 20, false, 1);

    private static double volatility(double[] r) {
        return 100 * Math.sqrt(365 * Statistics.variance(r));
    }

    @Test
    void theLimitsLowerRiskAndNeverAddExposure() {
        Market m = Synthetic.market(3, 1_500, 1.2, 0);
        int start = m.firstDayWith(10);
        PanelBacktest.Result free = PanelBacktest.run(m, AVERAGE, start, m.days - 1, 1_000, 0);
        PanelBacktest.Result limited = PanelBacktest.run(m, new Preserved(AVERAGE, 10, 0), start, m.days - 1, 1_000, 0);
        PanelBacktest.Result filtered = PanelBacktest.run(m, new Preserved(AVERAGE, 10, 200), start, m.days - 1, 1_000, 0);
        assertThat(volatility(limited.returns())).isLessThan(13).isLessThan(volatility(free.returns()) / 2);
        assertThat(Statistics.mean(filtered.exposure())).isLessThan(Statistics.mean(limited.exposure()));
        assertThat(Arrays.stream(filtered.exposure()).filter(x -> x < 1e-9).count()).as("days in cash").isGreaterThan(100);
        assertThatThrownBy(() -> new Preserved(new Preserved(AVERAGE, 10, 0), 5, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nothingNewReadsTheFuture() {
        Market m = Synthetic.market(4, 1_400, 1.2, 0.003);
        int start = m.firstDayWith(10);
        Rule weekly = new Rule(Rule.Kind.RELATIVE_STRENGTH, 30, 0, 0, 0, 5, 20, true, 7);
        for (Strategy s : List.of(new Preserved(weekly, 10, 200), new Learned(Learned.Model.EQUAL, 5, 20, 7, 0), new Learned(Learned.Model.RIDGE, 5, 20, 7, 0.1),
                new Learned(Learned.Model.TREES, 5, 20, 7, 0.05), new Experts(List.of(MOMENTUM, AVERAGE), 10, 90))) {
            PanelBacktest.Result run = PanelBacktest.run(m, s, start, m.days - 1, 1_000, 1);
            assertThat(Arrays.stream(run.exposure()).max().orElse(0)).as("it trades: " + s).isGreaterThan(0.1);
            assertThat(Selection.lookAheadFree(m, s, start, m.days - 1, 1, run)).as(s.toString()).isTrue();
            assertThat(s.family()).startsWith(s).hasSizeGreaterThan(2).doesNotHaveDuplicates();
        }
    }

    private static List<Learned.Sample> samples(int n, java.util.function.ToDoubleFunction<double[]> result) {
        Random r = new Random(1);
        List<Learned.Sample> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double[] x = r.doubles(Learned.FEATURES).map(v -> v - 0.5).toArray();
            out.add(new Learned.Sample(x, result.applyAsDouble(x) + 0.1 * r.nextGaussian()));
        }
        return out;
    }

    @Test
    void theLinearModelFindsALineAndTheTreesAPairThatNoLineSees() {
        double[] slope = Learned.ridge(samples(20_000, x -> 0.5 * x[1] - 0.2 * x[4]), 1e-6);
        assertThat(slope[1]).isCloseTo(0.5, within(0.02));
        assertThat(slope[4]).isCloseTo(-0.2, within(0.02));
        assertThat(slope[0]).isCloseTo(0, within(0.02));

        List<Learned.Sample> pair = samples(20_000, x -> x[0] > 0.1 && x[2] > 0.1 ? 0.5 : 0);
        double both = 0;
        for (Learned.Tree t : Learned.trees(pair, 0.1)) {
            both += t.of(new double[] {0.3, 0, 0.3, 0, 0, 0, 0}) - t.of(new double[] {0.3, 0, -0.3, 0, 0, 0, 0});
        }
        assertThat(both).isCloseTo(0.5, within(0.08));
    }

    @Test
    void aModelOnlyLearnsFromResultsThatWereKnown() {
        Market m = Synthetic.market(6, 1_200, 0, 0);
        int until = m.firstDayWith(10) + 400;
        Learned model = new Learned(Learned.Model.RIDGE, 5, 20, 7, 0.1);
        List<Learned.Sample> before = model.samples(m, until);
        List<Learned.Sample> after = model.samples(m.altered(until + 1), until);
        assertThat(before).hasSizeGreaterThan(900).hasSameSizeAs(after);
        for (int i = 0; i < before.size(); i++) {
            assertThat(after.get(i).features()).containsExactly(before.get(i).features());
            assertThat(after.get(i).result()).isEqualTo(before.get(i).result());
        }
    }

    @Test
    void moneyMovesToTheRuleThatWorksAndToCashWhenNoneDoes() {
        Market m = Synthetic.market(12, 1_400, 1.2, 0.006); // the planted edge is a 90-day momentum
        int start = m.firstDayWith(10);
        Rule good = new Rule(Rule.Kind.RETURN_SIGN, 90, 0, 0, 0, 0, 10, false, 1);
        Rule bad = new Rule(Rule.Kind.RSI, 5, 0, 30, 60, 0, 20, false, 1);
        double learned = Statistics.mean(PanelBacktest.run(m, new Experts(List.of(good, bad), 10, 90), start, m.days - 1, 1_000, 1).returns());
        double plain = Statistics.mean(PanelBacktest.run(m, new Experts(List.of(good, bad), 0, 90), start, m.days - 1, 1_000, 1).returns());
        assertThat(learned).isGreaterThan(plain);
    }

    @Test
    void aCampaignRejectsWhatFallsTooMuchAndComparesAModelWithItsTwin() {
        Market m = Synthetic.market(12, 1_400, 1.2, 0.006);
        Rule wild = new Rule(Rule.Kind.RETURN_SIGN, 90, 0, 0, 0, 0, 10, false, 1);
        List<Selection.Finding> found = Selection.campaign(m, Map.of("wild", wild, "calm", new Preserved(wild, 8, 0)), Map.of("calm", "wild"), List.of(), 1,
                m.firstDayWith(10), m.days - 1, 1);
        Map<String, Selection.Finding> by = Map.of(found.get(0).id(), found.get(0), found.get(1).id(), found.get(1));
        assertThat(by.get("calm").volatility()).isLessThan(by.get("wild").volatility());
        assertThat(by.get("calm").checks()).extracting(Selection.Check::name).contains("adds to its simple twin", "never falls more than 20.0 %");
        assertThat(by.get("wild").checks()).filteredOn(c -> c.name().startsWith("volatility")).allMatch(c -> !c.passed());
        assertThat(by.get("wild").checks()).extracting(Selection.Check::name).doesNotContain("adds to its simple twin");
    }

    @Test
    void theWordsOfAPlanBecomeStrategies() throws Exception {
        String rule = "\"universeTop\":20,\"sizing\":\"equal\",\"rebalanceDays\":1,\"signal\":{\"kind\":\"above_average\",\"lookbackDays\":50,\"secondDays\":0,\"enter\":0,\"exit\":0,\"hold\":0}";
        String preserve = "\"preserve\":{\"volatility\":10,\"filterDays\":200}";
        ObjectMapper json = new ObjectMapper();
        assertThat(PanelLab.strategy(json.readTree("{" + rule + "," + preserve + "}"))).isEqualTo(new Preserved(AVERAGE, 10, 200));
        assertThat(PanelLab.strategy(json.readTree("{\"model\":{\"kind\":\"ridge\",\"hold\":5,\"universeTop\":20,\"horizonDays\":7,\"strength\":0.1}}")))
                .isEqualTo(new Learned(Learned.Model.RIDGE, 5, 20, 7, 0.1));
        assertThat(PanelLab.strategy(json.readTree("{\"model\":{\"speed\":10,\"halfLifeDays\":90,\"rules\":[{" + rule + "},{" + rule + "}]}}")))
                .isEqualTo(new Experts(List.of(AVERAGE, AVERAGE), 10, 90));
    }
}
