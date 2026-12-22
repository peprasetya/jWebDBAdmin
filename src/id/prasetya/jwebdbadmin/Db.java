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
        return execute(c, sql, maxRows, forbidDestructive, Config.queryTimeout());
    }

    /** Runs a script statement by statement. timeoutSeconds 0 means no limit. */
    static List<Object> execute(Connection c, String sql, int maxRows, boolean forbidDestructive, int timeoutSeconds)
            throws SQLException {
        int d = dialect(c);
        List<String> stmts = split(sql, d);
        if (stmts.isEmpty()) throw new SQLException("Nothing to execute");
        if (forbidDestructive) {
            for (String one : stmts) {
                String problem = destructiveProblem(one, d);
                if (problem != null) throw new SQLException(problem);
            }
        }
        List<Object> results = new ArrayList<Object>();
        for (String one : stmts) results.addAll(runOne(c, one, maxRows, timeoutSeconds, d));
        return results;
    }

    /** Most results one statement may return (procedures can return several). */
    private static final int MAX_RESULTS = 50;

    /** Row-by-row streaming on the MySQL protocol, so large results don't buffer in memory. */
    static boolean streams(Connection c) {
        try {
            String url = c.getMetaData().getURL();
            return url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:"));
        } catch (Exception e) {
            return false;
        }
    }

    /** setQueryTimeout where the driver supports it. */
    static void timeout(Statement st, int seconds) {
        if (seconds <= 0) return;
        try { st.setQueryTimeout(seconds); } catch (Exception ignore) {}
    }

    /**
     * Statement.setMaxRows is deliberately NOT used: old MySQL Connector/J turns it
     * into "SET [OPTION] SQL_SELECT_LIMIT=n" which MariaDB 10 rejects — and after one
     * failed attempt the driver keeps emitting "...=DEFAULT", poisoning the whole
     * connection. The row cap is applied while reading instead, with row-by-row
     * streaming on the MySQL protocol so large results don't buffer in memory.
     */
    private static List<Map<String, Object>> runOne(Connection c, String sql, int maxRows, int timeoutSeconds, int d)
            throws SQLException {
        List<Map<String, Object>> all = new ArrayList<Map<String, Object>>();
        long t0 = System.currentTimeMillis();
        Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        try {
            boolean streaming = streams(c);
            if (streaming) st.setFetchSize(Integer.MIN_VALUE);
            timeout(st, timeoutSeconds);
            boolean hasRs = st.execute(sql);
            boolean first = true;
            while (true) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                if (hasRs) {
                    boolean truncated = false;
                    List<Object> cols = new ArrayList<Object>();
                    ResultSet rs = st.getResultSet();
                    try {
                        ResultSetMetaData md = rs.getMetaData();
                        int nc = md.getColumnCount();
                        for (int i = 1; i <= nc; i++) {
                            Map<String, Object> col = new LinkedHashMap<String, Object>();
                            col.put("name", md.getColumnLabel(i));
                            col.put("type", md.getColumnTypeName(i));
                            cols.add(col);
                        }
                        List<Object> rows = new ArrayList<Object>();
                        while (rs.next()) {
                            if (rows.size() >= maxRows) { truncated = true; break; }
                            List<Object> row = new ArrayList<Object>(nc);
                            for (int i = 1; i <= nc; i++) row.add(cell(rs, i));
                            rows.add(row);
                        }
                        out.put("columns", cols);
                        out.put("rows", rows);
                        out.put("truncated", truncated);
                        // Closing a streaming result reads every remaining row; stop the server sending them.
                        if (truncated && streaming) try { st.cancel(); } catch (Exception ignore) {}
                    } finally {
                        try { rs.close(); } catch (Exception ignore) {}
                    }
                    // Only after the result is closed: a streaming MySQL connection can't run
                    // the primary-key lookup while a result is still open.
                    if (first) {
                        Map<String, Object> edit = editableInfo(c, sql, cols, d);
                        if (edit != null) out.put("editable", edit);
                    }
                    all.add(out);
                    if (truncated && streaming) break; // the statement was cancelled
                } else {
                    int count = st.getUpdateCount();
                    if (count == -1) break; // no more results
                    out.put("updateCount", count);
                    all.add(out);
                }
                first = false;
                if (all.size() >= MAX_RESULTS) break;
                hasRs = st.getMoreResults();
            }
        } finally {
            try { st.close(); } catch (Exception ignore) {}
        }
        if (all.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("updateCount", -1);
            all.add(out);
        }
        long ms = System.currentTimeMillis() - t0;
        for (Map<String, Object> out : all) out.put("ms", ms);
        return all;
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

    // ---------- SQL text scanning (quote/comment aware, per database dialect) ----------

    static final int GENERIC = 0, MYSQL = 1, POSTGRES = 2;

    /** The SQL dialect of a connection, from its JDBC URL. */
    static int dialect(Connection c) {
        try { return dialectOf(c.getMetaData().getURL()); } catch (Exception e) { return GENERIC; }
    }

    static int dialectOf(String url) {
        if (url == null) return GENERIC;
        String u = url.toLowerCase();
        if (u.startsWith("jdbc:mysql:") || u.startsWith("jdbc:mariadb:")) return MYSQL;
        if (u.startsWith("jdbc:postgresql:") || u.startsWith("jdbc:pgsql:")) return POSTGRES;
        return GENERIC;
    }

    /** Kinds of pieces in SQL text. EXEC is code inside a MySQL executable comment (slash-star-bang). */
    private static final int CODE = 0, STRING = 1, COMMENT = 2, EXEC = 3;

    /** Cuts SQL text into {kind, from, to} pieces. */
    private static List<int[]> pieces(String sql, int d) {
        List<int[]> out = new ArrayList<int[]>();
        scan(sql, 0, sql.length(), d, false, out);
        return out;
    }

    private static boolean identChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static void scan(String sql, int from, int n, int d, boolean inExec, List<int[]> out) {
        int i = from, codeFrom = from;
        int codeKind = inExec ? EXEC : CODE;
        while (i < n) {
            char ch = sql.charAt(i);
            char next = i + 1 < n ? sql.charAt(i + 1) : '\0';
            int kind = -1, end = -1;
            if (ch == '\'' || ch == '"' || ch == '`') {
                // MySQL: backslash escapes in '' and "" strings. Postgres: only in E'' strings.
                boolean bs = (d == MYSQL && ch != '`')
                        || (d == POSTGRES && ch == '\'' && i > from
                            && (sql.charAt(i - 1) == 'E' || sql.charAt(i - 1) == 'e')
                            && (i - 1 == from || !identChar(sql.charAt(i - 2))));
                kind = STRING;
                end = quotedEnd(sql, i, n, ch, bs);
            } else if (ch == '-' && next == '-'
                    && (d != MYSQL || i + 2 >= n || sql.charAt(i + 2) <= ' ')) { // MySQL needs "-- "
                kind = COMMENT;
                end = lineEnd(sql, i, n);
            } else if (ch == '#' && d == MYSQL) {
                kind = COMMENT;
                end = lineEnd(sql, i, n);
            } else if (ch == '/' && next == '*') {
                if (d == MYSQL && i + 2 < n && sql.charAt(i + 2) == '!') {
                    // Executable comment: MySQL runs what is inside, so it is code, not a comment.
                    int body = i + 3;
                    while (body < n && body < i + 9 && Character.isDigit(sql.charAt(body))) body++;
                    int close = sql.indexOf("*/", body);
                    if (close < 0 || close > n) close = n;
                    if (codeFrom < i) out.add(new int[] { codeKind, codeFrom, i });
                    out.add(new int[] { COMMENT, i, body });
                    scan(sql, body, close, d, true, out);
                    int after = Math.min(n, close + 2);
                    if (close < after) out.add(new int[] { COMMENT, close, after });
                    i = after;
                    codeFrom = after;
                    continue;
                }
                kind = COMMENT;
                end = blockCommentEnd(sql, i, n, d == POSTGRES);
            } else if (ch == '$' && d == POSTGRES && (i == from || !identChar(sql.charAt(i - 1)))) {
                int j = i + 1;
                if (j < n && !Character.isDigit(sql.charAt(j))) {
                    while (j < n && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) j++;
                    if (j < n && sql.charAt(j) == '$') {
                        String tag = sql.substring(i, j + 1);
                        int close = sql.indexOf(tag, j + 1);
                        kind = STRING;
                        end = close < 0 || close + tag.length() > n ? n : close + tag.length();
                    }
                }
            }
            if (kind < 0) { i++; continue; }
            if (codeFrom < i) out.add(new int[] { codeKind, codeFrom, i });
            out.add(new int[] { kind, i, end });
            i = end;
            codeFrom = end;
        }
        if (codeFrom < n) out.add(new int[] { codeKind, codeFrom, n });
    }

    private static int quotedEnd(String sql, int i, int n, char q, boolean backslash) {
        int j = i + 1;
        while (j < n) {
            char c = sql.charAt(j);
            if (backslash && c == '\\') { j += 2; continue; }
            if (c == q) {
                if (j + 1 < n && sql.charAt(j + 1) == q) { j += 2; continue; }
                return j + 1;
            }
            j++;
        }
        return n;
    }

    private static int lineEnd(String sql, int i, int n) {
        int e = sql.indexOf('\n', i);
        return e < 0 || e > n ? n : e;
    }

    private static int blockCommentEnd(String sql, int i, int n, boolean nested) {
        int depth = 1, j = i + 2;
        while (j < n) {
            if (sql.charAt(j) == '*' && j + 1 < n && sql.charAt(j + 1) == '/') {
                j += 2;
                if (--depth == 0 || !nested) return j;
            } else if (nested && sql.charAt(j) == '/' && j + 1 < n && sql.charAt(j + 1) == '*') {
                depth++;
                j += 2;
            } else j++;
        }
        return n;
    }

    static List<String> split(String sql) { return split(sql, GENERIC); }

    /** Splits a script at top-level semicolons, keeping each statement's comments. */
    static List<String> split(String sql, int d) {
        List<String> out = new ArrayList<String>();
        int stmtFrom = 0;
        for (int[] p : pieces(sql, d)) {
            if (p[0] != CODE) continue;
            for (int k = p[1]; k < p[2]; k++) {
                if (sql.charAt(k) == ';') {
                    out.add(sql.substring(stmtFrom, k));
                    stmtFrom = k + 1;
                }
            }
        }
        out.add(sql.substring(stmtFrom));
        List<String> clean = new ArrayList<String>();
        for (String s : out) if (stripComments(s, d).trim().length() > 0) clean.add(s);
        return clean;
    }

    static String stripComments(String sql) { return stripComments(sql, GENERIC); }

    /** The statement without comments (strings kept; MySQL executable comments kept as code). */
    static String stripComments(String sql, int d) {
        StringBuilder b = new StringBuilder();
        for (int[] p : pieces(sql, d)) {
            if (p[0] == COMMENT) b.append(' ');
            else b.append(sql, p[1], p[2]);
        }
        return b.toString();
    }

    /** Only the code a server would parse as keywords: comments dropped, string contents blanked. */
    static String codeOnly(String sql, int d) {
        StringBuilder b = new StringBuilder();
        for (int[] p : pieces(sql, d)) {
            if (p[0] == COMMENT) b.append(' ');
            else if (p[0] == STRING) b.append(" '' ");
            else b.append(sql, p[1], p[2]);
        }
        return b.toString();
    }

    static String firstWord(String sql) { return firstWord(sql, GENERIC); }

    static String firstWord(String sql, int d) {
        Matcher m = Pattern.compile("[A-Za-z]+").matcher(codeOnly(sql, d));
        return m.find() ? m.group().toLowerCase() : "";
    }

    private static final Pattern DELETES = Pattern.compile("\\b(delete|truncate|drop)\\b", Pattern.CASE_INSENSITIVE);

    /**
     * Why a statement is refused while destructive queries are forbidden, or null. A convenience
     * against slips, not a security boundary: anyone who may run UPDATE can still lose data.
     */
    static String destructiveProblem(String stmt, int d) {
        String code = codeOnly(stmt, d);
        if (code.indexOf(';') >= 0) // only possible inside a MySQL executable comment
            return "Destructive SQL is not allowed: a semicolon inside a /*! */ comment hides a second statement";
        String w = firstWord(code, GENERIC);
        if (w.equals("delete") || w.equals("drop") || w.equals("truncate"))
            return "Destructive SQL is not allowed";
        if (w.equals("with") && DELETES.matcher(code).find())
            return "Destructive SQL is not allowed (DELETE inside WITH)";
        return null;
    }

    // ---------- CSV export ----------

    /** Streams the FULL result of a single statement as CSV — no row limit (old Download CSV). */
    static void writeCsv(Connection c, String sql, java.io.OutputStream os) throws java.io.IOException {
        try {
            Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
            try {
                if (streams(c)) st.setFetchSize(Integer.MIN_VALUE); // row by row on MySQL and MariaDB
                timeout(st, Config.queryTimeout());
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

    private static Map<String, Object> editableInfo(Connection c, String sql, List<Object> cols, int d) {
        try {
            Matcher m = SIMPLE_SELECT.matcher(stripComments(sql, d).trim());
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
        timeout(ps, Config.queryTimeout());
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
        String quote = "\"";
        try { String q = dm.getIdentifierQuoteString(); if (q != null && q.trim().length() == 1) quote = q.trim(); }
        catch (Exception ignore) {}
        out.put("quote", quote); // for quoting table names in generated SQL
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
