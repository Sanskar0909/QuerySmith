package com.querysmith;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.Callable;

import com.querysmith.ExplainReport.Dollar;
import com.querysmith.ExplainReport.Explanation;
import com.querysmith.ExplainReport.Run;
import com.querysmith.ExplainReport.Value;
import com.querysmith.ParamFinder.CannotFill;
import com.querysmith.ParamFinder.Column;
import com.querysmith.ParamFinder.Limit;
import com.querysmith.ParamFinder.Param;
import com.querysmith.ParamFinder.Placeholders;
import com.querysmith.SafeRun.Outcome;
import com.querysmith.SafeRun.Plan;
import com.querysmith.Values.Pick;
import com.querysmith.Values.Picked;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Spec;

/**
 * {@code querysmith explain <n>}: a real, timed plan for query n of
 * {@code querysmith top}, got safely (docs/DESIGN.md, M3).
 *
 * <ol>
 *   <li>Only a read is tried (StatementCheck). A write gets nothing.</li>
 *   <li>A query whose runs already average more than the limit is not
 *       started, and gets its plan without values.</li>
 *   <li>What each $ is compared with comes from the plan without values
 *       (ParamFinder), and real values for it from the database
 *       (Values).</li>
 *   <li>Up to two runs, each one safe (SafeRun): every $ at its commonest
 *       value, then every $ at its typical one. The same values twice are
 *       run once.</li>
 *   <li>When a $ cannot be filled, or no run gives a plan, the plan without
 *       values instead, labelled estimated.</li>
 * </ol>
 *
 * Tested by ExplainCommandTest.
 */
@Command(
        name = "explain",
        mixinStandardHelpOptions = true,
        description = "Time one of the top queries with real values put back, safely.")
final class ExplainCommand implements Callable<Integer> {

    @Parameters(
            index = "0",
            paramLabel = "<n>",
            description = "Which query: its number in the list 'querysmith top' prints.")
    int number;

    @Option(
            names = "--db",
            paramLabel = "<jdbc-url>",
            defaultValue = "${env:QUERYSMITH_DB}",
            description = "JDBC URL of the database, user and password included. "
                    + "Defaults to the QUERYSMITH_DB environment variable.")
    String db;

    @Option(
            names = "--user",
            paramLabel = "<login>",
            description = "Count only this login's queries, as 'querysmith top --user' lists them.")
    String user;

    @Option(
            names = "--timeout",
            paramLabel = "<seconds>",
            defaultValue = "5",
            description = "How long each run may take. A query whose runs already average longer "
                    + "is not started. Default: ${DEFAULT-VALUE}.")
    double timeoutSeconds;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() throws SQLException {
        if (db == null || db.isBlank()) {
            throw new ParameterException(spec.commandLine(), "Missing --db, and QUERYSMITH_DB is not set");
        }
        if (number < 1) {
            throw new ParameterException(spec.commandLine(), "<n> must be at least 1");
        }
        // Below 1 ms, statement_timeout would be set to 0, which means no limit at all.
        if (timeoutSeconds < 0.01) {
            throw new ParameterException(spec.commandLine(), "--timeout must be at least 0.01");
        }
        Duration limit = Duration.ofMillis(Math.round(timeoutSeconds * 1000));

        PrintWriter out = spec.commandLine().getOut();
        PrintWriter err = spec.commandLine().getErr();
        try (Connection conn = Database.connect(db)) {
            Database.Connected connected = Database.connected(conn);
            out.printf("%s%n%n", connected.line());

            List<String> changeable = LoginCheck.changeableTables(conn);
            if (!changeable.isEmpty()) {
                out.flush();
                err.print(TopReport.refusal(connected.login(), changeable));
                err.flush();
                return 1;
            }

            List<QueryStat> listed = TopQueries.top(conn, number, user);
            if (listed.size() < number) {
                out.flush();
                err.printf("querysmith: there is no query %d: 'querysmith top%s' lists %d%n", number,
                        user == null ? "" : " --user " + user, listed.size());
                err.flush();
                return 1;
            }
            QueryStat stat = listed.get(number - 1);
            out.print(ExplainReport.report(number, stat, explain(conn, stat, limit), limit));
            out.flush();
        }
        return 0;
    }

