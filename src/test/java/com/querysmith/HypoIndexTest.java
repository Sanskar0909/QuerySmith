package com.querysmith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.querysmith.HypoIndex.Comparison;
import com.querysmith.HypoIndex.Verdict;
import com.querysmith.SafeRun.Plan;

class HypoIndexTest {

    static final Duration LIMIT = Duration.ofSeconds(5);

    @BeforeAll
    static void createTestTable() throws SQLException {
        String[] sqls = {
            "CREATE TABLE hypo_orders (id int PRIMARY KEY, customer_id int, status text)",
            """
            INSERT INTO hypo_orders
            SELECT g,
                   CASE WHEN g <= 20000 THEN 1 ELSE g - 19998 END,
                   CASE WHEN g % 10 = 0 THEN 'refunded' ELSE 'delivered' END
            FROM generate_series(1, 30000) g""",
            "ANALYZE hypo_orders",
            "GRANT SELECT ON hypo_orders TO tool"
        };
        try (Connection admin = TestDatabase.connect("postgres")) {
            for (String sql : sqls) {
                TestDatabase.execute(admin, sql);
            }
        }
    }

    @Test
    void onlyAllowsSingleCreateIndexStatement() {
        assertTrue(HypoIndex.isCreateIndex("CREATE INDEX ON orders (customer_id, created_at DESC)"));
        assertTrue(HypoIndex.isCreateIndex("  create unique index idx_email on customers (lower(email)); "));
        assertFalse(HypoIndex.isCreateIndex("DROP TABLE orders"));
        assertFalse(HypoIndex.isCreateIndex("CREATE TABLE x (id int)"));
        assertFalse(HypoIndex.isCreateIndex("CREATE INDEX ON orders (id); DROP TABLE orders"));
        assertFalse(HypoIndex.isCreateIndex("   "));
    }

    @Test
    void comparesCostsUsingFivePercentThreshold() {
        assertEquals(Verdict.IMPROVED, HypoIndex.compare(100.0, 95.0, true).verdict());
        assertEquals(Verdict.UNCHANGED, HypoIndex.compare(100.0, 95.1, true).verdict());
        assertEquals(Verdict.UNCHANGED, HypoIndex.compare(100.0, 104.9, false).verdict());
        assertEquals(Verdict.REGRESSED, HypoIndex.compare(100.0, 105.0, true).verdict());
        assertEquals(Verdict.UNCHANGED, HypoIndex.compare(0.0, 10.0, false).verdict());
    }

    @Test
    void goodIndexIsUsedAndReducesEstimatedCostAsReadOnlyLogin() throws SQLException {
        String query = "SELECT id FROM hypo_orders WHERE customer_id = ? ORDER BY id DESC LIMIT ?";
        List<String> typicalCustomer = List.of("5000", "20");

        try (Connection tool = TestDatabase.connect("tool")) {
            Plan before = (Plan) SafeRun.explainJson(tool, query, typicalCustomer, LIMIT);
            double beforeCost = HypoIndex.totalCost(before.text());

            Comparison result = HypoIndex.withPretendIndex(
                    tool,
                    "CREATE INDEX ON hypo_orders (customer_id, id DESC)",
                    created -> {
                        assertTrue(created.oid() > 0, "expected positive oid");
                        assertFalse(created.name().isBlank(), "expected non-blank pretend index name");
                        assertTrue(created.estimatedBytes() > 0, "expected positive estimated size");

                        Plan after = (Plan) SafeRun.explainJson(tool, query, typicalCustomer, LIMIT);
                        return HypoIndex.compare(
                                beforeCost,
                                HypoIndex.totalCost(after.text()),
                                HypoIndex.usesIndex(after.text(), created.name()));
                    });

            assertTrue(result.usedIndex(), "planner should use the pretend index");
            assertEquals(Verdict.IMPROVED, result.verdict());
            assertTrue(result.afterCost() < result.beforeCost() * 0.2,
                    "expected large cost drop: " + result);
            assertEquals(0, activeHypoIndexes(tool), "pretend index must be reset afterward");
        }
    }

    @Test
    void ignoredIndexOnHighFrequencyValueStaysUnchanged() throws SQLException {
        String query = "SELECT count(*) FROM hypo_orders WHERE status = ?";
        List<String> delivered = List.of("delivered");

        try (Connection tool = TestDatabase.connect("tool")) {
            Plan before = (Plan) SafeRun.explainJson(tool, query, delivered, LIMIT);
            double beforeCost = HypoIndex.totalCost(before.text());

            Comparison result = HypoIndex.withPretendIndex(
                    tool,
                    "CREATE INDEX ON hypo_orders (status)",
                    created -> {
                        Plan after = (Plan) SafeRun.explainJson(tool, query, delivered, LIMIT);
                        return HypoIndex.compare(
                                beforeCost,
                                HypoIndex.totalCost(after.text()),
                                HypoIndex.usesIndex(after.text(), created.name()));
                    });

            assertFalse(result.usedIndex(), "planner should ignore status index for 90% of rows");
            assertEquals(Verdict.UNCHANGED, result.verdict());
            assertEquals(0, activeHypoIndexes(tool));
        }
    }

    @Test
    void pretendIndexIsResetEvenWhenWorkThrows() throws SQLException {
        try (Connection tool = TestDatabase.connect("tool")) {
            assertThrows(IllegalStateException.class, () -> HypoIndex.withPretendIndex(
                    tool,
                    "CREATE INDEX ON hypo_orders (customer_id)",
                    created -> {
                        assertEquals(1, activeHypoIndexes(tool));
                        throw new IllegalStateException("boom");
                    }));

            assertEquals(0, activeHypoIndexes(tool), "pretend index leaked after exception");
        }
    }

    private static int activeHypoIndexes(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM hypopg_list_indexes")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
