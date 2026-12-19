package com.querysmith;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.stream.Collectors;

import com.querysmith.SafeRun.Locked;
import com.querysmith.SafeRun.Outcome;
import com.querysmith.SafeRun.Plan;
import com.querysmith.SafeRun.Refused;
import com.querysmith.SafeRun.TimedOut;

/**
 * What {@code querysmith explain} prints for one query. Built from values
 * only, so it is tested without a database (ExplainReportTest).
 *
 * Every plan is labelled with how it was got: "Measured with" a real run and
 * its values, or "Estimated, without values" when nothing could be run.
 */
final class ExplainReport {

    /** Sentences are wrapped at this width. Plans and queries are printed as they are. */
    static final int WIDTH = 80;

    private ExplainReport() {}

    /**
     * What was found out about one query.
     *
     * @param notRun  why nothing was timed, or null when it was tried
     * @param dollars what each $ got, $1 first
     * @param runs    the timed runs, one or two
     * @param generic the plan without values, or null when a run gave a plan
     */
    record Explanation(String notRun, List<Dollar> dollars, List<Run> runs, Outcome generic) {}

    /**
     * One $ and the values it got.
     *
     * @param what       what it is: "orders.customer_id", "LIMIT", or the
     *                   plan's line for one that cannot be filled
     * @param values     empty when it could not be filled
     * @param notFilled  why, when it could not be; otherwise null
     * @param staleTable the table whose statistics were out of date, so the
     *                   values came from a sample; otherwise null
     */
    record Dollar(int number, String what, List<Value> values, String notFilled, String staleTable) {}

    /** @param why "commonest", "typical", "least common", or where a LIMIT came from */
    record Value(String value, String why) {}

    /** @param values one per Dollar, in the same order */
    record Run(List<String> values, Outcome outcome) {}

    static final String NOT_FILLED = "Not every $ could be filled, so nothing was timed. A $ is filled only where"
            + " the plan compares it with = to a table's column: a value is never made up.";

    static String report(int number, QueryStat stat, Explanation found, Duration limit) {
        StringBuilder out = new StringBuilder();
        out.append(line("#%d  %s · %s of all database time · %,d calls · %s each on average", number,
                stat.login(), TopReport.share(stat.sharePercent()), stat.calls(), TopReport.duration(stat.meanMs())));
        out.append(nl());
        out.append(indented(stat.query().strip(), "    "));

        if (!found.dollars().isEmpty()) {
            out.append(nl());
            out.append(values(found.dollars()));
        }
        found.dollars().stream().map(Dollar::staleTable).filter(t -> t != null).distinct().forEach(table -> {
            out.append(nl());
            out.append(wrapped("Finding: the statistics on " + table + " are out of date, so these values come"
                    + " from a sample of its rows instead. Postgres still plans with the old statistics, so its"
                    + " guesses in the plans below can be far off. ANALYZE " + table + " would refresh them."));
        });

        if (found.notRun() != null) {
            out.append(nl());
            out.append(wrapped(found.notRun()));
        }

        for (Run run : found.runs()) {
            String with = with(found.dollars(), run.values());
            out.append(nl());
            switch (run.outcome()) {
                case Plan plan -> {
                    out.append(line("Measured%s", with.isEmpty() ? "" : " with " + with));
                    PlanNode root = PlanNode.parse(plan.text());
                    List<String> findings = planFindings(root);
                    if (!findings.isEmpty()) {
                        out.append(line("  Findings"));
                        for (String finding : findings) {
                            out.append(line("    - %s", finding));
                        }
                        out.append(nl());
                    }
                    out.append(planTree(root, PlanNode.executionTime(plan.text())));
                }
                case TimedOut _ -> out.append(line("Stopped%s: still running after %s, the limit.",
                        with.isEmpty() ? "" : " with " + with, seconds(limit)));
                case Locked _ -> out.append(line("Not run%s: a table it reads was locked by another session,"
                        + " and the run gave up after %s.", with.isEmpty() ? "" : " with " + with,
                        seconds(SafeRun.LOCK_WAIT)));
                case Refused r -> out.append(line("Refused by Postgres%s: %s",
                        with.isEmpty() ? "" : " with " + with, firstLine(r.reason())));
            }
        }

        if (found.generic() != null) {
            out.append(nl());
            switch (found.generic()) {
                case Plan plan -> {
                    out.append(line("Estimated, without values (EXPLAIN (GENERIC_PLAN)): every guess is for an average value"));
                    out.append(indented(plan.text(), "  "));
                }
                case TimedOut _ -> out.append(line("No plan: planning it took longer than %s, the limit.", seconds(limit)));
                case Locked _ -> out.append(line("No plan: a table it reads was locked by another session, and"
                        + " planning gave up after %s.", seconds(SafeRun.LOCK_WAIT)));
                case Refused r -> out.append(line("No plan: refused by Postgres: %s", firstLine(r.reason())));
            }
        }
        return out.toString();
    }

