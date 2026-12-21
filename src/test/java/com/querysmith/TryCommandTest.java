package com.querysmith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TryCommandTest {

    @BeforeAll
    static void setUpWorkload() throws SQLException {
        String[] ddl = {
            "CREATE TABLE try_orders (id int PRIMARY KEY, customer_id int, status text)",
            """
            INSERT INTO try_orders
            SELECT g,
                   CASE WHEN g <= 20000 THEN 1 ELSE g - 19998 END,
                   CASE WHEN g % 10 = 0 THEN 'refunded' ELSE 'delivered' END
            FROM generate_series(1, 30000) g""",
            "CREATE TABLE try_customers (id int PRIMARY KEY, email text)",
            "INSERT INTO try_customers SELECT g, 'User' || g || '@Example.com' FROM generate_series(1, 5000) g",
            "ANALYZE try_orders, try_customers",
            "GRANT SELECT ON try_orders, try_customers TO tool",
            "GRANT SELECT, UPDATE ON try_orders TO app",
            "GRANT SELECT ON try_customers TO app",
            "SELECT pg_stat_statements_reset()"
        };
        try (Connection admin = TestDatabase.connect("postgres")) {
            for (String sql : ddl) {
                TestDatabase.execute(admin, sql);
            }
        }
        try (Connection app = TestDatabase.connect("app")) {
            TestDatabase.execute(app, "SELECT id FROM try_orders WHERE customer_id = 1 ORDER BY id DESC LIMIT 10");
            TestDatabase.execute(app, "SELECT count(*) FROM try_orders WHERE status = 'delivered'");
            TestDatabase.execute(app, "SELECT id FROM try_customers WHERE lower(email) = 'user42@example.com'");
            TestDatabase.execute(app, "UPDATE try_orders SET status = 'delivered' WHERE id = 0");
        }
    }

    @Test
    void goodIndexImprovesTargetLeavesOtherQueriesUnchangedAndSkipsWrite() throws SQLException {
        Cli.Run run = Cli.run("try", "CREATE INDEX ON try_orders (customer_id, id DESC)",
                "--db", TestDatabase.url("tool"), "--user", "app", "--top", "10");

        assertEquals(0, run.exitCode(), run.err());
        assertTrue(run.out().contains("Worth measuring:"), run.out());
        assertTrue(run.out().contains("Improved"), run.out());
        assertTrue(run.out().contains("used index"), run.out());
        assertTrue(run.out().contains("write statement") && run.out().contains("skipped"), run.out());

        // Verify no pretend index leaked on a fresh check.
        try (Connection tool = TestDatabase.connect("tool");
             Statement st = tool.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM hypopg_list_indexes")) {
            rs.next();
            assertEquals(0, rs.getInt(1));
        }
    }

    @Test
    void expressionIndexImprovesUnfillableQueryViaGenericPlan() throws SQLException {
        Cli.Run run = Cli.run("try", "CREATE INDEX ON try_customers (lower(email))",
                "--db", TestDatabase.url("tool"), "--user", "app", "--top", "10");

        assertEquals(0, run.exitCode(), run.err());
        assertTrue(run.out().contains("Worth measuring:"), run.out());
        assertTrue(run.out().contains("(generic plan)"), run.out());
    }

    @Test
    void unusedIndexIsReportedAsRejected() throws SQLException {
        Cli.Run run = Cli.run("try", "CREATE INDEX ON try_customers (id, email) WHERE id < 0",
                "--db", TestDatabase.url("tool"), "--user", "app", "--top", "10");

        assertEquals(0, run.exitCode(), run.err());
        assertTrue(run.out().contains("Rejected: the planner did not use this index"), run.out());
    }

    @Test
    void nonCreateIndexDdlIsAUsageError() throws SQLException {
        Cli.Run run = Cli.run("try", "DROP TABLE try_orders", "--db", TestDatabase.url("tool"));

        assertEquals(2, run.exitCode());
        assertTrue(run.err().contains("Only a single CREATE [UNIQUE] INDEX statement is allowed"), run.err());
    }

    @Test
    void writeCapableLoginIsRefused() throws SQLException {
        Cli.Run run = Cli.run("try", "CREATE INDEX ON try_orders (customer_id)",
                "--db", TestDatabase.url("app"));

        assertEquals(1, run.exitCode());
        assertTrue(run.err().startsWith("querysmith: refusing to run as app"), run.err());
    }
}
