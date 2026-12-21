package com.querysmith;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.List;

import org.postgresql.PGConnection;
import org.postgresql.jdbc.PreferQueryMode;

/**
 * One run of EXPLAIN on a live database, made safe (docs/DESIGN.md, M3):
 * timed with values, or planned without them.
 *
 * The tool's login is already read-only (M2). Each run adds three more
 * guards, all ending with the run:
 * <ul>
 *   <li>a read-only transaction, which refuses anything that changes data,
 *       however it is written: an UPDATE inside a WITH, nextval(), row locks;</li>
 *   <li>a time limit, so a ten-minute query is stopped;</li>
 *   <li>a lock limit, so the run never waits in line behind another
 *       session's lock.</li>
 * </ul>
 *
 * Tested by SafeRunTest.
 */
final class SafeRun {

    /** How long a run may wait for another session's lock before giving up. */
    static final Duration LOCK_WAIT = Duration.ofSeconds(1);

    private SafeRun() {}

    /** What one run gave back. */
    sealed interface Outcome {}

    /** The plan as PostgreSQL returned it, with output rows joined by "\n". */
    record Plan(String text) implements Outcome {}

    /** Stopped by the time limit. Postgres's error code 57014. */
    record TimedOut() implements Outcome {}

    /** Gave up waiting for another session's lock. Error code 55P03. */
    record Locked() implements Outcome {}

    /**
     * Refused by Postgres: a change inside a read-only transaction (error
     * code 25006), or something the login has no permission for (42501).
     *
     * @param reason Postgres's own message, for the report
     */
    record Refused(String reason) implements Outcome {}

    /**
     * Runs {@code EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)} on the query, safely.
     *
     * <ol>
     *   <li>Starts a transaction and makes it read-only.</li>
     *   <li>Sets {@code statement_timeout} to {@code timeout} and
     *       {@code lock_timeout} to {@link #LOCK_WAIT}, for this transaction
     *       only.</li>
     *   <li>Runs {@code EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) } followed by the query.
     *       Each {@code ?} gets the value at the same position in
     *       {@code values}, handed over as a placeholder and never pasted into
     *       the SQL. No type is given with it, so Postgres takes the type from
     *       whatever the value is compared with: "1" becomes a number when it
     *       is compared with an int column.</li>
     *   <li>Always rolls back, whatever happened, and leaves the connection as
     *       it found it: auto-commit as before, no limits left behind.</li>
     * </ol>
     *
     * The errors listed on the outcomes above come back as those outcomes.
     * Any other error is thrown.
     *
     * @param query  the query with a {@code ?} wherever pg_stat_statements
     *               wrote {@code $1}, {@code $2}, and so on (ParamFinder does
     *               that)
     * @param values one per {@code ?}, in the order the {@code ?}s appear,
     *               as text
     */
    static Outcome explainAnalyze(Connection conn, String query, List<String> values, Duration timeout)
            throws SQLException {
        return explain(conn, timeout, () -> {
            String SQLQuery = "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + query;

            try (PreparedStatement ps = conn.prepareStatement(SQLQuery)) {
                for(int i = 0; i < values.size(); i++) {
                    ps.setObject(i+1, values.get(i), Types.OTHER);
                }

                try(ResultSet rs = ps.executeQuery()) {
                    return lines(rs);
                }
            }
        });
    }

