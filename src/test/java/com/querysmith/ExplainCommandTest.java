package com.querysmith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * `querysmith explain` against the test database, end to end. The app login
 * plays a small workload once, each query shaped like a case in the lab:
 *
 * <pre>
 *   ex_orders     30,000 orders: customer 1 has 20,000, customers 3 to
 *                 10002 have one each. Statistics fresh.
 *   ex_customers  1,000 customers, emails with capitals in them
 *   ex_tickets    1,000 tickets, all open, when its statistics were taken;
 *                 19,000 more since, nearly all closed. Statistics stale.
 * </pre>
 *
 * The tests find each query by its text in the list, as `top --user app`
 * would number it.
 */
class ExplainCommandTest {

    static final String BY_CUSTOMER = "SELECT id FROM ex_orders WHERE customer_id = $1 ORDER BY id DESC LIMIT $2";
    static final String BY_EMAIL = "SELECT id FROM ex_customers WHERE lower(email) = $1";
    static final String WRITE = "UPDATE ex_orders SET status = $1 WHERE id = $2";
    static final String ROW_LOCK = "SELECT id FROM ex_orders WHERE id = $1 FOR UPDATE";
    // Every pair of one customer's orders: none to speak of for a typical
    // customer, 400 million for customer 1.
    static final String PAIRS = "SELECT count(*) FROM ex_orders a JOIN ex_orders b ON b.customer_id = a.customer_id"
            + " WHERE a.customer_id = $1";
    static final String SLEEP = "SELECT pg_sleep($1)";
    static final String TICKETS = "SELECT count(*) FROM ex_tickets WHERE status = $1";

    @BeforeAll
    static void playWorkload() throws SQLException {
        String[] tables = {
            "CREATE TABLE ex_orders (id int PRIMARY KEY, customer_id int, status text) WITH (autovacuum_enabled = false)",
            """
            INSERT INTO ex_orders
            SELECT g, CASE WHEN g <= 20000 THEN 1 ELSE g - 19998 END,
                   CASE WHEN g % 10 = 0 THEN 'shipped' ELSE 'delivered' END
            FROM generate_series(1, 30000) g""",
            "CREATE TABLE ex_customers (id int PRIMARY KEY, email text)",
            "INSERT INTO ex_customers SELECT g, 'User' || g || '@Example.com' FROM generate_series(1, 1000) g",
            "CREATE TABLE ex_tickets (id int, status text) WITH (autovacuum_enabled = false)",
            "INSERT INTO ex_tickets SELECT g, 'open' FROM generate_series(1, 1000) g",
            "SELECT pg_stat_force_next_flush()",
            "ANALYZE ex_orders, ex_customers, ex_tickets",
            """
            INSERT INTO ex_tickets
            SELECT g, CASE WHEN g % 100 = 0 THEN 'open' ELSE 'closed' END FROM generate_series(1001, 20000) g""",
            "SELECT pg_stat_force_next_flush()",
            "GRANT SELECT ON ex_orders, ex_customers, ex_tickets TO tool",
            "GRANT SELECT ON ex_orders, ex_customers, ex_tickets TO app",
            "GRANT UPDATE ON ex_orders TO app",
            "SELECT pg_stat_statements_reset()",
        };
        try (Connection admin = TestDatabase.connect("postgres")) {
            for (String sql : tables) {
                TestDatabase.execute(admin, sql);
            }
        }
        try (Connection app = TestDatabase.connect("app")) {
            // Always customer 1, so 5 rows a call: the LIMIT comes out as 5.
            for (int i = 0; i < 4; i++) {
                TestDatabase.execute(app, "SELECT id FROM ex_orders WHERE customer_id = 1 ORDER BY id DESC LIMIT 5");
            }
            TestDatabase.execute(app, "SELECT id FROM ex_customers WHERE lower(email) = 'user7@example.com'");
            // id 0 does not exist: recorded, nothing changed.
            TestDatabase.execute(app, "UPDATE ex_orders SET status = 'changed' WHERE id = 0");
            TestDatabase.execute(app, "SELECT id FROM ex_orders WHERE id = 7 FOR UPDATE");
            // Recorded as fast, played with a typical customer.
            TestDatabase.execute(app, PAIRS.replace("$1", "5000"));
            TestDatabase.execute(app, "SELECT pg_sleep(0.3)");
            TestDatabase.execute(app, "SELECT count(*) FROM ex_tickets WHERE status = 'closed'");
        }
    }

    @Test
    void readIsTimedAtItsCommonestThenItsTypicalValue() throws SQLException {
        String out = explain(BY_CUSTOMER);

        assertTrue(out.contains("rows per call: 20 rows over 4 calls"), out);
        List<String> runs = matches(out, "Measured with \\$1 = (\\d+), \\$2 = 5");
        assertEquals(2, runs.size(), out);
        assertEquals("1", runs.get(0));
        assertFalse(runs.get(1).equals("1"), out);
        assertEquals(2, count(out, "Execution Time"), out);
        assertFalse(out.contains("Estimated"), out);
    }

