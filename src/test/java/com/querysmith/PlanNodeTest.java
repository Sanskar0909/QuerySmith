package com.querysmith;

import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlanNodeTest {
    @Test
    void readsRepeatedStepAndItsChildSeparately() {
        // Selected fields from the measured join for customer 16540.
        var root = PlanNode.parse("""
                [{"Plan":{"Node Type":"Aggregate","Plan Rows":1,"Actual Rows":1,"Actual Loops":1,"Plans":[
                  {"Node Type":"Nested Loop","Plan Rows":1764,"Actual Rows":441,"Actual Loops":1,
                   "Actual Total Time":79.654,"Plans":[
                    {"Node Type":"Seq Scan","Alias":"a","Plan Rows":42,"Actual Rows":21,"Actual Loops":1,
                     "Actual Total Time":39.476},
                    {"Node Type":"Materialize","Plan Rows":42,"Actual Rows":21,"Actual Loops":21,
                     "Actual Total Time":1.912,"Plans":[
                      {"Node Type":"Seq Scan","Alias":"b","Plan Rows":42,"Actual Rows":21,"Actual Loops":1,
                       "Actual Total Time":40.136}
                    ]}
                  ]}
                ]}}]
                """);
        var join = root.children().getFirst();
        assertEquals(1764, join.planRows());
        assertEquals(OptionalDouble.of(441), join.actualRows());
        assertEquals(List.of("Seq Scan", "Materialize"), join.children().stream().map(PlanNode::type).toList());
        var saved = join.children().get(1);
        assertEquals(OptionalDouble.of(441), saved.totalRowsReturned());
        assertEquals(40.152, saved.totalTimeAcrossLoops().orElseThrow(), 0.000001);
        assertEquals(0.016, saved.ownTime().orElseThrow(), 0.000001);
        assertEquals(0.026, join.ownTime().orElseThrow(), 0.000001);
        assertEquals(40.136, saved.children().getFirst().ownTime().orElseThrow(), 0.000001);
        assertEquals(OptionalLong.of(21), saved.actualLoops());
        assertEquals(OptionalLong.of(1), saved.children().getFirst().actualLoops());
    }

    @Test
    void gatherKeepsElapsedTimeWhenWorkerTimesOverlap() {
        for (String type : List.of("Gather", "Gather Merge")) {
            var node = PlanNode.parse("""
                    [{"Plan":{"Node Type":"%s","Plan Rows":2,"Actual Total Time":43,"Actual Loops":1,
                      "Plans":[{"Node Type":"Seq Scan","Plan Rows":1,"Actual Total Time":40,"Actual Loops":2}]}}]
                    """.formatted(type));
            assertEquals(OptionalDouble.of(43), node.totalTimeAcrossLoops());
            assertEquals(OptionalDouble.of(80), node.children().getFirst().totalTimeAcrossLoops());
            assertEquals(OptionalDouble.empty(), node.ownTime());
        }
    }

    @Test
    void estimatedPlanHasAbsentMeasurements() {
        var node = PlanNode.parse("""
                [{"Plan":{"Node Type":"Result","Plan Rows":1}}]
                """);
        assertEquals(OptionalDouble.empty(), node.actualRows());
        assertEquals(OptionalDouble.empty(), node.totalRowsReturned());
        assertEquals(OptionalDouble.empty(), node.totalTimeAcrossLoops());
        assertEquals(OptionalDouble.empty(), node.ownTime());
        assertEquals(OptionalLong.empty(), node.actualLoops());
    }

    @Test
    void roundedChildTimesCanExceedTheParentTime() {
        var node = PlanNode.parse("""
                [{"Plan":{"Node Type":"Nested Loop","Plan Rows":1,"Actual Total Time":1.000,"Actual Loops":1,
                  "Plans":[{"Node Type":"Index Scan","Plan Rows":1,"Actual Total Time":0.334,"Actual Loops":3}]}}]
                """);
        assertEquals(OptionalDouble.empty(), node.ownTime());
    }

    @Test
    void missingChildTimeLeavesParentOwnTimeUnknown() {
        var node = PlanNode.parse("""
                [{"Plan":{"Node Type":"Aggregate","Plan Rows":1,"Actual Total Time":3,"Actual Loops":1,
                  "Plans":[{"Node Type":"Result","Plan Rows":1,"Actual Loops":1}]}}]
                """);
        assertEquals(OptionalDouble.empty(), node.ownTime());
    }

    @Test
    void preservesZeroRowsAndTheReportedLoopCount() {
        for (int loops : List.of(0, 1)) {
            var node = PlanNode.parse("""
                    [{"Plan":{"Node Type":"Result","Plan Rows":1,"Actual Rows":0,"Actual Loops":%d}}]
                    """.formatted(loops));
            assertEquals(OptionalDouble.of(0), node.actualRows());
            assertEquals(OptionalDouble.of(0), node.totalRowsReturned());
            assertEquals(OptionalLong.of(loops), node.actualLoops());
            assertEquals(OptionalDouble.empty(), node.totalTimeAcrossLoops());
        }
    }
}
