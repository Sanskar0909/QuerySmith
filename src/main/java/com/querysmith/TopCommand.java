package com.querysmith;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.Callable;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Spec;

@Command(
        name = "top",
        mixinStandardHelpOptions = true,
        description = "List the queries costing the database the most.")
final class TopCommand implements Callable<Integer> {

    // Read from an environment variable when not given, so a password in the
    // URL does not have to be typed into the shell history every time.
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
            description = "How many queries to list, worst first. Default: ${DEFAULT-VALUE}.")
    int top;

    @Option(
            names = "--user",
            paramLabel = "<login>",
            description = "Only list the queries run by this login, for example the application's. "
                    + "Shares stay out of every login's time.")
    String user;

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

        PrintWriter out = spec.commandLine().getOut();
        PrintWriter err = spec.commandLine().getErr();
        try (Connection conn = Database.connect(db)) {
            Database.Connected connected = Database.connected(conn);
            String login = connected.login();
            out.printf("%s%n%n", connected.line());

            // Before anything else is run: docs/DESIGN.md, M2.
            List<String> changeable = LoginCheck.changeableTables(conn);
            if (!changeable.isEmpty()) {
                err.print(TopReport.refusal(login, changeable));
                err.flush();
                return 1;
            }

            out.print(TopReport.report(TopQueries.top(conn, top, user), user, login));
            // print() does not flush on its own, and main() exits straight after.
            out.flush();
        }
        return 0;
    }
}