    @Test
    void writeIsNeverSent() throws SQLException {
        String out = explain(WRITE);

        assertTrue(out.contains("Not run: it starts with UPDATE"), out);
        assertFalse(out.contains("Measured"), out);
        assertFalse(out.contains("Estimated"), out);
        assertEquals(0, adminCount("SELECT count(*) FROM ex_orders WHERE status = 'changed'"));
    }

    @Test
    void dollarThatCannotBeFilledGetsThePlanWithoutValues() throws SQLException {
        String out = explain(BY_EMAIL);

        assertTrue(out.contains("$1  not filled  Filter: (lower(ex_customers.email) = $1)"), out);
        assertTrue(out.contains("Estimated, without values"), out);
        assertFalse(out.contains("actual time"), out);
    }

    // The commonest customer's run is stopped; the typical one is still
    // measured, and the whole thing is done in a few seconds.
    @Test
    void runPastTheLimitIsStoppedAndTheOtherIsStillMeasured() throws SQLException {
        long start = System.nanoTime();
        String out = explain(PAIRS, "--timeout", "0.5");
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertTrue(out.contains("Stopped with $1 = 1: still running after 0.5 s, the limit."), out);
        assertEquals(1, count(out, "Measured with $1 = "), out);
        assertTrue(took.compareTo(Duration.ofSeconds(10)) < 0, "took " + took);
    }

    // Recorded at 300 ms a run, over a 0.2 s limit: not looked at further,
    // just planned without values.
    @Test
    void queryAlreadySlowerThanTheLimitIsNotStarted() throws SQLException {
        String out = explain(SLEEP, "--timeout", "0.2");

        assertTrue(Pattern.compile("Not run: its runs average 30\\d\\.\\d ms, over the 0\\.2 s limit\\.")
                .matcher(out).find(), out);
        assertFalse(out.contains("Values for each $"), out);
        assertTrue(out.contains("Estimated, without values"), out);
    }

    // FOR UPDATE needs permission to change the table, which the tool's
    // login does not have, so even the plan is refused, with Postgres's reason.
    @Test
    void rowLockIsRefusedWithPostgresReason() throws SQLException {
        String out = explain(ROW_LOCK);

        assertTrue(out.contains("No plan: refused by Postgres: permission denied for table ex_orders"), out);
        assertFalse(out.contains("Measured"), out);
    }

    @Test
    void staleStatisticsAreAFindingAndTheSampleGivesTheValues() throws SQLException {
        String out = explain(TICKETS);

        assertTrue(out.contains("Finding: the statistics on ex_tickets are out of date"), out);
        assertTrue(out.contains("Seq Scan on ex_tickets expected 1 row per loop and returned 18,810."), out);
        assertTrue(out.contains("Measured with $1 = closed"), out);
        assertTrue(out.contains("Measured with $1 = open"), out);
    }

    @Test
    void numberPastTheEndOfTheListIsAnError() throws SQLException {
        Cli.Run run = Cli.run("explain", "999", "--db", TestDatabase.url("tool"), "--user", "app");

        assertEquals(1, run.exitCode());
        assertTrue(run.err().startsWith("querysmith: there is no query 999"), run.err());
    }

    @Test
    void loginThatCanChangeDataIsRefused() throws SQLException {
        Cli.Run run = Cli.run("explain", "1", "--db", TestDatabase.url("app"));

        assertEquals(1, run.exitCode());
        assertTrue(run.err().startsWith("querysmith: refusing to run as app"), run.err());
    }

    private static String explain(String query, String... options) throws SQLException {
        List<String> args = new ArrayList<>(List.of("explain", String.valueOf(rank(query)),
                "--db", TestDatabase.url("tool"), "--user", "app"));
        args.addAll(List.of(options));
        Cli.Run run = Cli.run(args.toArray(String[]::new));
        assertEquals(0, run.exitCode(), run.err());
        return run.out();
    }

    private static int rank(String query) throws SQLException {
        try (Connection tool = TestDatabase.connect("tool")) {
            List<QueryStat> listed = TopQueries.top(tool, 100, "app");
            for (int i = 0; i < listed.size(); i++) {
                if (listed.get(i).query().equals(query)) {
                    return i + 1;
                }
            }
        }
        throw new AssertionError("not recorded: " + query);
    }

    private static List<String> matches(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        List<String> found = new ArrayList<>();
        while (m.find()) {
            found.add(m.group(1));
        }
        return found;
    }

    private static long count(String text, String part) {
        return text.split(Pattern.quote(part), -1).length - 1;
    }

    private static long adminCount(String sql) throws SQLException {
        try (Connection admin = TestDatabase.connect("postgres");
             Statement st = admin.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