    /**
     * Plain {@code EXPLAIN (FORMAT JSON)} with real values bound, under the
     * same guards as {@link #explainAnalyze}. Nothing executes, so HypoPG
     * pretend indexes appear in this plan.
     */
    static Outcome explainJson(Connection conn, String query, List<String> values, Duration timeout)
            throws SQLException {
        return explain(conn, timeout, () -> {
            String sql = "EXPLAIN (FORMAT JSON) " + query;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < values.size(); i++) {
                    ps.setObject(i + 1, values.get(i), Types.OTHER);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return lines(rs);
                }
            }
        });
    }

    /**
     * The plan without values, {@code EXPLAIN (GENERIC_PLAN)}, under the same
     * guards as {@link #explainAnalyze}. Nothing is run, but planning still
     * takes a light lock on each table, and waits behind a migration's lock
     * like any read.
     *
     * Every guess in it is for an average value, so it is an estimate only.
     * Needs Postgres 16 or later.
     *
     * @param query as pg_stat_statements wrote it, with {@code $1},
     *              {@code $2} left in
     */
    static Outcome genericPlan(Connection conn, String query, Duration timeout) throws SQLException {
        return explain(conn, timeout, () -> plain(conn, "EXPLAIN (GENERIC_PLAN) " + query));
    }

    /**
     * The same plan as JSON, with every table and column named in full
     * ({@code VERBOSE}), for ParamFinder to read.
     */
    static Outcome genericPlanJson(Connection conn, String query, Duration timeout) throws SQLException {
        return explain(conn, timeout, () -> plain(conn, "EXPLAIN (GENERIC_PLAN, VERBOSE, FORMAT JSON) " + query));
    }

    /** Work to do inside the guards. */
    interface Work<T> {
        T run() throws SQLException;
    }

    /**
     * Does {@code work} inside the three guards, then rolls back, whatever
     * happened, and leaves the connection as it found it:
     * <ol>
     *   <li>a transaction, made read-only;</li>
     *   <li>{@code statement_timeout} set to {@code timeout} and
     *       {@code lock_timeout} to {@link #LOCK_WAIT}, for this transaction
     *       only;</li>
     *   <li>auto-commit put back as before, and no limits left behind.</li>
     * </ol>
     * Errors are thrown as they are. Values uses this too, so that reading a
     * sample of a table cannot wait in line behind a migration either.
     */
    static <T> T guarded(Connection conn, Duration timeout, Work<T> work) throws SQLException {
        boolean autoCommitInitStatus = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            try(Statement st = conn.createStatement()) {
                st.execute("SET TRANSACTION READ ONLY");
                st.execute("SET LOCAL lock_timeout = " + LOCK_WAIT.toMillis());
                st.execute("SET LOCAL statement_timeout = " + timeout.toMillis());
            }
            return work.run();
        }
        finally {
            conn.rollback();
            if(autoCommitInitStatus)
                conn.setAutoCommit(true);
        }
    }

    /** One EXPLAIN inside the guards, with the errors on the outcomes above turned into those outcomes. */
    private static Outcome explain(Connection conn, Duration timeout, Work<String> explain) throws SQLException {
        try {
            return new Plan(guarded(conn, timeout, explain));
        } catch (SQLException e) {
            return switch (String.valueOf(e.getSQLState())) {
                case "57014" -> new TimedOut();
                case "55P03" -> new Locked();
                case "25006", "42501" -> new Refused(e.getMessage());
                default -> throw e;
            };
        }
    }

    // A plain Statement, not a PreparedStatement: the driver would read any
    // ? in the query as a placeholder, and the query's own $1 has no value.
    // Sent in one step, or Postgres asks for that value (Database.properties).
    private static String plain(Connection conn, String sql) throws SQLException {
        if (conn.unwrap(PGConnection.class).getPreferQueryMode() != PreferQueryMode.EXTENDED_FOR_PREPARED) {
            throw new IllegalStateException("the plan without values needs the driver setting "
                    + "preferQueryMode=extendedForPrepared, which the tool sets itself: leave preferQueryMode "
                    + "out of the --db URL");
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return lines(rs);
        }
    }

    /** EXPLAIN's rows joined with "\n". */
    private static String lines(ResultSet rs) throws SQLException {
        StringBuilder sb = new StringBuilder();
        while (rs.next()) {
            if(!sb.isEmpty())
                sb.append("\n");

            sb.append(rs.getString(1));
        }
        return sb.toString();
    }
}
