package com.querysmith;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Creates and cleans up HypoPG pretend indexes on one Postgres connection, and
 * compares estimated plan costs before vs. after (docs/DESIGN.md, M5).
 *
 * A pretend index lives in the connection's own memory and survives ROLLBACK,
 * so callers must always reset HypoPG when done ({@link #withPretendIndex}).
 *
 * Tested by HypoIndexTest.
 */
final class HypoIndex {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** At least a 5% cost drop/rise counts as improved or regressed. */
    static final double CHANGE_THRESHOLD = 0.05;

    private static final Pattern CREATE_INDEX = Pattern.compile(
            "^\\s*CREATE\\s+(?:UNIQUE\\s+)?INDEX\\b.*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private HypoIndex() {}

    /** A pretend index created by HypoPG, plus its estimated size in bytes. */
    record Created(long oid, String name, long estimatedBytes) {}

    /** Whether a query got cheaper, more expensive, or stayed roughly the same. */
    enum Verdict {
        IMPROVED,
        REGRESSED,
        UNCHANGED
    }

    /** Before vs. after estimated cost for one query run. */
    record Comparison(double beforeCost, double afterCost, boolean usedIndex, Verdict verdict) {}

    /** Work to run while a pretend index is active on the connection. */
    @FunctionalInterface
    interface Work<T> {
        T run(Created created) throws SQLException;
    }

    /**
     * True only for a single {@code CREATE [UNIQUE] INDEX ...} statement.
     * Trailing semicolon is allowed; a second statement after a semicolon is not.
     */
    static boolean isCreateIndex(String ddl) {
        if (ddl == null || ddl.isBlank()) {
            return false;
        }
        String trimmed = ddl.strip();
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).stripTrailing();
        }
        if (trimmed.contains(";")) {
            return false;
        }
        return CREATE_INDEX.matcher(trimmed).matches();
    }

    /** Root "Total Cost" from an {@code EXPLAIN (FORMAT JSON)} plan. */
    static double totalCost(String planJson) {
        return JSON.readTree(planJson).required(0).required("Plan").required("Total Cost").doubleValue();
    }

    /** True if any step in the JSON plan uses an index with {@code indexName}. */
    static boolean usesIndex(String planJson, String indexName) {
        return usesIndex(JSON.readTree(planJson).required(0).required("Plan"), indexName);
    }

    private static boolean usesIndex(JsonNode step, String indexName) {
        if (indexName.equals(step.path("Index Name").asString(""))) {
            return true;
        }
        for (JsonNode child : step.path("Plans")) {
            if (usesIndex(child, indexName)) {
                return true;
            }
        }
        return false;
    }

    /** Ask HypoPG to create the pretend index and estimate its size. */
    static Created create(Connection conn, String ddl) throws SQLException {
        String sql = """
                SELECT indexrelid, indexname, hypopg_relation_size(indexrelid)
                FROM hypopg_create_index(?);
                """;

        try(PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ddl);
            try(ResultSet resultSet = ps.executeQuery()) {
                if(resultSet != null) {
                    resultSet.next();
                    Long oid = resultSet.getLong(1);
                    String name = resultSet.getString(2);
                    Long estBytes = resultSet.getLong(3);

                    return new Created(oid, name, estBytes);
                }
            }
        }
        return null;
    }

    /** Clear every pretend index on this connection via {@code hypopg_reset()}. */
    static void reset(Connection conn) throws SQLException {
        String sql = """
                SELECT hypopg_reset();
                """;
        try(PreparedStatement ps = conn.prepareStatement(sql)) {
            try(ResultSet rs = ps.executeQuery()) {

            }
        }
    }

    /** Compare estimated cost before vs. after adding the pretend index using ±5% threshold. */
    static Comparison compare(double beforeCost, double afterCost, boolean usedIndex) {
        if (beforeCost <= 0) {
            return new Comparison(beforeCost, afterCost, usedIndex, Verdict.UNCHANGED);
        } else if (afterCost <= beforeCost * (1 - CHANGE_THRESHOLD)) {
            return new Comparison(beforeCost, afterCost, usedIndex, Verdict.IMPROVED);
        } else if (afterCost >= beforeCost * (1 + CHANGE_THRESHOLD)) {
            return new Comparison(beforeCost, afterCost, usedIndex, Verdict.REGRESSED);
        }

        return new Comparison(beforeCost, afterCost, usedIndex, Verdict.UNCHANGED);
    }

    /** Run {@code work} with the pretend index active, always resetting HypoPG in {@code finally}. */
    static <T> T withPretendIndex(Connection conn, String ddl, Work<T> work) throws SQLException {
        Created created = create(conn, ddl);
        try {
            return work.run(created);
        } finally {
            reset(conn);
        }
    }
}
