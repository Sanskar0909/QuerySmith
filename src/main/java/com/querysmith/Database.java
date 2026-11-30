package com.querysmith;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/** How every command connects. The tests connect the same way (TestDatabase). */
final class Database {

    private Database() {}

    static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, properties());
    }

    /** Who the tool is connected as, and to what. */
    record Connected(String login, String database, String version) {
        String line() {
            return "Connected as " + login + " to " + database + " (PostgreSQL " + version + ")";
        }
    }

    static Connected connected(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(
                        // server_version reads like "18.6 (Debian 18.6-1.pgdg13+2)"; keep the "18.6".
                        "SELECT current_user, current_database(), split_part(current_setting('server_version'), ' ', 1)")) {
            rs.next();
            return new Connected(rs.getString(1), rs.getString(2), rs.getString(3));
        }
    }

    /** The driver settings the tool relies on. */
    static Properties properties() {
        Properties props = new Properties();
        // Shows as application_name in pg_stat_activity, so whoever looks at
        // the database's live connections can see which one is this tool.
        props.setProperty("ApplicationName", "querysmith");
        // By default the driver sends every statement in two steps: the SQL
        // first, the values after. Postgres then wants a value for each $1,
        // and the plan without values has none (SafeRun.genericPlan). With
        // this, a plain Statement goes in one step, while a PreparedStatement
        // still sends its values separately, never pasted into the SQL.
        props.setProperty("preferQueryMode", "extendedForPrepared");
        return props;
    }
}
