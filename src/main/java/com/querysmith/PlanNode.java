package com.querysmith;

import java.util.*;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** One step of a PostgreSQL JSON plan. Actual rows and filter counts are averages per loop. */
record PlanNode(
        String type,
        boolean parallelAware,
        String relation,
        String alias,
        long planRows,
        OptionalDouble actualRows,
        OptionalDouble actualTotalTime,
        OptionalLong actualLoops,
        OptionalDouble rowsRemovedByFilter,
        Optional<SortInfo> sortInfo,
        List<PlanNode> children) {

    /** Sort memory/disk usage reported by EXPLAIN ANALYZE on a Sort step. */
    record SortInfo(String method, String spaceType, long spaceUsedKb) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    static final double FILTER_DISCARD_MIN_ROWS = 10_000;
    static final double FILTER_DISCARD_MIN_SHARE = 0.5;

    PlanNode {
        children = List.copyOf(children);
    }

    static PlanNode parse(String planJson) {
        return read(JSON.readTree(planJson).required(0).required("Plan"));
    }

    static OptionalDouble executionTime(String planJson) {
        JsonNode entry = JSON.readTree(planJson).required(0);
        return entry.has("Execution Time")
                ? OptionalDouble.of(entry.get("Execution Time").doubleValue())
                : OptionalDouble.empty();
    }

    private static PlanNode read(JsonNode step) {
        List<PlanNode> children = new ArrayList<>();
        for (JsonNode child : step.path("Plans")) {
            children.add(read(child));
        }

        OptionalDouble rows = step.has("Actual Rows")
                ? OptionalDouble.of(step.get("Actual Rows").doubleValue()) : OptionalDouble.empty();
        OptionalLong loops = step.has("Actual Loops")
                ? OptionalLong.of(step.get("Actual Loops").longValue()) : OptionalLong.empty();
        OptionalDouble totalTime = step.has("Actual Total Time")
                ? OptionalDouble.of(step.get("Actual Total Time").doubleValue()) : OptionalDouble.empty();
        OptionalDouble removed = step.has("Rows Removed by Filter")
                ? OptionalDouble.of(step.get("Rows Removed by Filter").doubleValue()) : OptionalDouble.empty();

        return new PlanNode(
                step.required("Node Type").stringValue(),
                step.path("Parallel Aware").asBoolean(false),
                step.path("Relation Name").asString(""),
                step.path("Alias").asString(""),
                step.required("Plan Rows").longValue(),
                rows,
                totalTime,
                loops,
                removed,
                readSortInfo(step),
                children);
    }

    private static Optional<SortInfo> readSortInfo(JsonNode step) {
        List<SortInfo> infos = new ArrayList<>();
        if (step.has("Sort Space Type")) {
            infos.add(new SortInfo(
                    step.path("Sort Method").asString(""),
                    step.get("Sort Space Type").asString(""),
                    step.path("Sort Space Used").asLong(0)));
        }
        for (JsonNode worker : step.path("Workers")) {
            if (worker.has("Sort Space Type")) {
                infos.add(new SortInfo(
                        worker.path("Sort Method").asString(""),
                        worker.get("Sort Space Type").asString(""),
                        worker.path("Sort Space Used").asLong(0)));
            }
        }
        if (infos.isEmpty()) {
            return Optional.empty();
        }
        List<SortInfo> disk = infos.stream().filter(s -> "Disk".equals(s.spaceType())).toList();
        if (!disk.isEmpty()) {
            long totalDiskKb = disk.stream().mapToLong(SortInfo::spaceUsedKb).sum();
            return Optional.of(new SortInfo(disk.getFirst().method(), "Disk", totalDiskKb));
        }
        return Optional.of(infos.getFirst());
    }

    OptionalDouble totalRowsReturned() {
        if (actualRows.isEmpty() || actualLoops.isEmpty()) {
            return OptionalDouble.empty();
        }

        return OptionalDouble.of(actualRows.getAsDouble() * actualLoops.getAsLong());
    }

    /**
     * True when a step ran more than once (loops > 1) and Postgres rounded its
     * per-loop Actual Total Time to 0.000 ms.
     */
    boolean hasRoundedZeroTime() {
        if (actualTotalTime.isEmpty() || actualLoops.isEmpty())
            return false;

        return actualTotalTime().getAsDouble() == 0.0 && actualLoops().getAsLong() > 1;
    }

    /** Total time across all loops, or empty when unmeasured or rounded to 0.000 ms across repeats. */
    OptionalDouble totalTimeAcrossLoops() {
        if (actualTotalTime.isEmpty() || actualLoops.isEmpty()) {
            return OptionalDouble.empty();
        }

        if (hasRoundedZeroTime())
            return OptionalDouble.empty();

        return OptionalDouble.of(actualTotalTime.getAsDouble() * actualLoops.getAsLong());
    }

    OptionalDouble ownTime() {
        if (type.equals("Gather") || type.equals("Gather Merge")) {
            return OptionalDouble.empty();
        }
        OptionalDouble total = totalTimeAcrossLoops();
        if (total.isEmpty()) {
            return OptionalDouble.empty();
        }

        double remaining = total.getAsDouble();
        for (PlanNode child : children) {
            OptionalDouble childTotal = child.totalTimeAcrossLoops();
            if (childTotal.isEmpty()) {
                return OptionalDouble.empty();
            }
            remaining -= childTotal.getAsDouble();
        }
        // PostgreSQL rounds per-loop timings before we subtract them.
        if (remaining < 0) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(remaining);
    }

    /** Total rows discarded by Filter across all loops/workers, or empty if unmeasured. */
    OptionalDouble totalRowsRemovedByFilter() {
        if (rowsRemovedByFilter.isEmpty() || actualLoops.isEmpty())
            return OptionalDouble.empty();

        double totalFiltered = rowsRemovedByFilter.getAsDouble() * actualLoops.getAsLong();
        return OptionalDouble.of(totalFiltered);
    }

    /**
     * True when this step actually ran (loops > 0), discarded at least
     * FILTER_DISCARD_MIN_ROWS (10,000) rows in total, and discarded at least
     * FILTER_DISCARD_MIN_SHARE (50%) of all rows it read (kept + removed).
     */
    boolean discardsTooManyRows() {
        if (actualLoops.isEmpty())
            return false;

        OptionalDouble totalRowsKept = totalRowsReturned();
        OptionalDouble totalRowsRemoved = totalRowsRemovedByFilter();

        if (totalRowsKept.isEmpty() || totalRowsRemoved.isEmpty())
            return false;

        double removed = totalRowsRemoved.getAsDouble();
        double kept = totalRowsKept.getAsDouble();
        if (removed >= FILTER_DISCARD_MIN_ROWS && removed / (kept + removed) >= 0.5)
            return true;
        return false;
    }

    /** True when this step has SortInfo with spaceType "Disk". */
    boolean spilledToDisk() {
        if (sortInfo.isEmpty())
            return false;
        SortInfo sortInfo = sortInfo().get();

        if (sortInfo.spaceType().equals("Disk"))
            return true;
        return false;
    }

    List<PlanNode> rowEstimateFindings() {
        List<PlanNode> findings = new ArrayList<>();
        collectRowEstimateFindings(false, findings);
        return List.copyOf(findings);
    }

    List<PlanNode> diskSortFindings() {
        List<PlanNode> findings = new ArrayList<>();
        collectMatching(PlanNode::spilledToDisk, findings);
        return List.copyOf(findings);
    }

    List<PlanNode> filterDiscardFindings() {
        List<PlanNode> findings = new ArrayList<>();
        collectMatching(PlanNode::discardsTooManyRows, findings);
        return List.copyOf(findings);
    }

    List<PlanNode> roundedTimeFindings() {
        List<PlanNode> findings = new ArrayList<>();
        collectMatching(PlanNode::hasRoundedZeroTime, findings);
        return List.copyOf(findings);
    }

    private void collectMatching(java.util.function.Predicate<PlanNode> predicate, List<PlanNode> findings) {
        if (predicate.test(this)) {
            findings.add(this);
        }
        for (PlanNode child : children) {
            child.collectMatching(predicate, findings);
        }
    }

    private void collectRowEstimateFindings(boolean mayHaveStoppedEarly, List<PlanNode> findings) {
        if (rowEstimateNeedsFinding(mayHaveStoppedEarly)) {
            findings.add(this);
        }
        for (PlanNode child : children) {
            child.collectRowEstimateFindings(childMayHaveStoppedEarly(mayHaveStoppedEarly), findings);
        }
    }

    private boolean childMayHaveStoppedEarly(boolean mayHaveStoppedEarly) {
        if (Objects.equals(type, "Limit"))
            return true;
        else if (Objects.equals(type, "Sort"))
            return false;
        return mayHaveStoppedEarly;
    }

    /** mayHaveStoppedEarly means the observed rows are a lower bound. */
    boolean rowEstimateNeedsFinding(boolean mayHaveStoppedEarly) {
        if(actualLoops.isEmpty() || actualRows.isEmpty() || actualLoops.getAsLong() == 0)
            return false;

        if (mayHaveStoppedEarly && actualRows.getAsDouble() < planRows){
            return false;
        }

        if (actualRows.getAsDouble() == 0 || planRows == 0) {
            return !(actualRows.getAsDouble() == planRows);
        }

        double actualRow = actualRows.getAsDouble();
        return Math.max(actualRow, planRows) / Math.min(actualRow, planRows) >= 10;
    }
}
