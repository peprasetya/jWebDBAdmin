package id.prasetya.jwebdbadmin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI assistant against any OpenAI-compatible chat endpoint (e.g. Ollama).
 * Configure ai.url / ai.key / ai.model in database.properties.
 *
 * The model gets a run_sql tool: read-only statements (SELECT / SHOW /
 * DESCRIBE / EXPLAIN / WITH / PRAGMA) run automatically and return CSV;
 * anything else is NOT executed — it is returned to the browser as a
 * suggestion the user can send to the SQL editor.
 */
public final class Ai {

    private Ai() {}

    private static final int MAX_TOOL_TURNS = 6;
    private static final int TOOL_CSV_MAX_CHARS = 200000;   // qwen-class models have huge contexts
    private static final int SCHEMA_CACHE_MS = 5 * 60 * 1000;

    static boolean enabled() {
        return Config.aiUrl() != null && Config.aiModel() != null;
    }

    /** One SSE event sink; implementations must flush after every event. */
    interface Sse {
        void event(String type, Object data) throws IOException;
    }

    static Sse sseOut(final OutputStream os) {
        return new Sse() {
            public void event(String type, Object data) throws IOException {
                os.write(("event: " + type + "\ndata: " + Json.write(data) + "\n\n").getBytes("UTF-8"));
                os.flush();
            }
        };
    }

    /**
     * Streaming chat: pushes SSE events while the model works.
     *   token {t}   — assistant text as it is generated
     *   think {t}   — reasoning text (models that stream it separately)
     *   run   {sql} — a read-only tool call is about to execute
     *   ran   {sql, ok, error?} — tool call finished
     *   done  {reply, suggestions, toolRuns} — final answer
     *   error {error}
     */
    static void chatStream(Core.Sess sess, String databaseId, Connection target,
            List<Object> history, String editorSql, String resultCsv, String reasoningEffort,
            OutputStream os) throws IOException {
        Sse sse = sseOut(os);
        try {
            if (!enabled()) throw new IOException("AI is not configured (set ai.url and ai.model)");

            List<Object> msgs = new ArrayList<Object>();
            msgs.add(Core.map("role", "system", "content",
                    systemPrompt(sess, databaseId, target, editorSql, resultCsv)));
            for (Object m : history) {
                Map<String, Object> h = Json.obj(m);
                String role = Json.str(h.get("role"), "");
                if (role.equals("user") || role.equals("assistant"))
                    msgs.add(Core.map("role", role, "content", Json.str(h.get("content"), "")));
            }

            List<Object> suggestions = new ArrayList<Object>();
            List<Object> toolRuns = new ArrayList<Object>();
            String reply = "";

            for (int turn = 0; turn < MAX_TOOL_TURNS; turn++) {
                Map<String, Object> message = completeStream(msgs, reasoningEffort, sse);
                msgs.add(message);
                reply = Json.str(message.get("content"), "");
                List<Object> toolCalls = Json.arr(message.get("tool_calls"));
                if (toolCalls.isEmpty()) break;

                for (Object tco : toolCalls) {
                    Map<String, Object> tc = Json.obj(tco);
                    String id = Json.str(tc.get("id"), "");
                    Map<String, Object> fn = Json.obj(tc.get("function"));
                    String sql = "";
                    try {
                        sql = Json.str(Json.obj(Json.parse(Json.str(fn.get("arguments"), "{}"))).get("sql"), "");
                    } catch (Exception ignore) {}
                    String content;
                    if (sql.trim().isEmpty()) {
                        content = "Error: no sql argument given.";
                    } else if (isReadOnly(sql, Db.dialect(target))) {
                        sse.event("run", Core.map("sql", sql));
                        Map<String, Object> runInfo;
                        try {
                            List<Object> results = runReadOnly(target, sql);
                            StringBuilder b = new StringBuilder();
                            for (Object r : results)
                                b.append(Db.csvOfResult(Json.obj(r), TOOL_CSV_MAX_CHARS / results.size())).append("\r\n");
                            content = b.toString();
                            runInfo = Core.map("sql", sql, "ok", Boolean.TRUE);
                        } catch (Exception e) {
                            content = "SQL error: " + Core.redact(e.getMessage());
                            runInfo = Core.map("sql", sql, "ok", Boolean.FALSE, "error", String.valueOf(Core.redact(e.getMessage())));
                        }
                        toolRuns.add(runInfo);
                        sse.event("ran", runInfo);
                    } else {
                        suggestions.add(sql);
                        content = "NOT EXECUTED: this statement modifies data or schema, so it was not run automatically. "
                                + "It is shown to the user as a suggestion with a run button. Do not assume it ran.";
                    }
                    Map<String, Object> toolMsg = Core.map("role", "tool", "content", content);
                    if (id.length() > 0) toolMsg.put("tool_call_id", id);
                    msgs.add(toolMsg);
                }
            }
            reply = reply.replaceAll("(?s)<think>.*?</think>", "").trim(); // qwen-style reasoning blocks
            sse.event("done", Core.map("reply", reply, "suggestions", suggestions, "toolRuns", toolRuns));
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
            try { sse.event("error", Core.map("error", Core.redact(msg))); } catch (IOException ignore) {}
        }
    }

