package com.querysmith;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import com.querysmith.HypoIndex.Comparison;
import com.querysmith.HypoIndex.Created;
import com.querysmith.ParamFinder.CannotFill;
import com.querysmith.ParamFinder.Column;
import com.querysmith.ParamFinder.Limit;
import com.querysmith.ParamFinder.Param;
import com.querysmith.ParamFinder.Placeholders;
import com.querysmith.SafeRun.Outcome;
import com.querysmith.SafeRun.Plan;
import com.querysmith.Values.Pick;
import com.querysmith.Values.Picked;

/**
 * Evaluates a candidate {@code CREATE INDEX} statement against a list of top
 * queries using HypoPG pretend indexes (docs/DESIGN.md, M5).
 *
 * Each readable query is prepared into one or two {@link Target}s (commonest
 * and typical values when fillable, or generic plan when not), then planned
 * before and after creating the pretend index so both wins and regressions show
 * up in one pass.
 *
 * Tested by TryCommandTest.
 */
final class IndexTester {

    private IndexTester() {}

    /**
     * One query+values combination to plan before and after the pretend index.
     *
     * @param rank             1-based position in {@code querysmith top}
     * @param stat             the query's stats from pg_stat_statements
     * @param valueLabel       human label like "$1 = 1, $2 = 20", or "generic plan"
     * @param sqlWithQuestions SQL with {@code ?} placeholders when {@code values != null}; null for generic plan
     * @param values           bound values in {@code ?} order, or null to use {@code EXPLAIN (GENERIC_PLAN)}
     */
    record Target(int rank, QueryStat stat, String valueLabel, String sqlWithQuestions, List<String> values) {}

    /** Evaluation result for one {@link Target}. */
    record TargetResult(Target target, Comparison comparison) {}

    /** Full result of testing one pretend index against the top queries. */
    record Evaluation(String ddl, Created created, List<TargetResult> results, int skippedWrites) {}

    /**
     * Turns the top queries into concrete {@link Target}s using M3's
     * {@link StatementCheck}, {@link ParamFinder}, and {@link Values}.
     * Non-read statements (writes) are skipped and counted.
     */
    static Prepared prepareTargets(Connection conn, List<QueryStat> stats, Duration limit) throws SQLException {
        List<Target> targets = new ArrayList<>();
        int skippedWrites = 0;

        for (int i = 0; i < stats.size(); i++) {
            int rank = i + 1;
            QueryStat stat = stats.get(i);
            String query = stat.query();
            if (!StatementCheck.isRead(query)) {
                skippedWrites++;
                continue;
            }

            Outcome generic = SafeRun.genericPlanJson(conn, query, limit);
            if (!(generic instanceof Plan plan)) {
                continue;
            }
            List<Param> params = ParamFinder.find(query, plan.text());
            if (params.isEmpty()) {
                targets.add(new Target(rank, stat, "no parameters", query, List.of()));
                continue;
            }

            List<List<String>> valueSets = resolveValueSets(conn, stat, params, limit);
            if (valueSets == null) {
                targets.add(new Target(rank, stat, "generic plan", null, null));
                continue;
            }

            Placeholders placeholders = ParamFinder.placeholders(query);
            for (List<String> values : valueSets) {
                Map<Integer, String> byNumber = new HashMap<>();
                List<String> labelParts = new ArrayList<>();
                for (int p = 0; p < params.size(); p++) {
                    int num = params.get(p).number();
                    byNumber.put(num, values.get(p));
                    labelParts.add("$" + num + " = " + values.get(p));
                }
                List<String> inOrder = placeholders.numbers().stream().map(byNumber::get).toList();
                targets.add(new Target(rank, stat, String.join(", ", labelParts), placeholders.query(), inOrder));
            }
        }
        return new Prepared(targets, skippedWrites);
    }

    record Prepared(List<Target> targets, int skippedWrites) {}

    private static List<List<String>> resolveValueSets(
            Connection conn, QueryStat stat, List<Param> params, Duration limit) throws SQLException {
        List<List<String>> perParam = new ArrayList<>();
        try {
            SafeRun.guarded(conn, limit, () -> {
                for (Param param : params) {
                    List<String> vals = switch (param) {
                        case Column c -> {
                            Picked picked = Values.pick(conn, c.schema(), c.table(), c.column());
                            yield picked.picks().stream().map(Pick::value).toList();
                        }
                        case Limit _ -> {
                            OptionalLong v = Values.limit(stat);
                            yield v.isEmpty() ? List.of() : List.of(String.valueOf(v.getAsLong()));
                        }
                        case CannotFill _ -> List.of();
                    };
                    perParam.add(vals);
                }
                return null;
            });
        } catch (SQLException e) {
            return null;
        }
        if (perParam.stream().anyMatch(List::isEmpty)) {
            return null;
        }
        List<String> first = perParam.stream().map(List::getFirst).toList();
        List<String> second = perParam.stream().map(v -> v.get(Math.min(1, v.size() - 1))).toList();
        return first.equals(second) ? List.of(first) : List.of(first, second);
    }

    /** Get the plain JSON plan for one Target without executing it, or null if planning failed. */
    static String planJson(Connection conn, Target target, Duration limit) throws SQLException {
       Outcome outcome = null;
        if (target.values() == null) {
            outcome = SafeRun.genericPlanJson(conn, target.stat().query(), limit);
       } else {
           outcome = SafeRun.explainJson(conn, target.sqlWithQuestions(), target.values(), limit);
       }

        if (outcome instanceof Plan)
            return ((Plan) outcome).text();

        return null;
    }

    /** Plan every target before and after creating the pretend index, returning all comparisons. */
    static Evaluation evaluate(Connection conn, String ddl, Prepared prepared, Duration limit) throws SQLException {
        record Baseline(Target target, double beforeCost){};
        List<Baseline> baselines = new ArrayList<>();
        for (Target target : prepared.targets()) {
            String beforeJson = planJson(conn, target, limit);
            if (beforeJson == null)
                continue;
            else {
                double v = HypoIndex.totalCost(beforeJson);
                baselines.add(new Baseline(target, v));
            }
        }

        return HypoIndex.withPretendIndex(conn, ddl, created -> {
            List<TargetResult> targetResults = new ArrayList<>();
            for (Baseline baseline: baselines) {
                String afterJson = planJson(conn, baseline.target(), limit);
                if (afterJson == null)
                    continue;
                else {
                    boolean usedIndex = HypoIndex.usesIndex(afterJson, created.name());
                    double afterCost = HypoIndex.totalCost(afterJson);
                    targetResults.add(new TargetResult(baseline.target(), HypoIndex.compare(baseline.beforeCost(), afterCost, usedIndex)));
                }
            }

            return new Evaluation(ddl, created, targetResults, prepared.skippedWrites);
        });

    }
}