    private static List<String> planFindings(PlanNode root) {
        List<String> findings = new ArrayList<>();
        for (PlanNode node : root.rowEstimateFindings()) {
            findings.add(rowEstimateFinding(node));
        }
        for (PlanNode node : root.diskSortFindings()) {
            PlanNode.SortInfo sort = node.sortInfo().orElseThrow();
            String method = sort.method().isEmpty() ? "" : sort.method() + ", ";
            findings.add(String.format(Locale.ROOT, "%s spilled to disk (%s%,d kB).",
                    stepName(node), method, sort.spaceUsedKb()));
        }
        for (PlanNode node : root.filterDiscardFindings()) {
            double removed = node.totalRowsRemovedByFilter().orElseThrow();
            double total = removed + node.totalRowsReturned().orElseThrow();
            long pct = Math.round(100.0 * removed / total);
            findings.add(String.format(Locale.ROOT, "%s discarded %s of %s rows read (%d%%).",
                    stepName(node), formatNumber(removed), formatNumber(total), pct));
        }
        for (PlanNode node : root.roundedTimeFindings()) {
            findings.add(String.format(Locale.ROOT,
                    "%s ran %,d times (per-loop time rounded to 0.000 ms).",
                    stepName(node), node.actualLoops().orElseThrow()));
        }
        return findings;
    }

    private static String rowEstimateFinding(PlanNode node) {
        return String.format(Locale.ROOT, "%s expected %,d %s per loop and returned %s.",
                stepName(node), node.planRows(),
                node.planRows() == 1 ? "row" : "rows",
                formatNumber(node.actualRows().orElseThrow()));
    }

    private static String planTree(PlanNode root, OptionalDouble executionTimeMs) {
        StringBuilder out = new StringBuilder();
        if (executionTimeMs.isPresent()) {
            out.append(line("  Plan (Execution Time: %.1f ms)", executionTimeMs.getAsDouble()));
        } else {
            out.append(line("  Plan"));
        }
        List<String[]> rows = new ArrayList<>();
        collectTreeRows(root, 0, rows);
        int[] widths = new int[3];
        for (String[] row : rows) {
            for (int c = 0; c < 3; c++) {
                widths[c] = Math.max(widths[c], row[c].length());
            }
        }
        for (String[] row : rows) {
            StringBuilder lineText = new StringBuilder("    ")
                    .append(pad(row[0], widths[0])).append("  ")
                    .append(pad(row[1], widths[1])).append("  ")
                    .append(pad(row[2], widths[2])).append("  ")
                    .append(row[3]);
            if (!row[4].isEmpty()) {
                lineText.append("  ").append(row[4]);
            }
            out.append(line("%s", lineText.toString().stripTrailing()));
        }
        return out.toString();
    }

    private static void collectTreeRows(PlanNode node, int depth, List<String[]> rows) {
        String prefix = depth == 0 ? "" : "  ".repeat(depth) + "-> ";
        String label = prefix + stepName(node);
        String own = "own " + formatMs(node.ownTime());
        String total = "total " + formatMs(node.totalTimeAcrossLoops());
        String count = formatRows(node);
        List<String> tags = new ArrayList<>();
        if (node.spilledToDisk()) {
            tags.add(String.format(Locale.ROOT, "[disk %,d kB]", node.sortInfo().orElseThrow().spaceUsedKb()));
        }
        if (node.discardsTooManyRows()) {
            tags.add("[discarded " + formatNumber(node.totalRowsRemovedByFilter().orElseThrow()) + "]");
        }
        rows.add(new String[] {label, own, total, count, String.join(" ", tags)});
        for (PlanNode child : node.children()) {
            collectTreeRows(child, depth + 1, rows);
        }
    }

