package com.querysmith;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;

import com.querysmith.IndexTester.Evaluation;
import com.querysmith.IndexTester.Prepared;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/**
 * {@code querysmith try "CREATE INDEX ..."}: tests a pretend index via HypoPG
 * against the top queries and reports estimated cost changes and regressions
 * (docs/DESIGN.md, M5).
 *
 * Tested by TryCommandTest.
 */
@Command(
        name = "try",
        mixinStandardHelpOptions = true,
        description = "Test a pretend CREATE INDEX against the top queries (estimated, via HypoPG).")
final class TryCommand implements Callable<Integer> {

    @Parameters(
            index = "0",
            paramLabel = "<create-index-sql>",
            description = "The CREATE INDEX statement to test as a pretend index.")
    String ddl;

    @Option(
            names = "--db",
            paramLabel = "<jdbc-url>",
            defaultValue = "${env:QUERYSMITH_DB}",
            description = "JDBC URL of the database, user and password included. "
                    + "Defaults to the QUERYSMITH_DB environment variable.")
    String db;

    @Option(
            names = "--top",
            paramLabel = "<n>",
            defaultValue = "10",
            description = "How many top queries to test against. Default: ${DEFAULT-VALUE}.")
    int top;

    @Option(
            names = "--user",
            paramLabel = "<login>",
            description = "Only test against this login's queries, as 'querysmith top --user' lists them.")
    String user;

    @Option(
            names = "--timeout",
            paramLabel = "<seconds>",
            defaultValue = "5",
            description = "How long each planning step may take. Default: ${DEFAULT-VALUE}.")
    double timeoutSeconds;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() throws SQLException {
        if (db == null || db.isBlank()) {
            throw new ParameterException(spec.commandLine(), "Missing --db, and QUERYSMITH_DB is not set");
        }
        if (top < 1) {
            throw new ParameterException(spec.commandLine(), "--top must be at least 1");
        }
        if (timeoutSeconds < 0.01) {
            throw new ParameterException(spec.commandLine(), "--timeout must be at least 0.01");
        }
        if (!HypoIndex.isCreateIndex(ddl)) {
            throw new ParameterException(spec.commandLine(),
                    "Only a single CREATE [UNIQUE] INDEX statement is allowed");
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

            List<QueryStat> stats = TopQueries.top(conn, top, user);
            if (stats.isEmpty()) {
                out.println("No queries recorded yet in pg_stat_statements.");
                out.flush();
                return 0;
            }

            Prepared prepared = IndexTester.prepareTargets(conn, stats, limit);
            Evaluation evaluation = IndexTester.evaluate(conn, ddl, prepared, limit);
            out.print(TryReport.report(evaluation));
            out.flush();
        }
        return 0;
    }
}
