package io.lifeengine.cryptobot.trading.research.panel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.lifeengine.cryptobot.trading.research.Dataset;
import io.lifeengine.cryptobot.trading.research.Statistics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.function.LongFunction;
import java.util.stream.IntStream;

/**
 * Command line of the multi-asset laboratory. It has no network, no clock and no way to place an order.
 *
 * <pre>
 * certify  OUT HISTORIES [PANEL]   does it approve luck, and what edge can it see?
 * study    PLAN PANEL OUT          judges the hypotheses of one campaign
 * confirm  PLAN PANEL HOLDOUT OUT  the only reading of the reserved days, for the finalists of a study
 * arena    PLAN OUT START FILES...  what each strategy would have done every day since START, with the files only as history
 * calibrate OUT HISTORIES [PANEL]   is the chance still honest after ten campaigns?
 * null     PLAN HISTORIES PANEL    how often these same hypotheses would pass if the days had no order
 * overlap  PLAN PANEL OUT          how much of the time two ideas hold the same thing; no return is read
 * universe PANEL OUT               the universe of each month, to compare with the one of binance_history.py
 * trace    RULE PANEL OUT          returns of one rule, to compare with another engine
 * </pre>
 */
public final class PanelLab {

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final int CAMPAIGNS = 3;
    private static final int PER_CAMPAIGN = 20;
    private static final int DAYS = 2_500;

    private PanelLab() {}

