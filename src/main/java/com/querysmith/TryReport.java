package com.querysmith;

import java.text.NumberFormat;
import java.util.List;
import java.util.Locale;

import com.querysmith.HypoIndex.Comparison;
import com.querysmith.HypoIndex.Verdict;
import com.querysmith.IndexTester.Evaluation;
import com.querysmith.IndexTester.TargetResult;

/**
 * Formats the report printed by {@code querysmith try} (docs/DESIGN.md, M5).
 * Every number is explicitly labelled Estimated (pretend index via HypoPG).
 *
 * Tested by TryReportTest.
 */
final class TryReport {

    private static final int QUERY_PREVIEW = 72;

    private TryReport() {}

    static String report(Evaluation eval) {
        StringBuilder out = new StringBuilder();
        out.append(line("Trying pretend index (Estimated, via HypoPG):"));
        out.append(line("  %s", eval.ddl().strip()));
        out.append(nl());
        out.append(line("Price of the index"));
        out.append(line("  Estimated size   %s", formatBytes(eval.created().estimatedBytes())));
        out.append(line("  Write cost       every INSERT, UPDATE or DELETE on this table must maintain it"));

        List<TargetResult> improved = eval.results().stream()
                .filter(r -> r.comparison().verdict() == Verdict.IMPROVED).toList();
        List<TargetResult> regressed = eval.results().stream()
                .filter(r -> r.comparison().verdict() == Verdict.REGRESSED).toList();
        List<TargetResult> unchanged = eval.results().stream()
                .filter(r -> r.comparison().verdict() == Verdict.UNCHANGED).toList();
        boolean anyUsed = eval.results().stream().anyMatch(r -> r.comparison().usedIndex());

        out.append(nl());
        out.append(line("Verdict (Estimated)"));
        if (!anyUsed) {
            out.append(line("  Rejected: the planner did not use this index for any of the %d checked query runs.",
                    eval.results().size()));
        } else if (!regressed.isEmpty()) {
            out.append(line("  Caution: %d improved, %d regressed, %d unchanged.",
                    improved.size(), regressed.size(), unchanged.size()));
        } else if (improved.isEmpty()) {
            out.append(line("  Rejected: used by the planner, but no query improved by at least 5%%."));
        } else {
            out.append(line("  Worth measuring: %d improved, 0 regressed, %d unchanged.",
                    improved.size(), unchanged.size()));
        }

        if (!improved.isEmpty()) {
            out.append(nl());
            out.append(line("Improved"));
            for (TargetResult r : improved) {
                out.append(formatResult(r));
            }
        }

        if (!regressed.isEmpty()) {
            out.append(nl());
            out.append(line("Regressed"));
            for (TargetResult r : regressed) {
                out.append(formatResult(r));
            }
        }

        if (!unchanged.isEmpty()) {
            out.append(nl());
            out.append(line("Unchanged (%d)", unchanged.size()));
            for (TargetResult r : unchanged) {
                out.append(formatResult(r));
            }
        }

        if (eval.skippedWrites() > 0) {
            out.append(nl());
            out.append(line("Note: %d write %s skipped (a read-only login cannot plan writes).",
                    eval.skippedWrites(), eval.skippedWrites() == 1 ? "statement was" : "statements were"));
        }

        return out.toString();
    }

    private static String formatResult(TargetResult r) {
        Comparison c = r.comparison();
        String used = c.usedIndex() ? "used index" : "did not use index";
        String cost = String.format(Locale.ROOT, "cost %s -> %s",
                formatCost(c.beforeCost()), formatCost(c.afterCost()));
        return line("  #%-2d  %-24s  %-17s  %s  (%s)",
                r.target().rank(),
                cost,
                used,
                preview(r.target().stat().query()),
                r.target().valueLabel());
    }

    static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= 1024L) {
            return String.format(Locale.ROOT, "%,d kB", Math.round(bytes / 1024.0));
        }
        return bytes + " B";
    }

    private static String formatCost(double cost) {
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.ROOT);
        nf.setMaximumFractionDigits(cost < 100 ? 1 : 0);
        return nf.format(cost);
    }

    private static String preview(String query) {
        String oneLine = query.strip().replaceAll("\\s+", " ");
        if (oneLine.length() <= QUERY_PREVIEW) {
            return oneLine;
        }
        return oneLine.substring(0, QUERY_PREVIEW - 3) + "...";
    }

    private static String nl() {
        return System.lineSeparator();
    }

    private static String line(String format, Object... args) {
        return String.format(Locale.ROOT, format, args) + nl();
    }
}
