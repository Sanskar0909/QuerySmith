package com.querysmith;

import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowEstimateTest {
    private PlanNode measured(long expected, double actual, long loops) {
        return new PlanNode("Seq Scan", false, "", "", expected, OptionalDouble.of(actual),
                OptionalDouble.empty(), OptionalLong.of(loops), OptionalDouble.empty(),
                java.util.Optional.empty(), List.of());
    }

    @Test
    void flagsLargeErrorsInEitherDirectionIncludingExactlyTenfold() {
        assertTrue(measured(1, 300_000, 1).rowEstimateNeedsFinding(false));
        assertTrue(measured(50, 5, 1).rowEstimateNeedsFinding(false));
        assertFalse(measured(50, 5.1, 1).rowEstimateNeedsFinding(false));
    }

    @Test
    void comparesPerLoopRows() {
        assertFalse(measured(42, 21, 21).rowEstimateNeedsFinding(false));
    }

    @Test
    void flagsAnUnexpectedEmptyResultOnlyWhenExecuted() {
        assertTrue(measured(500, 0, 1).rowEstimateNeedsFinding(false));
        assertFalse(measured(500, 0, 0).rowEstimateNeedsFinding(false));
        assertFalse(measured(0, 0, 1).rowEstimateNeedsFinding(false));
    }

    @Test
    void earlyStopLeavesAPossibleOverestimateUncertain() {
        assertFalse(measured(500, 50, 1).rowEstimateNeedsFinding(true));
        assertFalse(measured(500, 0, 1).rowEstimateNeedsFinding(true));
    }

    @Test
    void earlyStopCanProveAnUnderestimate() {
        assertTrue(measured(5, 50, 1).rowEstimateNeedsFinding(true));
        assertFalse(measured(5, 49, 1).rowEstimateNeedsFinding(true));
    }

    @Test
    void limitCanStopItsIndexScan() {
        var root = PlanNode.parse("""
                [{"Plan":{"Node Type":"Limit","Plan Rows":5,"Actual Rows":5,"Actual Loops":1,"Plans":[
                  {"Node Type":"Index Scan","Plan Rows":500,"Actual Rows":5,"Actual Loops":1}
                ]}}]
                """);
        assertEquals(List.of(), root.rowEstimateFindings());
    }

    @Test
    void limitStopsSortOutputButSortDrainsItsScan() {
        // Deliberate scan overestimate so a missed finding is observable.
        var root = PlanNode.parse("""
                [{"Plan":{"Node Type":"Limit","Plan Rows":5,"Actual Rows":5,"Actual Loops":1,"Plans":[
                  {"Node Type":"Sort","Plan Rows":500,"Actual Rows":5,"Actual Loops":1,"Plans":[
                    {"Node Type":"Seq Scan","Plan Rows":500,"Actual Rows":50,"Actual Loops":1}
                  ]}
                ]}}]
                """);
        var scan = root.children().getFirst().children().getFirst();
        assertEquals(List.of(scan), root.rowEstimateFindings());
    }

    @Test
    void skipsUnmeasuredPlans() {
        var node = PlanNode.parse("""
                [{"Plan":{"Node Type":"Seq Scan","Plan Rows":500}}]
                """);
        assertFalse(node.rowEstimateNeedsFinding(false));
    }
}