    /** Everything above, for one query. */
    static Explanation explain(Connection conn, QueryStat stat, Duration limit) throws SQLException {
        String query = stat.query();
        if (!StatementCheck.isRead(query)) {
            return new Explanation("Not run: it starts with " + StatementCheck.firstWord(query)
                    + ", and only reads are tried (SELECT, WITH, VALUES). Anything else gets no plan on the"
                    + " live database, not even an estimated one: a read-only login may not plan what it"
                    + " may not run.",
                    List.of(), List.of(), null);
        }
        if (stat.meanMs() > limit.toMillis()) {
            return new Explanation(String.format(Locale.ROOT,
                    "Not run: its runs average %s, over the %s limit.",
                    TopReport.duration(stat.meanMs()), ExplainReport.seconds(limit)),
                    List.of(), List.of(), SafeRun.genericPlan(conn, query, limit));
        }

        Outcome json = SafeRun.genericPlanJson(conn, query, limit);
        if (!(json instanceof Plan plan)) {
            return new Explanation(null, List.of(), List.of(), json);
        }
        List<Param> params = ParamFinder.find(query, plan.text());

        List<Dollar> dollars;
        try {
            // Reading a sample of a table takes a lock like any read, so
            // under the same guards as a run.
            dollars = SafeRun.guarded(conn, limit, () -> dollars(conn, stat, params));
        } catch (SQLException e) {
            String why = switch (String.valueOf(e.getSQLState())) {
                case "57014" -> "reading them took longer than " + ExplainReport.seconds(limit) + ", the limit";
                case "55P03" -> "a table was locked by another session";
                case "42501" -> e.getMessage().replaceFirst("^ERROR: ", "");
                default -> throw e;
            };
            return new Explanation("The values could not be read: " + why + ".", List.of(), List.of(),
                    SafeRun.genericPlan(conn, query, limit));
        }
        if (dollars.stream().anyMatch(d -> d.values().isEmpty())) {
            return new Explanation(ExplainReport.NOT_FILLED, dollars, List.of(), SafeRun.genericPlan(conn, query, limit));
        }

        Placeholders placeholders = ParamFinder.placeholders(query);
        List<Run> runs = new ArrayList<>();
        for (List<String> values : valueSets(dollars)) {
            Map<Integer, String> byNumber = new HashMap<>();
            for (int i = 0; i < dollars.size(); i++) {
                byNumber.put(dollars.get(i).number(), values.get(i));
            }
            List<String> inOrder = placeholders.numbers().stream().map(byNumber::get).toList();
            runs.add(new Run(values, SafeRun.explainAnalyze(conn, placeholders.query(), inOrder, limit)));
        }
        boolean measured = runs.stream().anyMatch(r -> r.outcome() instanceof Plan);
        return new Explanation(null, dollars, runs, measured ? null : SafeRun.genericPlan(conn, query, limit));
    }

    // Every $ at its first value (the commonest, when it has one), then every
    // $ at its second (the typical or least common), or its first again
    // when it has only one.
    private static List<List<String>> valueSets(List<Dollar> dollars) {
        List<String> first = dollars.stream().map(d -> d.values().get(0).value()).toList();
        List<String> second = dollars.stream().map(d -> d.values().get(Math.min(1, d.values().size() - 1)).value()).toList();
        return first.equals(second) ? List.of(first) : List.of(first, second);
    }

    private static List<Dollar> dollars(Connection conn, QueryStat stat, List<Param> params) throws SQLException {
        List<Dollar> dollars = new ArrayList<>();
        for (Param param : params) {
            dollars.add(switch (param) {
                case Column c -> {
                    String name = ("public".equals(c.schema()) ? "" : c.schema() + ".") + c.table();
                    Picked picked = Values.pick(conn, c.schema(), c.table(), c.column());
                    List<Value> values = picked.picks().stream().map(p -> new Value(p.value(), why(p))).toList();
                    String none = picked.sampled()
                            ? "a sample of " + name + " found no values in " + c.column()
                            : "pg_stats holds no values for " + name + "." + c.column();
                    yield new Dollar(c.number(), name + "." + c.column(), values, values.isEmpty() ? none : null,
                            picked.sampled() ? name : null);
                }
                case Limit l -> {
                    OptionalLong value = Values.limit(stat);
                    List<Value> values = value.isEmpty() ? List.of() : List.of(new Value(String.valueOf(value.getAsLong()),
                            String.format(Locale.ROOT, "rows per call: %,d rows over %,d calls", stat.rows(), stat.calls())));
                    yield new Dollar(l.number(), "LIMIT", values, "LIMIT, but the query has never returned a row", null);
                }
                case CannotFill f -> new Dollar(f.number(), f.where(), List.of(), f.where(), null);
            });
        }
        return dollars;
    }

    private static String why(Pick pick) {
        return switch (pick.kind()) {
            case COMMONEST -> "commonest";
            case TYPICAL -> "typical";
            case LEAST_COMMON -> "least common";
        };
    }
}
