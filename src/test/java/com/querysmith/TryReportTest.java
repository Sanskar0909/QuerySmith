package com.querysmith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.querysmith.HypoIndex.Comparison;
import com.querysmith.HypoIndex.Created;
import com.querysmith.HypoIndex.Verdict;
import com.querysmith.IndexTester.Evaluation;
import com.querysmith.IndexTester.Target;
import com.querysmith.IndexTester.TargetResult;

class TryReportTest {

    static final QueryStat Q1 = new QueryStat("shop_app", 100, 2000, 5000, 50, 40,
            "SELECT id FROM orders WHERE customer_id = $1 ORDER BY created_at DESC LIMIT $2");
    static final QueryStat Q2 = new QueryStat("shop_app", 50, 50, 1000, 20, 10,
            "SELECT count(*) FROM orders WHERE status = $1");

    @Test
    void reportsWinsSizeAndWriteCostClearlyLabelledEstimated() {
        var r1 = new TargetResult(new Target(1, Q1, "$1 = 1, $2 = 20", null, null),
                new Comparison(42_860, 31.0, true, Verdict.IMPROVED));
        var r2 = new TargetResult(new Target(2, Q2, "$1 = delivered", null, null),
                new Comparison(41_674, 41_674, false, Verdict.UNCHANGED));
        var eval = new Evaluation("CREATE INDEX ON orders (customer_id, created_at DESC)",
                new Created(12345, "<12345>btree_orders", 78L * 1024 * 1024),
                List.of(r1, r2), 1);

        String out = TryReport.report(eval);
        assertTrue(out.contains("Estimated, via HypoPG"), out);
        assertTrue(out.contains("78.0 MB"), out);
        assertTrue(out.contains("Worth measuring: 1 improved, 0 regressed, 1 unchanged."), out);
        assertTrue(out.contains("cost 42,860 -> 31"), out);
        assertTrue(out.contains("1 write statement was skipped"), out);
    }

    @Test
    void rejectsIndexWhenPlannerNeverUsesIt() {
        var r = new TargetResult(new Target(1, Q2, "$1 = delivered", null, null),
                new Comparison(41_674, 41_674, false, Verdict.UNCHANGED));
        var eval = new Evaluation("CREATE INDEX ON orders (status)",
                new Created(12345, "<12345>btree_orders_status", 614_400),
                List.of(r), 0);

        String out = TryReport.report(eval);
        assertTrue(out.contains("600 kB"), out);
        assertTrue(out.contains("Rejected: the planner did not use this index"), out);
    }

    @Test
    void warnsWhenAnotherQueryRegresses() {
        var win = new TargetResult(new Target(1, Q1, "$1 = 1", null, null),
                new Comparison(40_000, 30, true, Verdict.IMPROVED));
        var loss = new TargetResult(new Target(2, Q2, "$1 = pending", null, null),
                new Comparison(100, 250, true, Verdict.REGRESSED));
        var eval = new Evaluation("CREATE INDEX ON orders (customer_id)",
                new Created(12345, "<12345>idx", 1024 * 1024),
                List.of(win, loss), 0);

        String out = TryReport.report(eval);
        assertTrue(out.contains("Caution: 1 improved, 1 regressed, 0 unchanged."), out);
        assertTrue(out.contains("Regressed"), out);
    }

    @Test
    void formatsBytesInReadableUnits() {
        assertEquals("512 B", TryReport.formatBytes(512));
        assertEquals("600 kB", TryReport.formatBytes(600 * 1024));
        assertEquals("78.0 MB", TryReport.formatBytes(78L * 1024 * 1024));
    }
}
