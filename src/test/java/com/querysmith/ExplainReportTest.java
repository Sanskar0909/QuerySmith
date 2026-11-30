package com.querysmith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.querysmith.ExplainReport.Dollar;
import com.querysmith.ExplainReport.Explanation;
import com.querysmith.ExplainReport.Run;
import com.querysmith.ExplainReport.Value;
import com.querysmith.SafeRun.Plan;
import com.querysmith.SafeRun.TimedOut;

/** M3: what `querysmith explain` prints, from made-up findings. No database. */
class ExplainReportTest {

    static final String NL = System.lineSeparator();

    static final QueryStat Q01 = new QueryStat("shop_app", 710, 13_650, 47_300, 66.7, 15.7,
            "SELECT id FROM orders WHERE customer_id = $1 ORDER BY created_at DESC LIMIT $2");

    static final Dollar CUSTOMER = new Dollar(1, "orders.customer_id",
            List.of(new Value("1", "commonest"), new Value("16540", "typical")), null, null);

    static final Dollar LIMIT = new Dollar(2, "LIMIT",
            List.of(new Value("20", "rows per call: 13,650 rows over 710 calls")), null, null);

    @Test
    void valuesAreListedUnderTheirDollar() {
        String out = report(new Explanation(null, List.of(CUSTOMER, LIMIT), List.of(), null));

        assertTrue(out.contains(String.join(NL,
                "Values for each $",
                "  $1  orders.customer_id  1      commonest",
                "                          16540  typical",
                "  $2  LIMIT               20     rows per call: 13,650 rows over 710 calls")), out);
    }

    @Test
    void eachPlanSaysHowItWasGot() {
        String measured = report(new Explanation(null, List.of(CUSTOMER, LIMIT),
                List.of(new Run(List.of("1", "20"), new Plan("Limit  (actual time=0.1..0.2)"))), null));
        String estimated = report(new Explanation(ExplainReport.NOT_FILLED,
                List.of(new Dollar(1, "Filter: (lower(customers.email) = $1)", List.of(),
                        "Filter: (lower(customers.email) = $1)", null)),
                List.of(), new Plan("Seq Scan on customers")));

        assertTrue(measured.contains("Measured with $1 = 1, $2 = 20" + NL + "  Limit  (actual time=0.1..0.2)"), measured);
        assertFalse(measured.contains("Estimated"), measured);
        assertTrue(estimated.contains("  $1  not filled  Filter: (lower(customers.email) = $1)"), estimated);
        assertTrue(estimated.contains("Estimated, without values"), estimated);
        assertFalse(estimated.contains("Measured"), estimated);
    }

    @Test
    void stoppedRunNamesItsValuesAndTheLimit() {
        String out = report(new Explanation(null, List.of(CUSTOMER, LIMIT),
                List.of(new Run(List.of("1", "20"), new TimedOut())), new Plan("Limit")));

        assertTrue(out.contains("Stopped with $1 = 1, $2 = 20: still running after 0.5 s, the limit."), out);
    }

    @Test
    void staleStatisticsAreAFinding() {
        Dollar status = new Dollar(1, "support_tickets.status",
                List.of(new Value("closed", "commonest"), new Value("open", "least common")), null, "support_tickets");

        String out = report(new Explanation(null, List.of(status), List.of(), null));

        assertTrue(out.contains("Finding: the statistics on support_tickets are out of date"), out);
    }

    @Test
    void secondsAreWrittenWithoutTrailingZeros() {
        assertEquals("5 s", ExplainReport.seconds(Duration.ofSeconds(5)));
        assertEquals("0.5 s", ExplainReport.seconds(Duration.ofMillis(500)));
        assertEquals("1.25 s", ExplainReport.seconds(Duration.ofMillis(1250)));
    }

    @Test
    void sentencesAreWrappedPlansAreNot() {
        String longPlanLine = "Seq Scan on orders  " + "x".repeat(100);
        String out = report(new Explanation(ExplainReport.NOT_FILLED, List.of(), List.of(), new Plan(longPlanLine)));

        String sentences = ExplainReport.wrapped(ExplainReport.NOT_FILLED);
        assertTrue(sentences.lines().count() > 1, sentences);
        sentences.lines().forEach(line -> assertTrue(line.length() <= ExplainReport.WIDTH, "too long: " + line));
        assertTrue(out.contains(sentences), out);
        assertTrue(out.contains("  " + longPlanLine), out);
    }

    private static String report(Explanation found) {
        return ExplainReport.report(2, Q01, found, Duration.ofMillis(500));
    }
}
