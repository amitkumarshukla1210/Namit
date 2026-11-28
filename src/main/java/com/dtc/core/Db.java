package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import org.postgresql.util.PGobject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Small PostgreSQL helper that behaves like the Node backend's `pg` pool.
 *
 * - SQL is written exactly as in the Node routes, with $1, $2 ... placeholders.
 * - Parameters are sent the way node-pg sends them (as untyped text, the JDBC
 *   URL carries stringtype=unspecified), so PostgreSQL works out each type
 *   from the column, just like before.
 * - Rows come back with the same Java value per column type that maps to
 *   node-pg's JSON output (see {@link Json}: NUMERIC and BIGINT as text,
 *   dates as ISO time, JSON columns as-is).
 */
public final class Db {

    /** One result row, columns in SELECT order. */
    public static final class Row extends LinkedHashMap<String, Object> {
        public String str(String k) {
            Object v = get(k);
            return v == null ? null : v.toString();
        }
        public int integer(String k) {
            return ((Number) get(k)).intValue();
        }
        public boolean bool(String k) {
            return Boolean.TRUE.equals(get(k));
        }
    }

    /** Rows plus the affected-row count (node-pg's rowCount). */
    public record Result(List<Row> rows, int rowCount) {
        public Row first() {
            return rows.isEmpty() ? null : rows.get(0);
        }
    }

    @FunctionalInterface
    public interface Work<T> {
        T run(Session s) throws Exception;
    }

    private final DataSource ds;

    public Db(DataSource ds) {
        this.ds = ds;
    }

    public DataSource dataSource() {
        return ds;
    }

    /** pool.query(sql, params) */
    public Result query(String sql, Object... params) {
        try (Connection c = ds.getConnection()) {
            return new Session(c).query(sql, params);
        } catch (SQLException e) {
            throw new DbException(e);
        }
    }

    /** BEGIN ... COMMIT, or ROLLBACK when anything (including an ApiError) is thrown. */
    public <T> T tx(Work<T> work) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                T out = work.run(new Session(c));
                c.commit();
                return out;
            } catch (Throwable t) {
                try { c.rollback(); } catch (SQLException ignore) { /* connection already broken */ }
                throw rethrow(t);
            } finally {
                try { c.setAutoCommit(true); } catch (SQLException ignore) { /* returned to pool anyway */ }
            }
        } catch (SQLException e) {
            throw new DbException(e);
        }
    }

    static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException r) return r;
        if (t instanceof Error e) throw e;
        if (t instanceof SQLException s) return new DbException(s);
        return new RuntimeException(t);
    }

    /** One connection (inside or outside a transaction). */
    public static final class Session {
        private static final Pattern PLACEHOLDER = Pattern.compile("\\$(\\d+)");
        private final Connection c;

        public Session(Connection c) {
            this.c = c;
        }

        public Connection connection() {
            return c;
        }

        public Result query(String sql, Object... params) throws SQLException {
            Matcher m = PLACEHOLDER.matcher(sql);
            StringBuilder jdbcSql = new StringBuilder();
            List<Object> ordered = new ArrayList<>();
            while (m.find()) {
                int n = Integer.parseInt(m.group(1));
                ordered.add(n - 1 < params.length ? params[n - 1] : null);
                m.appendReplacement(jdbcSql, "?");
            }
            m.appendTail(jdbcSql);
            try (PreparedStatement ps = c.prepareStatement(jdbcSql.toString())) {
                for (int i = 0; i < ordered.size(); i++) bind(ps, i + 1, ordered.get(i));
                if (ps.execute()) {
                    try (ResultSet rs = ps.getResultSet()) {
                        List<Row> rows = map(rs);
                        return new Result(rows, rows.size());
                    }
                }
                return new Result(List.of(), Math.max(ps.getUpdateCount(), 0));
            }
        }

        /** A whole .sql file (several statements, $$ function bodies), like client.query(fileText). */
        public void script(String sql) throws SQLException {
            try (Statement st = c.createStatement()) {
                st.execute(sql);
            }
        }

        private void bind(PreparedStatement ps, int i, Object v) throws SQLException {
            if (v instanceof JsonNode n) v = Js.prepare(n);
            if (v == null) {
                ps.setNull(i, Types.OTHER);
            } else if (v instanceof String s) {
                ps.setString(i, s);
            } else if (v instanceof Boolean b) {
                ps.setString(i, b ? "true" : "false");
            } else if (v instanceof Integer || v instanceof Long || v instanceof Short) {
                ps.setString(i, v.toString());
            } else if (v instanceof Double d) {
                ps.setString(i, Js.numberToString(d));
            } else if (v instanceof PgJson j) {
                PGobject o = new PGobject();
                o.setType(j.type());
                o.setValue(j.text());
                ps.setObject(i, o);
            } else if (v instanceof List<?> list) {
                // like node-pg: an untyped '{"a","b"}' literal, so "uuid_col = ANY($1)" works too
                StringBuilder sb = new StringBuilder("{");
                for (int k = 0; k < list.size(); k++) {
                    if (k > 0) sb.append(',');
                    Object x = list.get(k);
                    if (x == null) sb.append("NULL");
                    else sb.append('"').append(x.toString().replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
                }
                ps.setString(i, sb.append('}').toString());
            } else {
                ps.setObject(i, v); // BigDecimal, OffsetDateTime, LocalDate, LocalDateTime read back from the DB
            }
        }

        private static List<Row> map(ResultSet rs) throws SQLException {
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            String[] names = new String[n + 1];
            String[] types = new String[n + 1];
            for (int i = 1; i <= n; i++) {
                names[i] = md.getColumnLabel(i);
                types[i] = md.getColumnTypeName(i);
            }
            List<Row> rows = new ArrayList<>();
            while (rs.next()) {
                Row r = new Row();
                for (int i = 1; i <= n; i++) r.put(names[i], value(rs, i, types[i]));
                rows.add(r);
            }
            return rows;
        }

        private static Object value(ResultSet rs, int i, String type) throws SQLException {
            Object v;
            switch (type) {
                case "int2", "int4" -> { int x = rs.getInt(i); v = rs.wasNull() ? null : x; }
                case "int8" -> { long x = rs.getLong(i); v = rs.wasNull() ? null : x; }
                case "numeric" -> v = rs.getBigDecimal(i);
                case "float4", "float8" -> { double x = rs.getDouble(i); v = rs.wasNull() ? null : x; }
                case "bool" -> { boolean x = rs.getBoolean(i); v = rs.wasNull() ? null : x; }
                case "timestamptz" -> v = rs.getObject(i, OffsetDateTime.class);
                case "timestamp" -> v = rs.getObject(i, LocalDateTime.class);
                case "date" -> v = rs.getObject(i, LocalDate.class);
                case "json", "jsonb" -> { String s = rs.getString(i); v = s == null ? null : new PgJson(type, s); }
                default -> v = rs.getString(i); // text, uuid, enums
            }
            return v;
        }
    }

    /** A json/jsonb value read from the database, kept as its exact text. */
    public record PgJson(String type, String text) {}

    /** Wraps SQLException so routes don't need "throws"; keeps the SQLSTATE for the 409 mapping. */
    public static final class DbException extends RuntimeException {
        public DbException(SQLException e) {
            super(e.getMessage(), e);
        }
        public String sqlState() {
            return ((SQLException) getCause()).getSQLState();
        }
    }
}
