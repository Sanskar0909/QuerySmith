package com.querysmith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.querysmith.ParamFinder.CannotFill;
import com.querysmith.ParamFinder.Column;
import com.querysmith.ParamFinder.Limit;
import com.querysmith.ParamFinder.Param;
import com.querysmith.ParamFinder.Placeholders;

/**
 * M3: ParamFinder, what each $1 is. Every plan here is a real one, from the
 * test database, for queries shaped like the lab's. The tables can stay
 * empty: a plan without values is all guesses anyway.
 */
class ParamFinderTest {

    @BeforeAll
    static void makeTables() throws SQLException {
        String[] statements = {
            "CREATE TABLE pf_orders (id int PRIMARY KEY, customer_id int, status text, email varchar(50),"
                    + " created_at timestamptz)",
            "CREATE INDEX ON pf_orders (customer_id)",
            "CREATE TABLE pf_customers (id int PRIMARY KEY, email text)",
            // Capitals and a space: only readable in quotes, as in "SupportTickets".
            "CREATE TABLE \"PF Tickets\" (id int, \"Status\" text)",
            "GRANT SELECT ON pf_orders, pf_customers, \"PF Tickets\" TO tool",
        };
        try (Connection admin = TestDatabase.connect("postgres")) {
            for (String sql : statements) {
                TestDatabase.execute(admin, sql);
            }
        }
    }

    // Seq Scan on public.pf_orders / Filter: (pf_orders.status = $1)
    @Test
    void columnComparedWithEqualsIsFilledFromIt() throws SQLException {
        assertEquals(List.of(new Column(1, "public", "pf_orders", "status")),
                find("SELECT id FROM pf_orders WHERE status = $1"));
    }

    // Seq Scan on public."PF Tickets" t / Filter: (t."Status" = $1)
    @Test
    void aliasIsTracedToItsTable() throws SQLException {
        assertEquals(List.of(new Column(1, "public", "PF Tickets", "Status")), find("""
                SELECT c.email FROM "PF Tickets" AS t JOIN pf_customers AS c ON c.id = t.id
                WHERE t."Status" = $1"""));
    }

    // ($1 = pf_orders.status), and a varchar changed to text to be compared:
    // ((pf_orders.email)::text = $2). Both are still the column itself.
    @Test
    void eitherWayRoundAndThroughATypeChange() throws SQLException {
        assertEquals(List.of(new Column(1, "public", "pf_orders", "status"),
                        new Column(2, "public", "pf_orders", "email")),
                find("SELECT id FROM pf_orders WHERE $1 = status AND email = $2"));
    }

    @Test
    void indexConditionCountsLikeAFilter() throws SQLException {
        String query = "SELECT id FROM pf_orders WHERE customer_id = $1";
        assertTrue(plan(query).contains("Index Cond"), plan(query));

        assertEquals(List.of(new Column(1, "public", "pf_orders", "customer_id")), find(query));
    }

    // A LIMIT is never in the plan: the query text is the only place it shows.
    @Test
    void limitAtTheEndIsFound() throws SQLException {
        assertEquals(List.of(new Column(1, "public", "pf_orders", "status"), new Limit(2)),
                find("SELECT id FROM pf_orders WHERE status = $1 ORDER BY created_at LIMIT $2"));
    }

    // Nothing records which page of results a user asked for.
    @Test
    void offsetCannotBeFilled() throws SQLException {
        assertEquals(List.of(new Limit(1), new CannotFill(2, "OFFSET $2")),
                find("SELECT id FROM pf_orders ORDER BY id LIMIT $1 OFFSET $2"));
    }

    // Rows per call counts what the whole query returned: one row, whatever
    // the inner LIMIT is.
    @Test
    void limitInsideTheQueryIsNotTheQuerysOwn() throws SQLException {
        Param param = find("SELECT count(*) FROM (SELECT id FROM pf_orders ORDER BY id LIMIT $1) AS firsts").get(0);

        assertInstanceOf(CannotFill.class, param);
    }

    // As for lower(email) = $1 in the lab: compared with the lowercased
    // email, which has no statistics of its own.
    @Test
    void comparedWithAFunctionCannotBeFilled() throws SQLException {
        CannotFill param = assertInstanceOf(CannotFill.class,
                find("SELECT id FROM pf_customers WHERE lower(email) = $1").get(0));

        assertTrue(param.where().startsWith("Filter: "), param.where());
        assertTrue(param.where().contains("lower(pf_customers.email) = $1"), param.where());
    }

    @Test
    void rangeCannotBeFilled() throws SQLException {
        assertInstanceOf(CannotFill.class,
                find("SELECT count(*) FROM pf_orders WHERE created_at >= to_timestamp($1)").get(0));
    }

    // Not compared with anything: the planted pg_sleep(600) of the final check.
    @Test
    void usedOutsideAComparisonCannotBeFilled() throws SQLException {
        CannotFill param = assertInstanceOf(CannotFill.class, find("SELECT pg_sleep($1)").get(0));

        assertTrue(param.where().contains("pg_sleep($1)"), param.where());
    }

    @Test
    void comparedWithTwoColumnsCannotBeFilled() throws SQLException {
        assertEquals(List.of(new CannotFill(1, "compared with pf_orders.customer_id and pf_orders.id")),
                find("SELECT id FROM pf_orders WHERE customer_id = $1 OR id = $1"));
    }

    // recent is a WITH query's result, not a table: no statistics to read.
    @Test
    void comparedWithAColumnOfAWithQueryCannotBeFilled() throws SQLException {
        assertInstanceOf(CannotFill.class, find("""
                WITH recent AS MATERIALIZED (SELECT customer_id FROM pf_orders)
                SELECT count(*) FROM recent WHERE customer_id = $1""").get(0));
    }

    @Test
    void dollarsBecomeQuestionMarksInTheOrderTheyAppear() {
        assertEquals(new Placeholders("SELECT id FROM t WHERE b = ? AND a = ? AND c = ?", List.of(2, 1, 2)),
                ParamFinder.placeholders("SELECT id FROM t WHERE b = $2 AND a = $1 AND c = $2"));
    }

    @Test
    void dollarTenIsNotDollarOne() {
        assertEquals(List.of(1, 10), ParamFinder.placeholders("SELECT $1, $10").numbers());
    }

    // The driver would take a ? for a placeholder; ?? reaches Postgres as ?.
    @Test
    void questionMarkAlreadyInTheQueryIsWrittenTwice() {
        assertEquals(new Placeholders("SELECT id FROM t WHERE doc ?? ? AND n = ?", List.of(1, 2)),
                ParamFinder.placeholders("SELECT id FROM t WHERE doc ? $1 AND n = $2"));
    }

    @Test
    void quotesCommentsAndNamesAreLeftAlone() {
        String query = """
                SELECT '$1 ?', E'it\\'s $1', "col$1", price$1, $$ $1 $$, $q$ $1 $q$ -- $1 ?
                /* $1 /* nested */ ? */ FROM t WHERE x = $1""";

        Placeholders out = ParamFinder.placeholders(query);

        assertEquals(query.substring(0, query.lastIndexOf("$1")) + "?", out.query());
        assertEquals(List.of(1), out.numbers());
    }

    private static List<Param> find(String query) throws SQLException {
        return ParamFinder.find(query, plan(query));
    }

    private static String plan(String query) throws SQLException {
        try (Connection tool = TestDatabase.connect("tool")) {
            return assertInstanceOf(SafeRun.Plan.class,
                    SafeRun.genericPlanJson(tool, query, Duration.ofSeconds(5))).text();
        }
    }
}