    /** Words or forms that can write even after a SELECT/WITH/EXPLAIN/PRAGMA first word. */
    private static final java.util.regex.Pattern WRITES = java.util.regex.Pattern.compile(
            "\\b(insert|update|delete|merge|upsert|truncate|drop|alter|create|grant|revoke|call|exec|execute|copy|load|lock|into|analyze|vacuum|attach|detach)\\b"
                    + "|#|=", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Runs the model's query inside a read-only transaction that is always rolled
     * back, so a statement that slips past isReadOnly() still cannot change data.
     * The connection is the AI request's own (Core.sideConnection), never the user's.
     */
    static List<Object> runReadOnly(Connection c, String sql) throws java.sql.SQLException {
        boolean autoCommit = c.getAutoCommit();
        boolean readOnly = c.isReadOnly();
        try {
            c.setAutoCommit(false);
            try { c.setReadOnly(true); } catch (java.sql.SQLException ignore) {} // e.g. SQLite after open
            return Db.execute(c, sql, Config.maxRows(), true, Config.aiQueryTimeout());
        } finally {
            try { c.rollback(); } catch (java.sql.SQLException ignore) {}
            try { c.setReadOnly(readOnly); } catch (java.sql.SQLException ignore) {}
            try { c.setAutoCommit(autoCommit); } catch (java.sql.SQLException ignore) {}
        }
    }

    static boolean isReadOnly(String sql) { return isReadOnly(sql, Db.GENERIC); }

    static boolean isReadOnly(String sql, int dialect) {
        for (String one : Db.split(sql, dialect)) {
            String w = Db.firstWord(one, dialect);
            String rest = Db.stripComments(one, dialect).trim().replaceFirst("(?i)^[a-z]+", "");
            // after the first word: no write keywords, INTO (OUTFILE / SELECT INTO), EXPLAIN ANALYZE,
            // MySQL # comments, or PRAGMA x=y; '=' is only refused for PRAGMA (WHERE needs it).
            java.util.regex.Matcher m = WRITES.matcher(rest);
            while (m.find()) {
                if (!m.group().equals("=") || w.equals("pragma")) return false;
            }
            if (!Arrays.asList("select", "show", "describe", "desc", "explain", "with", "pragma").contains(w))
                return false;
        }
        return true;
    }

    // ---------- OpenAI-compatible HTTP ----------

    /**
     * One streaming /chat/completions call. Forwards content deltas as SSE token
     * events and assembles the full assistant message (content + tool_calls).
     */
    private static Map<String, Object> completeStream(List<Object> messages, String reasoningEffort, Sse sse)
            throws IOException {
        String base = Config.aiUrl();
        String url = base.endsWith("/chat/completions") ? base
                : (base.endsWith("/") ? base + "chat/completions" : base + "/chat/completions");
        Map<String, Object> body = Core.map(
                "model", Config.aiModel(),
                "messages", messages,
                "tools", tools(),
                "stream", Boolean.TRUE);
        if (reasoningEffort != null && reasoningEffort.length() > 0)
            body.put("reasoning_effort", reasoningEffort);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(600000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "text/event-stream");
        if (Config.aiKey().length() > 0) conn.setRequestProperty("Authorization", "Bearer " + Config.aiKey());
        OutputStream os = conn.getOutputStream();
        os.write(Json.write(body).getBytes("UTF-8"));
        os.flush();
        os.close();
        InputStream is;
        try {
            is = conn.getInputStream();
        } catch (IOException e) {
            InputStream err = conn.getErrorStream();
            String detail = err != null ? readAll(err) : e.getMessage();
            throw new IOException("AI request failed: " + detail);
        }

        String contentType = conn.getContentType() != null ? conn.getContentType() : "";
        if (!contentType.contains("text/event-stream")) {
            // endpoint ignored stream:true — fall back to a regular completion response
            Map<String, Object> resp = Json.obj(Json.parse(readAll(is)));
            List<Object> choices = Json.arr(resp.get("choices"));
            if (choices.isEmpty()) throw new IOException("AI returned no choices: " + Json.write(resp));
            Map<String, Object> message = Json.obj(Json.obj(choices.get(0)).get("message"));
            String c = Json.str(message.get("content"), "");
            if (c.length() > 0) sse.event("token", Core.map("t", c));
            return message;
        }

        StringBuilder content = new StringBuilder();
        List<Map<String, Object>> toolCalls = new ArrayList<Map<String, Object>>();
        java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(is, "UTF-8"));
        try {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String payload = line.substring(5).trim();
                if (payload.equals("[DONE]")) break;
                Map<String, Object> chunk;
                try { chunk = Json.obj(Json.parse(payload)); } catch (Exception e) { continue; }
                List<Object> choices = Json.arr(chunk.get("choices"));
                if (choices.isEmpty()) continue;
                Map<String, Object> delta = Json.obj(Json.obj(choices.get(0)).get("delta"));

                String tok = delta.get("content") instanceof String ? (String) delta.get("content") : null;
                if (tok != null && tok.length() > 0) {
                    content.append(tok);
                    sse.event("token", Core.map("t", tok));
                }
                Object think = delta.get("reasoning") != null ? delta.get("reasoning") : delta.get("reasoning_content");
                if (think instanceof String && ((String) think).length() > 0)
                    sse.event("think", Core.map("t", think));

                for (Object tco : Json.arr(delta.get("tool_calls"))) {
                    Map<String, Object> tc = Json.obj(tco);
                    int idx = Json.num(tc.get("index"), 0);
                    while (toolCalls.size() <= idx) {
                        toolCalls.add(Core.map("id", "", "type", "function",
                                "function", Core.map("name", "", "arguments", "")));
                    }
                    Map<String, Object> acc = toolCalls.get(idx);
                    Map<String, Object> accFn = Json.obj(acc.get("function"));
                    String id = Json.str(tc.get("id"), "");
                    if (id.length() > 0) acc.put("id", id);
                    Map<String, Object> fn = Json.obj(tc.get("function"));
                    String name = Json.str(fn.get("name"), "");
                    if (name.length() > 0) accFn.put("name", name);
                    String args = Json.str(fn.get("arguments"), "");
                    if (args.length() > 0) accFn.put("arguments", Json.str(accFn.get("arguments"), "") + args);
                }
            }
        } finally {
            try { br.close(); } catch (IOException ignore) {}
        }
        Map<String, Object> message = Core.map("role", "assistant", "content", content.toString());
        if (!toolCalls.isEmpty()) message.put("tool_calls", new ArrayList<Object>(toolCalls));
        return message;
    }

    private static List<Object> tools() {
        List<Object> required = new ArrayList<Object>();
        required.add("sql");
        List<Object> tools = new ArrayList<Object>();
        tools.add(Core.map("type", "function", "function", Core.map(
                "name", "run_sql",
                "description", "Run SQL on the user's connected database and get the result as CSV. "
                        + "Only read-only statements (SELECT, SHOW, DESCRIBE, EXPLAIN, WITH, PRAGMA) execute; "
                        + "INSERT/UPDATE/DELETE/DDL are not executed and are offered to the user as a suggestion instead.",
                "parameters", Core.map(
                        "type", "object",
                        "properties", Core.map("sql", Core.map(
                                "type", "string",
                                "description", "One or more SQL statements separated by ;")),
                        "required", required))));
        return tools;
    }

    private static String readAll(InputStream is) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            try { is.close(); } catch (IOException ignore) {}
        }
    }

    // ---------- system prompt ----------

    private static String systemPrompt(Core.Sess sess, String databaseId, Connection target,
            String editorSql, String resultCsv) {
        String schema = cachedSchema(sess, databaseId, target);
        StringBuilder b = new StringBuilder();
        b.append("You are the AI assistant built into jWebDBAdmin (Java Web Database Administrator). ")
         .append("You help the user write SQL and analyze query results for the database \"")
         .append(databaseId).append("\".\n");
        try {
            b.append("Database product: ").append(target.getMetaData().getDatabaseProductName())
             .append(' ').append(target.getMetaData().getDatabaseProductVersion())
             .append(" — use this SQL dialect.\n");
        } catch (Exception ignore) {}
        b.append("\nUse the run_sql tool to inspect data with read-only statements ")
         .append("(SELECT, SHOW, DESCRIBE, EXPLAIN); they execute immediately and return CSV. ")
         .append("Statements that modify data or schema are NEVER executed automatically — ")
         .append("put them in a ```sql code block so the user gets a button to load them into the editor.\n")
         .append("Keep answers concise. When you present SQL for the user, always use ```sql blocks.\n");
        b.append("\nDATABASE SCHEMA (tables, columns, primary keys, indexes):\n").append(schema);
        if (editorSql != null && editorSql.trim().length() > 0)
            b.append("\nCURRENT SQL IN THE USER'S EDITOR:\n").append(editorSql.trim()).append('\n');
        if (resultCsv != null && resultCsv.trim().length() > 0)
            b.append("\nCURRENT QUERY RESULT SHOWN TO THE USER (CSV, display-limited):\n").append(resultCsv).append('\n');
        return b.toString();
    }

    @SuppressWarnings("unchecked")
    private static String cachedSchema(Core.Sess sess, String databaseId, Connection target) {
        String key = "aischema:" + databaseId;
        Object cached = sess.attr(key);
        if (cached instanceof Object[]) {
            Object[] pair = (Object[]) cached;
            if (System.currentTimeMillis() - ((Long) pair[0]).longValue() < SCHEMA_CACHE_MS)
                return (String) pair[1];
        }
        String schema = schemaText(target);
        sess.attr(key, new Object[] { Long.valueOf(System.currentTimeMillis()), schema });
        return schema;
    }

    static String schemaText(Connection c) {
        StringBuilder b = new StringBuilder();
        try {
            Map<String, Object> meta = Db.metadata(c);
            DatabaseMetaData dm = c.getMetaData();
            String catalog = null, schema = null;
            try { catalog = c.getCatalog(); } catch (Throwable ignore) {}
            try { schema = c.getSchema(); } catch (Throwable ignore) {}
            int tcount = 0;
            for (Object to : Json.arr(meta.get("tables"))) {
                if (++tcount > 300) { b.append("... more tables omitted ...\n"); break; }
                Map<String, Object> t = Json.obj(to);
                String name = Json.str(t.get("name"), "");
                List<String> pks = new ArrayList<String>();
                try {
                    ResultSet rs = dm.getPrimaryKeys(catalog, schema, name);
                    while (rs.next()) pks.add(rs.getString("COLUMN_NAME"));
                    rs.close();
                } catch (Exception ignore) {}
                b.append(Json.str(t.get("type"), "TABLE")).append(' ').append(name).append(" (");
                boolean first = true;
                for (Object co : Json.arr(t.get("columns"))) {
                    Map<String, Object> col = Json.obj(co);
                    if (!first) b.append(", ");
                    first = false;
                    String cn = Json.str(col.get("name"), "");
                    b.append(cn).append(' ').append(Json.str(col.get("type"), ""));
                    if (pks.contains(cn)) b.append(" PK");
                }
                b.append(")\n");
                try {
                    Map<String, List<String>> idx = new LinkedHashMap<String, List<String>>();
                    Map<String, Boolean> uniq = new LinkedHashMap<String, Boolean>();
                    ResultSet rs = dm.getIndexInfo(catalog, schema, name, false, true);
                    while (rs.next()) {
                        String in = rs.getString("INDEX_NAME");
                        String col = rs.getString("COLUMN_NAME");
                        if (in == null || col == null) continue;
                        if (!idx.containsKey(in)) {
                            idx.put(in, new ArrayList<String>());
                            uniq.put(in, Boolean.valueOf(!rs.getBoolean("NON_UNIQUE")));
                        }
                        idx.get(in).add(col);
                    }
                    rs.close();
                    for (Map.Entry<String, List<String>> e : idx.entrySet()) {
                        b.append("  INDEX ").append(e.getKey()).append(" ON (");
                        for (int i = 0; i < e.getValue().size(); i++) {
                            if (i > 0) b.append(", ");
                            b.append(e.getValue().get(i));
                        }
                        b.append(')');
                        if (Boolean.TRUE.equals(uniq.get(e.getKey()))) b.append(" UNIQUE");
                        b.append('\n');
                    }
                } catch (Exception ignore) {}
                if (b.length() > 400000) { b.append("... schema truncated ...\n"); break; }
            }
        } catch (Exception e) {
            b.append("(schema unavailable: ").append(e.getMessage()).append(")\n");
        }
        return b.toString();
    }
}