    public static void main(String[] args) throws IOException {
        switch (args[0]) {
            case "certify" -> certify(Path.of(args[1]), Integer.parseInt(args[2]), args.length > 3 ? Path.of(args[3]) : null);
            case "study" -> study(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
            case "confirm" -> confirm(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Path.of(args[4]));
            case "arena" -> arena(Path.of(args[1]), Path.of(args[2]), args[3], java.util.Arrays.stream(args).skip(4).map(Path::of).toArray(Path[]::new));
            case "calibrate" -> calibrate(Path.of(args[1]), Integer.parseInt(args[2]), args.length > 3 ? Path.of(args[3]) : null);
            case "null" -> nothing(Path.of(args[1]), Integer.parseInt(args[2]), Path.of(args[3]));
            case "overlap" -> overlap(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
            case "universe" -> universe(Path.of(args[1]), Path.of(args[2]));
            case "trace" -> trace(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    /** A rule, several {@code parts}, or a {@code model}; with {@code preserve}, less of it when the risk is high. */
    static Strategy strategy(JsonNode idea) {
        if (idea.has("preserve")) {
            JsonNode p = idea.get("preserve");
            return new Preserved(chosen(idea), p.get("volatility").asDouble(), p.get("filterDays").asInt());
        }
        return chosen(idea);
    }

    private static Strategy chosen(JsonNode idea) {
        if (idea.has("model")) {
            JsonNode x = idea.get("model");
            if (x.has("rules")) {
                List<Rule> rules = new ArrayList<>();
                x.get("rules").forEach(p -> rules.add(rule(p)));
                return new Experts(rules, x.get("speed").asDouble(), x.get("halfLifeDays").asInt());
            }
            return new Learned(Learned.Model.valueOf(x.get("kind").asText().toUpperCase(Locale.ROOT)), x.get("hold").asInt(), x.get("universeTop").asInt(),
                    x.get("horizonDays").asInt(), x.get("strength").asDouble());
        }
        if (!idea.has("parts")) {
            return rule(idea);
        }
        List<Rule> rules = new ArrayList<>();
        idea.get("parts").forEach(p -> rules.add(rule(p)));
        return new Blend(rules);
    }

    private static Rule rule(JsonNode idea) {
        JsonNode s = idea.get("signal");
        return new Rule(Rule.Kind.valueOf(s.get("kind").asText().toUpperCase(Locale.ROOT)), s.get("lookbackDays").asInt(), s.get("secondDays").asInt(),
                s.get("enter").asDouble(), s.get("exit").asDouble(), s.get("hold").asInt(), idea.get("universeTop").asInt(),
                "inverse_volatility".equals(idea.get("sizing").asText()), idea.get("rebalanceDays").asInt());
    }

    /** {@code {"campaign": 1, "seed": 1, "before": [idea], "hypotheses": {"id": idea}, "twins": {"id": "id of the simple one"}}}; {@code before} is everything judged earlier. */
    private static void study(Path plan, Path panel, Path out) throws IOException {
        JsonNode p = JSON.readTree(plan.toFile());
        Market m = Market.read(panel);
        int start = m.firstDayWith(Selection.START_ASSETS);
        int end = m.days - 1;
        List<Selection.Trial> before = new ArrayList<>();
        for (JsonNode idea : p.get("before")) {
            strategy(idea).family().forEach(r -> before.add(Selection.trial(m, r, start, end, Selection.CAPITAL, 1)));
        }
        Map<String, Strategy> hypotheses = new LinkedHashMap<>();
        p.get("hypotheses").fields().forEachRemaining(e -> hypotheses.put(e.getKey(), strategy(e.getValue())));
        Map<String, String> twins = new LinkedHashMap<>();
        p.path("twins").fields().forEachRemaining(e -> twins.put(e.getKey(), e.getValue().asText()));
        List<Selection.Finding> findings = Selection.campaign(m, hypotheses, twins, before, p.get("campaign").asInt(), start, end, p.get("seed").asLong());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("engine", Selection.ENGINE);
        result.put("criteria", Selection.CRITERIA);
        result.put("planSha256", Dataset.sha256(Files.readString(plan)));
        result.put("from", m.date(start).toString());
        result.put("to", m.date(end).toString());
        result.put("trials", before.size() + hypotheses.values().stream().mapToInt(r -> r.family().size()).sum());
        result.put("findings", findings);
        JSON.writeValue(out.toFile(), result);
    }

    private static void confirm(Path plan, Path panel, Path holdout, Path out) throws IOException {
        int from = Market.read(panel).days - 1;
        Market m = Market.read(panel, holdout);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("engine", Selection.ENGINE);
        result.put("criteria", Selection.CRITERIA);
        result.put("planSha256", Dataset.sha256(Files.readString(plan)));
        result.put("from", m.date(from + 1).toString());
        result.put("to", m.date(m.days - 1).toString());
        Map<String, Object> findings = new LinkedHashMap<>();
        JSON.readTree(plan.toFile()).get("hypotheses").fields()
                .forEachRemaining(e -> findings.put(e.getKey(), Selection.confirm(m, strategy(e.getValue()), from, m.days - 1)));
        result.put("findings", findings);
        JSON.writeValue(out.toFile(), result);
    }

    /** @param costs USD for each 1000 of capital */
    record Entry(List<Double> returns, double exposure, int exits, double turnover, double costs, int limited, Map<String, Double> wants) {}

    private static void arena(Path plan, Path out, String start, Path... files) throws IOException {
        Market m = Market.read(files);
        int from = Selection.index(m, start);
        int to = m.days - 1;
        Map<String, Object> entries = new LinkedHashMap<>();
        JSON.readTree(plan.toFile()).get("hypotheses").fields().forEachRemaining(e -> {
            PanelBacktest.Result x = PanelBacktest.run(m, strategy(e.getValue()), from, to, Selection.CAPITAL, 1);
            Map<String, Double> wants = new LinkedHashMap<>();
            for (int a = 0; a < m.assets.length; a++) {
                if (x.weights()[a] > 0) {
                    wants.put(m.assets[a], Selection.round(x.weights()[a]));
                }
            }
            entries.put(e.getKey(), new Entry(list(x.returns()), x.exposure().length == 0 ? 0 : x.exposure()[x.exposure().length - 1], x.exits(), x.turnover(),
                    x.costs(), x.limited(), wants));
        });
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("from", m.date(from + 1).toString());
        result.put("to", m.date(to).toString());
        result.put("universe", java.util.Arrays.stream(m.members[to]).mapToObj(a -> m.assets[a]).toList());
        result.put("basket", list(PanelBacktest.basket(m, Market.UNIVERSE, from, to)));
        result.put("leader", list(PanelBacktest.basket(m, 1, from, to)));
        result.put("entries", entries);
        JSON.writeValue(out.toFile(), result);
    }

    private static List<Double> list(double[] x) {
        return java.util.Arrays.stream(x).boxed().toList();
    }

    private static void nothing(Path plan, int histories, Path panel) throws IOException {
        JsonNode p = JSON.readTree(plan.toFile());
        int campaign = p.get("campaign").asInt();
        Map<String, Strategy> hypotheses = new LinkedHashMap<>();
        p.get("hypotheses").fields().forEachRemaining(e -> hypotheses.put(e.getKey(), strategy(e.getValue())));
        Market real = Market.read(panel);
        int from = Selection.index(real, "2020-01-01");
        double[][] x = IntStream.range(0, histories).parallel().mapToObj(h -> {
            Market m = Synthetic.shuffled(real, from, real.days - 1, 1, 5_000_011L * (h + 1));
            int start = m.firstDayWith(Selection.START_ASSETS);
            List<Selection.Trial> all = new ArrayList<>();
            List<Double> mine = new ArrayList<>();
            hypotheses.values().forEach(s -> {
                List<Selection.Trial> family = s.family().stream().map(f -> Selection.trial(m, f, start, m.days - 1, Selection.CAPITAL, 0)).toList();
                all.addAll(family);
                mine.add(family.get(0).t());
            });
            double[] luck = Selection.bestOfLuck(all, 5_000, h);
            double best = mine.stream().mapToDouble(t -> Selection.chance(luck, t)).min().orElseThrow();
            return new double[] {best <= 0.05 ? 1 : 0, best <= 0.01 ? 1 : 0, best <= Selection.allowance(campaign) ? 1 : 0};
        }).toArray(double[][]::new);
        for (int k = 0; k < 3; k++) {
            int at = k;
            System.out.println("p <= " + new double[] {0.05, 0.01, Selection.round(Selection.allowance(campaign))}[k] + " in "
                    + java.util.Arrays.stream(x).mapToDouble(r -> r[at]).sum() + " of " + histories + " histories without an edge");
        }
    }

    /** Shared weight over joint weight, all days together: 1 is the same portfolio every day. */
    private static void overlap(Path plan, Path panel, Path out) throws IOException {
        Market m = Market.read(panel);
        int start = m.firstDayWith(Selection.START_ASSETS);
        Map<String, float[][]> held = new LinkedHashMap<>();
        JSON.readTree(plan.toFile()).get("ideas").fields().forEachRemaining(e -> {
            Strategy s = strategy(e.getValue()).fresh();
            boolean[][] on = new boolean[s.parts()][m.assets.length];
            double[] weights = new double[m.assets.length];
            float[][] days = new float[m.days - start][];
            for (int t = start; t < m.days; t++) {
                if ((t - start) % s.rebalance() == 0) {
                    s.target(m, t, on, weights);
                }
                int[] members = m.members[t];
                days[t - start] = new float[members.length];
                for (int i = 0; i < members.length; i++) {
                    days[t - start][i] = (float) weights[members[i]];
                }
            }
            held.put(e.getKey(), days);
        });
        Map<String, Map<String, Double>> result = new LinkedHashMap<>();
        held.forEach((a, x) -> {
            Map<String, Double> row = new LinkedHashMap<>();
            held.forEach((b, y) -> {
                double shared = 0;
                double joint = 0;
                for (int t = 0; t < x.length; t++) {
                    for (int i = 0; i < x[t].length; i++) {
                        shared += Math.min(x[t][i], y[t][i]);
                        joint += Math.max(x[t][i], y[t][i]);
                    }
                }
                row.put(b, joint == 0 ? 1 : Selection.round(shared / joint));
            });
            result.put(a, row);
        });
        JSON.writeValue(out.toFile(), result);
    }

    private static void universe(Path panel, Path out) throws IOException {
        Market m = Market.read(panel);
        StringBuilder text = new StringBuilder();
        for (int t = 0; t < m.days; t++) {
            if (m.date(t).getDayOfMonth() == 1) {
                for (int i = 0; i < m.members[t].length; i++) {
                    text.append(m.date(t).toEpochDay() * 86_400).append(',').append(i + 1).append(',').append(m.assets[m.members[t][i]]).append('\n');
                }
            }
        }
        Files.writeString(out, text);
    }

    private static void trace(Path rule, Path panel, Path out) throws IOException {
        Market m = Market.read(panel);
        int start = m.firstDayWith(Selection.START_ASSETS);
        PanelBacktest.Result x = PanelBacktest.run(m, strategy(JSON.readTree(rule.toFile())), start, m.days - 1, Selection.CAPITAL, 1);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < x.returns().length; i++) {
            text.append(m.date(start + i + 1)).append(',').append(x.returns()[i]).append('\n');
        }
        Files.writeString(out, text);
    }

    // ---- certification

    /**
     * @param naive histories in which the best of the first campaign looks good when nobody counts the attempts
     * @param lucky histories in which luck passed the statistical bar at least once in three campaigns
     * @param approved histories in which something passed everything
     */
    record Null(String market, int histories, double naive, double lucky, double approved) {}

    /** @param trueEdge mean yearly Sharpe of the edge of the planted rule; {@code found} how often it is approved */
    record Seen(double planted, int histories, double trueEdge, double found, double passedStatistics) {}

    private static void certify(Path out, int histories, Path panel) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Null> nulls = new ArrayList<>();
        nulls.add(luck("nothing to win", histories, 1, s -> Synthetic.market(s, DAYS, 0, 0)));
        nulls.add(luck("a market that pays for its risk", histories, 1, s -> Synthetic.market(s, DAYS, 1.2, 0)));
        // costs sink a rule without an edge by themselves; free trading is what puts the statistics to the test
        nulls.add(luck("nothing to win, free trading", histories, 0, s -> Synthetic.market(s, DAYS, 0, 0)));
        nulls.add(luck("a market that pays for its risk, free trading", histories, 0, s -> Synthetic.market(s, DAYS, 1.2, 0)));
        nulls.forEach(System.out::println);
        if (panel != null) {
            Market real = Market.read(panel);
            int to = real.days - 1;
            int from = Math.max(Selection.index(real, "2020-01-01"), 1);
            for (int piece : new int[] {1, 10}) {
                nulls.add(luck("real days shuffled in pieces of " + piece + (piece == 1 ? ", free trading" : ""), histories, piece == 1 ? 0 : 1, s -> Synthetic.shuffled(real, from, to, piece, s)));
                System.out.println(nulls.get(nulls.size() - 1));
            }
        }
        List<Seen> power = new ArrayList<>();
        for (double planted : new double[] {0.001, 0.002, 0.003, 0.004, 0.006}) {
            power.add(sees(planted, Math.max(20, histories / 5)));
            System.out.println(power.get(power.size() - 1));
        }
        result.put("engine", Selection.ENGINE);
        result.put("criteria", Selection.CRITERIA);
        result.put("campaigns", CAMPAIGNS);
        result.put("hypothesesPerCampaign", PER_CAMPAIGN);
        result.put("nulls", nulls);
        result.put("power", power);
        result.put("passed", nulls.stream().allMatch(n -> n.lucky() <= Selection.PROCESS_ERROR && n.approved() <= Selection.PROCESS_ERROR));
        JSON.writeValue(out.toFile(), result);
    }

    static Null luck(String name, int histories, double costFactor, LongFunction<Market> source) {
        int[][] hits = IntStream.range(0, histories).parallel().mapToObj(h -> {
            Market m = source.apply(1_000_003L * (h + 1));
            int start = m.firstDayWith(Selection.START_ASSETS);
            Random r = new Random(h);
            List<Selection.Trial> before = new ArrayList<>();
            int[] hit = new int[3];
            for (int c = 1; c <= CAMPAIGNS; c++) {
                Map<String, Strategy> rules = draw(r, PER_CAMPAIGN);
                Map<String, List<Selection.Trial>> families = families(m, rules, start, costFactor);
                List<Selection.Finding> found = Selection.campaign(m, rules, families, Map.of(), before, c, start, m.days - 1, costFactor, 1_000, h);
                families.values().forEach(before::addAll);
                if (c == 1 && found.stream().anyMatch(f -> f.nominalP() <= 0.05)) {
                    hit[0] = 1;
                }
                double allowed = Selection.allowance(c);
                if (found.stream().anyMatch(f -> f.adjustedP() <= allowed)) {
                    hit[1] = 1;
                }
                if (found.stream().anyMatch(f -> f.outcome().equals("HOLDOUT_CANDIDATE"))) {
                    hit[2] = 1;
                }
            }
            return hit;
        }).toArray(int[][]::new);
        double[] rate = new double[3];
        for (int[] hit : hits) {
            for (int i = 0; i < 3; i++) {
                rate[i] += (double) hit[i] / histories;
            }
        }
        return new Null(name, histories, Selection.round(rate[0]), Selection.round(rate[1]), Selection.round(rate[2]));
    }

    private static final int LONG = 10;

    /**
     * The bound of the whole process is a sum: it holds for any number of campaigns if the chance reported by each one is honest with
     * all the earlier attempts on its back. So that is what is measured: how often the best of campaign c gets a chance under 5 % and
     * under 1 % when there is nothing to find. Free trading, the hardest case.
     */
    record Honest(String market, int histories, List<Double> under5, List<Double> under1, List<Double> tNeeded) {}

    private static void calibrate(Path out, int histories, Path panel) throws IOException {
        List<Honest> all = new ArrayList<>();
        all.add(honest("a market that pays for its risk", histories, s -> Synthetic.market(s, DAYS, 1.2, 0)));
        if (panel != null) {
            Market real = Market.read(panel);
            all.add(honest("real days shuffled", histories,
                    s -> Synthetic.shuffled(real, Selection.index(real, "2020-01-01"), real.days - 1, 1, s)));
        }
        JSON.writeValue(out.toFile(), all);
        all.forEach(System.out::println);
    }

    static Honest honest(String name, int histories, LongFunction<Market> source) {
        double[][] x = IntStream.range(0, histories).parallel().mapToObj(h -> {
            Market m = source.apply(9_000_011L * (h + 1));
            int start = m.firstDayWith(Selection.START_ASSETS);
            Random r = new Random(h);
            List<Selection.Trial> all = new ArrayList<>();
            double[] row = new double[2 * LONG];
            for (int c = 0; c < LONG; c++) {
                Map<String, List<Selection.Trial>> families = families(m, draw(r, PER_CAMPAIGN), start, 0);
                families.values().forEach(all::addAll);
                double[] luck = Selection.bestOfLuck(all, 1_000, h);
                row[c] = families.values().stream().mapToDouble(f -> Selection.chance(luck, f.get(0).t())).min().orElseThrow();
                row[LONG + c] = luck[950];
            }
            return row;
        }).toArray(double[][]::new);
        List<Double> five = new ArrayList<>();
        List<Double> one = new ArrayList<>();
        List<Double> needed = new ArrayList<>();
        for (int c = 0; c < LONG; c++) {
            int at = c;
            five.add(Selection.round(java.util.Arrays.stream(x).filter(r -> r[at] <= 0.05).count() / (double) histories));
            one.add(Selection.round(java.util.Arrays.stream(x).filter(r -> r[at] <= 0.01).count() / (double) histories));
            needed.add(Selection.round(java.util.Arrays.stream(x).mapToDouble(r -> r[LONG + at]).average().orElseThrow()));
        }
        return new Honest(name, histories, five, one, needed);
    }

    /** The right rule among nineteen drawn at random, in the first campaign. */
    static Seen sees(double planted, int histories) {
        Strategy right = new Preserved(new Rule(Rule.Kind.RETURN_SIGN, 90, 0, 0, 0, 0, 10, false, 1), 10, 0); // the risk criteria count too
        double[][] x = IntStream.range(0, histories).parallel().mapToObj(h -> {
            Market m = Synthetic.market(7_000_003L * (h + 1), DAYS, 1.2, planted);
            int start = m.firstDayWith(Selection.START_ASSETS);
            Map<String, Strategy> rules = draw(new Random(h), PER_CAMPAIGN - 1);
            rules.put("right", right);
            Map<String, List<Selection.Trial>> families = families(m, rules, start, 1);
            Selection.Finding f = Selection.campaign(m, rules, families, Map.of(), List.of(), 1, start, m.days - 1, 1, 1_000, h).get(PER_CAMPAIGN - 1);
            return new double[] {Statistics.sharpe(families.get("right").get(0).edge()) * Math.sqrt(365), f.outcome().equals("HOLDOUT_CANDIDATE") ? 1 : 0,
                    f.adjustedP() <= Selection.allowance(1) ? 1 : 0};
        }).toArray(double[][]::new);
        double[] mean = new double[3];
        for (double[] row : x) {
            for (int i = 0; i < 3; i++) {
                mean[i] += row[i] / histories;
            }
        }
        return new Seen(planted, histories, Selection.round(mean[0]), Selection.round(mean[1]), Selection.round(mean[2]));
    }

    private static Map<String, Strategy> draw(Random r, int n) {
        Map<String, Strategy> out = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            out.put("h" + i, Rule.random(r));
        }
        return out;
    }

    private static Map<String, List<Selection.Trial>> families(Market m, Map<String, Strategy> rules, int start, double costFactor) {
        Map<String, List<Selection.Trial>> out = new LinkedHashMap<>();
        rules.forEach((id, rule) -> out.put(id, rule.family().stream().map(x -> Selection.trial(m, x, start, m.days - 1, Selection.CAPITAL, costFactor)).toList()));
        return out;
    }
}
