package id.prasetya.jwebdbadmin;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** JDBC helpers for a target database connection: execution, metadata, row editing. */
public final class Db {

    private Db() {}

    // ---------- query execution ----------

    static List<Object> execute(Connection c, String sql, int maxRows, boolean forbidDestructive)
            throws SQLException {
        List<String> stmts = split(sql);
        if (stmts.isEmpty()) throw new SQLException("Nothing to execute");
        if (forbidDestructive) {
            for (String one : stmts) {
                String w = firstWord(one);
                if (w.equals("delete") || w.equals("drop") || w.equals("truncate")) {
                    throw new SQLException("Destructive SQL is not allowed");
                }
            }
        }
        List<Object> results = new ArrayList<Object>();
        for (String one : stmts) results.add(runOne(c, one, maxRows));
        return results;
    }

    /**
     * Statement.setMaxRows is deliberately NOT used: old MySQL Connector/J turns it
     * into "SET [OPTION] SQL_SELECT_LIMIT=n" which MariaDB 10 rejects — and after one
     * failed attempt the driver keeps emitting "...=DEFAULT", poisoning the whole
     * connection. The row cap is applied while reading instead, with row-by-row
     * streaming on the MySQL protocol so large results don't buffer in memory.
     */
    private static Map<String, Object> runOne(Connection c, String sql, int maxRows) throws SQLException {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        long t0 = System.currentTimeMillis();
        Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        try {
            try {
                String url = c.getMetaData().getURL();
                if (url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")))
                    st.setFetchSize(Integer.MIN_VALUE);
            } catch (Exception ignore) {}
            boolean hasRs = st.execute(sql);
            if (hasRs) {
                ResultSet rs = st.getResultSet();
                try {
                    ResultSetMetaData md = rs.getMetaData();
                    int nc = md.getColumnCount();
                    List<Object> cols = new ArrayList<Object>();
                    for (int i = 1; i <= nc; i++) {
                        Map<String, Object> col = new LinkedHashMap<String, Object>();
                        col.put("name", md.getColumnLabel(i));
                        col.put("type", md.getColumnTypeName(i));
                        cols.add(col);
                    }
                    List<Object> rows = new ArrayList<Object>();
                    boolean truncated = false;
                    while (rs.next()) {
                        if (rows.size() >= maxRows) { truncated = true; break; }
                        List<Object> row = new ArrayList<Object>(nc);
                        for (int i = 1; i <= nc; i++) row.add(cell(rs, i));
                        rows.add(row);
                    }
                    out.put("columns", cols);
                    out.put("rows", rows);
                    out.put("truncated", truncated);
                    Map<String, Object> edit = editableInfo(c, sql, cols);
                    if (edit != null) out.put("editable", edit);
                } finally {
                    try { rs.close(); } catch (Exception ignore) {}
                }
            } else {
                out.put("updateCount", st.getUpdateCount());
            }
        } finally {
            try { st.close(); } catch (Exception ignore) {}
        }
        out.put("ms", System.currentTimeMillis() - t0);
        return out;
    }

    private static Object cell(ResultSet rs, int i) throws SQLException {
        Object v = rs.getObject(i);
        if (v == null) return null;
        if (v instanceof byte[]) {
            byte[] b = (byte[]) v;
            StringBuilder sb = new StringBuilder("0x");
            for (int k = 0; k < b.length && k < 64; k++) sb.append(String.format("%02x", b[k]));
            if (b.length > 64) sb.append("… (").append(b.length).append(" bytes)");
            return sb.toString();
        }
        if (v instanceof java.sql.Clob) {
            java.sql.Clob cl = (java.sql.Clob) v;
            long len = cl.length();
            return cl.getSubString(1, (int) Math.min(len, 100000));
        }
        return String.valueOf(v);
    }

    // ---------- statement splitting (quote/comment aware) ----------

    static List<String> split(String sql) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        int i = 0, n = sql.length();
        while (i < n) {
            char ch = sql.charAt(i);
            if (ch == '\'' || ch == '"' || ch == '`') {
                char q = ch;
                cur.append(ch);
                i++;
                while (i < n) {
                    char d = sql.charAt(i);
                    cur.append(d);
                    i++;
                    if (d == q) {
                        if (q == '\'' && i < n && sql.charAt(i) == '\'') { cur.append('\''); i++; continue; }
                        break;
                    }
                }
            } else if (ch == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                while (i < n && sql.charAt(i) != '\n') { cur.append(sql.charAt(i)); i++; }
            } else if (ch == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                cur.append(sql, i, end);
                i = end;
            } else if (ch == ';') {
                out.add(cur.toString());
                cur.setLength(0);
                i++;
            } else {
                cur.append(ch);
                i++;
            }
        }
        out.add(cur.toString());
        List<String> clean = new ArrayList<String>();
        for (String s : out) if (stripComments(s).trim().length() > 0) clean.add(s);
        return clean;
    }

