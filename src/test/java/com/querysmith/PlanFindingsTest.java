package com.querysmith;

import java.util.List;
import java.util.OptionalDouble;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlanFindingsTest {

    // --- 1. Rounded-to-zero repeated steps ---

    @Test
    void repeatedStepWithZeroPerLoopTimeDoesNotReportZeroTotalTime() {
        var root = PlanNode.parse("""
                [{"Plan":{"Node Type":"Nested Loop","Plan Rows":1,"Actual Rows":300000,"Actual Total Time":186.833,"Actual Loops":1,"Plans":[
                  {"Node Type":"Seq Scan","Relation Name":"support_tickets","Plan Rows":1,"Actual Rows":300000,"Actual Total Time":18.223,"Actual Loops":1},
                  {"Node Type":"Index Scan","Relation Name":"customers","Plan Rows":1,"Actual Rows":1,"Actual Total Time":0.000,"Actual Loops":300000}
                ]}}]
                """);
        var indexScan = root.children().get(1);

        assertTrue(indexScan.hasRoundedZeroTime());
        assertEquals(OptionalDouble.empty(), indexScan.totalTimeAcrossLoops());
        // Parent ownTime also becomes unknown rather than blaming Nested Loop for all 168 ms.
        assertEquals(OptionalDouble.empty(), root.ownTime());
        assertEquals(List.of(indexScan), root.roundedTimeFindings());
    }

    @Test
    void singleLoopOrNeverExecutedZeroTimeIsNotFlaggedAsRoundedRepeat() {
        var single = PlanNode.parse("""
                [{"Plan":{"Node Type":"Result","Plan Rows":1,"Actual Rows":1,"Actual Total Time":0.000,"Actual Loops":1}}]
                """);
        assertFalse(single.hasRoundedZeroTime());
        assertEquals(OptionalDouble.of(0.0), single.totalTimeAcrossLoops());

        var neverRan = PlanNode.parse("""
                [{"Plan":{"Node Type":"Result","Plan Rows":1,"Actual Rows":0,"Actual Total Time":0.000,"Actual Loops":0}}]
                """);
        assertFalse(neverRan.hasRoundedZeroTime());
        assertEquals(OptionalDouble.of(0.0), neverRan.totalTimeAcrossLoops());
    }

    // --- 2 & 3. Filter-heavy scans ---

    @Test
    void flagsScanDiscardingAtLeastTenThousandRowsAndHalfOfScannedRows() {
        var exportScan = PlanNode.parse("""
                [{"Plan":{"Node Type":"Seq Scan","Relation Name":"orders","Plan Rows":600000,
                  "Actual Rows":600241,"Actual Loops":1,"Rows Removed by Filter":1399999}}]
                """);
        assertEquals(OptionalDouble.of(1_399_999), exportScan.totalRowsRemovedByFilter());
        assertTrue(exportScan.discardsTooManyRows());
        assertEquals(List.of(exportScan), exportScan.filterDiscardFindings());

        // Exact boundary: 10,000 removed out of 20,000 read (50.0%) -> flagged.
        var exactBoundary = PlanNode.parse("""
                [{"Plan":{"Node Type":"Seq Scan","Relation Name":"t","Plan Rows":10000,
                  "Actual Rows":10000,"Actual Loops":1,"Rows Removed by Filter":10000}}]
                """);
        assertTrue(exactBoundary.discardsTooManyRows());
    }

    @Test
    void skipsSmallTablesOrScansThatKeepMostRows() {
        // Closed tickets: 300,000 kept, only 2,000 removed (< 1% and < 10k).
        var tickets = PlanNode.parse("""
                [{"Plan":{"Node Type":"Seq Scan","Relation Name":"support_tickets","Plan Rows":1,
                  "Actual Rows":300000,"Actual Loops":1,"Rows Removed by Filter":2000}}]
                """);
        assertFalse(tickets.discardsTooManyRows());

        // Small table: 99% removed, but only 9,999 rows removed.
        var small = PlanNode.parse("""
                [{"Plan":{"Node Type":"Seq Scan","Relation Name":"tiny","Plan Rows":10,
                  "Actual Rows":10,"Actual Loops":1,"Rows Removed by Filter":9999}}]
                """);
        assertFalse(small.discardsTooManyRows());

        // Big table, but kept more than half (49.9% removed).
        var mostlyKept = PlanNode.parse("""
                [{"Plan":{"Node Type":"Seq Scan","Relation Name":"big","Plan Rows":10001,
                  "Actual Rows":10001,"Actual Loops":1,"Rows Removed by Filter":10000}}]
                """);
        assertFalse(mostlyKept.discardsTooManyRows());

        // Never executed (loops = 0) or estimated plan (no measurements).
        var unexecuted = PlanNode.parse("""
                [{"Plan":{"Node Type":"Seq Scan","Relation Name":"t","Plan Rows":1,
                  "Actual Rows":0,"Actual Loops":0,"Rows Removed by Filter":50000}}]
                """);
        assertFalse(unexecuted.discardsTooManyRows());

        var estimated = PlanNode.parse("""
                [{"Plan":{"Node Type":"Seq Scan","Relation Name":"t","Plan Rows":500}}]
                """);
        assertEquals(OptionalDouble.empty(), estimated.totalRowsRemovedByFilter());
        assertFalse(estimated.discardsTooManyRows());
    }

    @Test
    void parallelScanMultipliesRemovedRowsByLoops() {
        // Per worker: 4,000 removed (< 10k alone), but across 3 workers = 12,000 total!
        var parallel = PlanNode.parse("""
                [{"Plan":{"Node Type":"Gather","Plan Rows":51,"Actual Rows":51,"Actual Loops":1,"Plans":[
                  {"Node Type":"Seq Scan","Parallel Aware":true,"Relation Name":"orders","Plan Rows":18,
                   "Actual Rows":17,"Actual Loops":3,"Rows Removed by Filter":4000}
                ]}}]
                """);
        var scan = parallel.children().getFirst();
        assertTrue(scan.parallelAware());
        assertEquals(OptionalDouble.of(12_000), scan.totalRowsRemovedByFilter());
        assertTrue(scan.discardsTooManyRows());
        assertEquals(List.of(scan), parallel.filterDiscardFindings());
    }

    // --- 4. Disk-spilling sorts ---

    @Test
    void flagsDiskSpillingSortAndIgnoresMemorySort() {
        var root = PlanNode.parse("""
                [{"Plan":{"Node Type":"Sort","Plan Rows":10,"Actual Rows":10,"Actual Loops":1,
                  "Sort Method":"top-N heapsort","Sort Space Type":"Memory","Sort Space Used":26,"Plans":[
                  {"Node Type":"Sort","Plan Rows":300000,"Actual Rows":300000,"Actual Loops":1,
                   "Sort Method":"external merge","Sort Space Type":"Disk","Sort Space Used":7608}
                ]}}]
                """);
        var diskSort = root.children().getFirst();

        assertFalse(root.spilledToDisk());
        assertTrue(diskSort.spilledToDisk());
        assertEquals(7608, diskSort.sortInfo().orElseThrow().spaceUsedKb());
        assertEquals("external merge", diskSort.sortInfo().orElseThrow().method());
        assertEquals(List.of(diskSort), root.diskSortFindings());
    }

    @Test
    void detectsDiskSpillInsideParallelSortWorkers() {
        var parallelSort = PlanNode.parse("""
                [{"Plan":{"Node Type":"Sort","Plan Rows":100,"Actual Rows":100,"Actual Loops":3,
                  "Sort Method":"quicksort","Sort Space Type":"Memory","Sort Space Used":120,
                  "Workers":[
                    {"Worker Number":0,"Sort Method":"external merge","Sort Space Type":"Disk","Sort Space Used":5120},
                    {"Worker Number":1,"Sort Method":"external merge","Sort Space Type":"Disk","Sort Space Used":4880}
                  ]}}]
                """);
        assertTrue(parallelSort.spilledToDisk());
        assertEquals(10_000, parallelSort.sortInfo().orElseThrow().spaceUsedKb());
    }
}