    private static String stepName(PlanNode node) {
        String name = (node.parallelAware() ? "Parallel " : "") + node.type();
        if (!node.relation().isEmpty()) {
            name += " on " + node.relation();
        }
        if (!node.alias().isEmpty() && !node.alias().equals(node.relation())) {
            name += " " + node.alias();
        }
        return name;
    }

    private static String formatMs(OptionalDouble ms) {
        return ms.isPresent() ? String.format(Locale.ROOT, "%.1f ms", ms.getAsDouble()) : "?";
    }

    private static String formatRows(PlanNode node) {
        if (node.actualLoops().isPresent() && node.actualLoops().getAsLong() == 0) {
            return "never executed";
        }
        if (node.actualRows().isEmpty()) {
            return String.format(Locale.ROOT, "est. %,d rows", node.planRows());
        }
        long loops = node.actualLoops().orElse(1);
        if (loops > 1) {
            return String.format(Locale.ROOT, "rows %s x %,d loops",
                    formatNumber(node.actualRows().getAsDouble()), loops);
        }
        return "rows " + formatNumber(node.actualRows().getAsDouble());
    }

    private static String formatNumber(double value) {
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.ROOT);
        nf.setMaximumFractionDigits(2);
        return nf.format(value);
    }

    // $1  orders.customer_id  1      commonest
    //                         16540  typical
    private static String values(List<Dollar> dollars) {
        List<String[]> rows = new ArrayList<>();
        for (Dollar d : dollars) {
            if (d.values().isEmpty()) {
                rows.add(new String[] {"$" + d.number(), "not filled", d.notFilled(), ""});
                continue;
            }
            for (int i = 0; i < d.values().size(); i++) {
                Value v = d.values().get(i);
                rows.add(new String[] {i == 0 ? "$" + d.number() : "", i == 0 ? d.what() : "", v.value(), v.why()});
            }
        }
        StringBuilder out = new StringBuilder(line("Values for each $"));
        int[] widths = new int[3];
        for (String[] row : rows) {
            // A not-filled row's long line sets no width for the others.
            int columns = row[1].equals("not filled") ? 2 : 3;
            for (int c = 0; c < columns; c++) {
                widths[c] = Math.max(widths[c], row[c].length());
            }
        }
        for (String[] row : rows) {
            String text = row[1].equals("not filled")
                    ? pad(row[0], widths[0]) + "  not filled  " + row[2]
                    : pad(row[0], widths[0]) + "  " + pad(row[1], widths[1]) + "  " + pad(row[2], widths[2]) + "  " + row[3];
            out.append(line("  %s", text.stripTrailing()));
        }
        return out.toString();
    }

    /** $1 = 1, $2 = 20 */
    private static String with(List<Dollar> dollars, List<String> values) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < dollars.size(); i++) {
            parts.add("$" + dollars.get(i).number() + " = " + values.get(i));
        }
        return String.join(", ", parts);
    }

    /** 5 s, 0.5 s. */
    static String seconds(Duration d) {
        return String.format(Locale.ROOT, "%s s",
                BigDecimal.valueOf(d.toMillis(), 3).stripTrailingZeros().toPlainString());
    }

    /** Lines of at most WIDTH characters, broken between words. */
    static String wrapped(String text) {
        StringBuilder out = new StringBuilder();
        StringBuilder current = new StringBuilder();
        for (String word : text.split(" ")) {
            if (!current.isEmpty() && current.length() + 1 + word.length() > WIDTH) {
                out.append(current).append(nl());
                current.setLength(0);
            }
            current.append(current.isEmpty() ? "" : " ").append(word);
        }
        return out.append(current).append(nl()).toString();
    }

    private static String indented(String text, String indent) {
        return text.lines().map(l -> (indent + l).stripTrailing()).collect(Collectors.joining(nl(), "", nl()));
    }

    // Postgres's message can carry a second line pointing at the spot; the
    // first line is the reason.
    private static String firstLine(String message) {
        return message.lines().findFirst().orElse("").replaceFirst("^ERROR: ", "");
    }

    private static String pad(String s, int width) {
        return s + " ".repeat(width - s.length());
    }

    private static String nl() {
        return System.lineSeparator();
    }

    private static String line(String format, Object... args) {
        return String.format(Locale.ROOT, format, args) + nl();
    }
}