    static String stripComments(String sql) {
        StringBuilder b = new StringBuilder();
        int i = 0, n = sql.length();
        while (i < n) {
            char ch = sql.charAt(i);
            if (ch == '\'' || ch == '"' || ch == '`') {
                char q = ch;
                b.append(ch);
                i++;
                while (i < n) {
                    char d = sql.charAt(i);
                    b.append(d);
                    i++;
                    if (d == q) break;
                }
            } else if (ch == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                while (i < n && sql.charAt(i) != '\n') i++;
            } else if (ch == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
            } else {
                b.append(ch);
                i++;
            }
        }
        return b.toString();
    }

    static String firstWord(String sql) {
        Matcher m = Pattern.compile("[A-Za-z]+").matcher(stripComments(sql));
        return m.find() ? m.group().toLowerCase() : "";
    }

    // ---------- CSV export ----------

    /** Streams the FULL result of a single statement as CSV — no row limit (old Download CSV). */
    static void writeCsv(Connection c, String sql, java.io.OutputStream os) throws java.io.IOException {
        try {
            Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
            try {
                try { // stream row-by-row on MySQL, like the old SqlBean did
                    if (c.getMetaData().getURL().startsWith("jdbc:mysql://")) st.setFetchSize(Integer.MIN_VALUE);
                } catch (Exception ignore) {}
                java.io.Writer w = new java.io.BufferedWriter(new java.io.OutputStreamWriter(os, "UTF-8"));
                boolean hasRs = st.execute(sql);
                if (!hasRs) {
                    w.write("updateCount\r\n" + st.getUpdateCount() + "\r\n");
                    w.flush();
                    return;
                }
                ResultSet rs = st.getResultSet();
                ResultSetMetaData md = rs.getMetaData();
                int nc = md.getColumnCount();
                for (int i = 1; i <= nc; i++) {
                    if (i > 1) w.write(',');
                    w.write(csvField(md.getColumnLabel(i)));
                }
                w.write("\r\n");
                while (rs.next()) {
                    for (int i = 1; i <= nc; i++) {
                        if (i > 1) w.write(',');
                        Object v = cell(rs, i);
                        w.write(v == null ? "" : csvField(String.valueOf(v)));
                    }
                    w.write("\r\n");
                }
                rs.close();
                w.flush();
            } finally {
                try { st.close(); } catch (Exception ignore) {}
            }
        } catch (SQLException e) {
            throw new java.io.IOException(e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    static String csvField(String s) {
        if (s.indexOf(',') < 0 && s.indexOf('"') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0) return s;
        return '"' + s.replace("\"", "\"\"") + '"';
    }

    /** CSV text of an execute() result map (for the AI assistant), capped by maxChars. */
    static String csvOfResult(Map<String, Object> res, int maxChars) {
        List<Object> cols = Json.arr(res.get("columns"));
        if (cols.isEmpty()) return "updateCount\r\n" + Json.num(res.get("updateCount"), -1) + "\r\n";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) b.append(',');
            b.append(csvField(Json.str(Json.obj(cols.get(i)).get("name"), "")));
        }
        b.append("\r\n");
        int rows = 0;
        for (Object ro : Json.arr(res.get("rows"))) {
            List<Object> row = Json.arr(ro);
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) b.append(',');
                Object v = row.get(i);
                b.append(v == null ? "" : csvField(String.valueOf(v)));
            }
            b.append("\r\n");
            rows++;
            if (b.length() > maxChars) {
                b.append("... truncated after ").append(rows).append(" rows ...\r\n");
                break;
            }
        }
        return b.toString();
    }

    // ---------- editable result detection ----------

    private static final Pattern SIMPLE_SELECT = Pattern.compile(
            "^\\s*select\\s+(?!distinct\\b)(.*?)\\s+from\\s+([A-Za-z_][\\w.$]*|`[^`]+`|\"[^\"]+\")"
                    + "(?:\\s+(?:as\\s+)?(?!where\\b|order\\b|limit\\b|group\\b|having\\b|union\\b|join\\b|for\\b)[A-Za-z_]\\w*)?"
                    + "\\s*(?:where\\b.*|order\\s+by\\b.*|limit\\b.*)?$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static Map<String, Object> editableInfo(Connection c, String sql, List<Object> cols) {
        try {
            Matcher m = SIMPLE_SELECT.matcher(stripComments(sql).trim());
            if (!m.matches()) return null;
            String table = unquote(m.group(2));
            List<String> pks = primaryKeys(c, table);
            if (pks.isEmpty()) return null;
            List<String> colNames = new ArrayList<String>();
            for (Object o : cols) colNames.add(Json.str(Json.obj(o).get("name"), "").toLowerCase());
            List<Object> pkOut = new ArrayList<Object>();
            for (String pk : pks) {
                int idx = colNames.indexOf(pk.toLowerCase());
                if (idx < 0) return null; // PK column missing from result -> not editable
                pkOut.add(Json.str(Json.obj(cols.get(idx)).get("name"), pk));
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("table", table);
            out.put("pk", pkOut);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    static String unquote(String id) {
        if (id.length() >= 2 && ((id.startsWith("`") && id.endsWith("`")) || (id.startsWith("\"") && id.endsWith("\""))))
            return id.substring(1, id.length() - 1);
        return id;
    }

    private static List<String> primaryKeys(Connection c, String table) throws SQLException {
        DatabaseMetaData dm = c.getMetaData();
        String catalog = safeCatalog(c);
        String schema = safeSchema(c);
        String bare = table.contains(".") ? table.substring(table.lastIndexOf('.') + 1) : table;
        String[] cands = { bare, bare.toUpperCase(), bare.toLowerCase() };
        for (String cand : cands) {
            List<String> pks = new ArrayList<String>();
            ResultSet rs = dm.getPrimaryKeys(catalog, schema, cand);
            try {
                while (rs.next()) pks.add(rs.getString("COLUMN_NAME"));
            } finally {
                try { rs.close(); } catch (Exception ignore) {}
            }
            if (!pks.isEmpty()) return pks;
        }
        return new ArrayList<String>();
    }

    // ---------- row editing ----------

    static Map<String, Object> updateRow(Connection c, String table, Map<String, Object> pk,
            Map<String, Object> set) throws SQLException {
        if (pk.isEmpty() || set.isEmpty()) throw new SQLException("Missing key or values");
        String q = c.getMetaData().getIdentifierQuoteString();
        if (q == null || q.trim().isEmpty()) q = "";
        Map<String, Integer> types = columnTypes(c, table);

        StringBuilder sb = new StringBuilder("UPDATE ").append(qualified(table, q)).append(" SET ");
        List<String> valCols = new ArrayList<String>();
        List<Object> vals = new ArrayList<Object>();
        boolean first = true;
        for (Map.Entry<String, Object> e : set.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(ident(e.getKey(), q)).append("=?");
            valCols.add(e.getKey());
            vals.add(e.getValue());
        }
        sb.append(" WHERE ");
        first = true;
        for (Map.Entry<String, Object> e : pk.entrySet()) {
            if (!first) sb.append(" AND ");
            first = false;
            if (e.getValue() == null) {
                sb.append(ident(e.getKey(), q)).append(" IS NULL");
            } else {
                sb.append(ident(e.getKey(), q)).append("=?");
                valCols.add(e.getKey());
                vals.add(e.getValue());
            }
        }
        PreparedStatement ps = c.prepareStatement(sb.toString());
        try {
            for (int i = 0; i < vals.size(); i++) {
                Object v = vals.get(i);
                Integer sqlType = types.get(valCols.get(i).toLowerCase());
                setParam(ps, i + 1, v, sqlType);
            }
            int updated = ps.executeUpdate();
            if (updated == 0) throw new SQLException("No row matched the key; it may have been changed elsewhere");
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("updated", updated);
            return out;
        } finally {
            try { ps.close(); } catch (Exception ignore) {}
        }
    }

    /** "2026-11-15", "2026-11-15 10:30", "2026-11-15T10:30:00Z" → "2026-11-15". */
    private static String datePart(String s) {
        s = s.trim();
        return s.length() > 10 ? s.substring(0, 10) : s;
    }

    private static String timePart(String s) {
        s = s.trim();
        int t = Math.max(s.indexOf(' '), s.indexOf('T'));
        if (t >= 0) s = s.substring(t + 1);
        return s.length() == 5 ? s + ":00" : s;
    }

    /** Normalizes date-only, "T" separator, missing seconds and trailing Z for Timestamp.valueOf. */
    private static String timestampText(String s) {
        s = s.trim().replace('T', ' ');
        if (s.endsWith("Z")) s = s.substring(0, s.length() - 1);
        if (s.length() == 10) return s + " 00:00:00";
        if (s.length() == 16) return s + ":00";
        return s;
    }

    private static void setParam(PreparedStatement ps, int idx, Object v, Integer sqlType) throws SQLException {
        if (v == null) {
            ps.setNull(idx, sqlType != null ? sqlType.intValue() : Types.NULL);
            return;
        }
        String s = String.valueOf(v);
        if (sqlType == null) { ps.setObject(idx, s); return; }
        try {
            switch (sqlType.intValue()) {
                case Types.TINYINT: case Types.SMALLINT: case Types.INTEGER: case Types.BIGINT:
                    ps.setLong(idx, Long.parseLong(s.trim())); return;
                case Types.NUMERIC: case Types.DECIMAL: case Types.FLOAT: case Types.DOUBLE: case Types.REAL:
                    ps.setBigDecimal(idx, new java.math.BigDecimal(s.trim())); return;
                case Types.BIT: case Types.BOOLEAN:
                    ps.setBoolean(idx, s.trim().equalsIgnoreCase("true") || s.trim().equals("1")); return;
                case Types.DATE:
                    if (s.trim().isEmpty()) { ps.setNull(idx, sqlType.intValue()); return; }
                    ps.setDate(idx, java.sql.Date.valueOf(datePart(s))); return;
                case Types.TIME:
                    if (s.trim().isEmpty()) { ps.setNull(idx, sqlType.intValue()); return; }
                    ps.setTime(idx, java.sql.Time.valueOf(timePart(s))); return;
                case Types.TIMESTAMP:
                    if (s.trim().isEmpty()) { ps.setNull(idx, sqlType.intValue()); return; }
                    ps.setTimestamp(idx, java.sql.Timestamp.valueOf(timestampText(s))); return;
                default:
                    // Never pass a target SQL type with a String: old Connector/J serializes the
                    // object (Java stream header \xAC\xED) instead of converting it. Let the DB coerce.
                    ps.setString(idx, s); return;
            }
        } catch (IllegalArgumentException e) { // NumberFormatException is a subclass
            throw new SQLException("Value \"" + s + "\" is not valid for this column type"
                    + (sqlType.intValue() == Types.DATE || sqlType.intValue() == Types.TIMESTAMP
                       ? " (use yyyy-mm-dd or yyyy-mm-dd hh:mm:ss)" : ""));
        }
    }

    private static Map<String, Integer> columnTypes(Connection c, String table) {
        Map<String, Integer> out = new HashMap<String, Integer>();
        try {
            DatabaseMetaData dm = c.getMetaData();
            String catalog = safeCatalog(c);
            String schema = safeSchema(c);
            String bare = table.contains(".") ? table.substring(table.lastIndexOf('.') + 1) : table;
            String[] cands = { bare, bare.toUpperCase(), bare.toLowerCase() };
            for (String cand : cands) {
                ResultSet rs = dm.getColumns(catalog, schema, cand, "%");
                try {
                    while (rs.next()) out.put(rs.getString("COLUMN_NAME").toLowerCase(), rs.getInt("DATA_TYPE"));
                } finally {
                    try { rs.close(); } catch (Exception ignore) {}
                }
                if (!out.isEmpty()) break;
            }
        } catch (Exception ignore) {}
        return out;
    }

    private static String qualified(String table, String q) throws SQLException {
        StringBuilder sb = new StringBuilder();
        for (String part : table.split("\\.")) {
            if (sb.length() > 0) sb.append('.');
            sb.append(ident(part, q));
        }
        return sb.toString();
    }

    private static String ident(String name, String q) throws SQLException {
        if (name.trim().isEmpty() || name.contains(";") || (!q.isEmpty() && name.contains(q)))
            throw new SQLException("Invalid identifier: " + name);
        if (q.isEmpty() && !name.matches("[\\w$]+")) throw new SQLException("Invalid identifier: " + name);
        return q + name + q;
    }

    // ---------- schema metadata (for autocomplete + sidebar) ----------

    static Map<String, Object> metadata(Connection c) throws SQLException {
        DatabaseMetaData dm = c.getMetaData();
        String catalog = safeCatalog(c);
        String schema = safeSchema(c);
        Map<String, Map<String, Object>> tables = new LinkedHashMap<String, Map<String, Object>>();
        ResultSet rs = dm.getTables(catalog, schema, "%", new String[] { "TABLE", "VIEW" });
        try {
            while (rs.next()) {
                String t = rs.getString("TABLE_NAME");
                if (t == null) continue;
                Map<String, Object> tb = new LinkedHashMap<String, Object>();
                tb.put("name", t);
                tb.put("type", rs.getString("TABLE_TYPE"));
                tb.put("columns", new ArrayList<Object>());
                tables.put(t.toLowerCase(), tb);
            }
        } finally {
            try { rs.close(); } catch (Exception ignore) {}
        }
        ResultSet rc = dm.getColumns(catalog, schema, "%", "%");
        try {
            while (rc.next()) {
                String t = rc.getString("TABLE_NAME");
                if (t == null) continue;
                Map<String, Object> tb = tables.get(t.toLowerCase());
                if (tb == null) continue;
                Map<String, Object> col = new LinkedHashMap<String, Object>();
                col.put("name", rc.getString("COLUMN_NAME"));
                col.put("type", rc.getString("TYPE_NAME"));
                arrOf(tb.get("columns")).add(col);
            }
        } finally {
            try { rc.close(); } catch (Exception ignore) {}
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("product", dm.getDatabaseProductName() + " " + dm.getDatabaseProductVersion());
        out.put("tables", new ArrayList<Object>(tables.values()));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> arrOf(Object o) { return (List<Object>) o; }

    private static String safeCatalog(Connection c) {
        try { return c.getCatalog(); } catch (Throwable t) { return null; }
    }

    private static String safeSchema(Connection c) {
        try { return c.getSchema(); } catch (Throwable t) { return null; }
    }
}
