package id.prasetya.jwebdbadmin;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * All request handling, independent of the HTTP container. Adapters:
 * server.HttpServer (running on its own) and AppServlet (Tomcat deploy).
 */
public final class Core {

    private Core() {}

    /** Container-neutral session (HttpSession in Tomcat, server.SessionStore on its own). */
    public interface Sess {
        Object attr(String key);
        void attr(String key, Object value);
        void invalidate();
    }

    /** Streams a large response body (CSV export) instead of buffering it. */
    public interface BodyWriter {
        void write(java.io.OutputStream os) throws java.io.IOException;
    }

    public static final class Resp {
        public int status = 200;
        public String type = "application/json; charset=utf-8";
        public String body = "";
        public String redirect = null;
        public Map<String, String> headers = new LinkedHashMap<String, String>();
        public BodyWriter writer = null;

        static Resp json(Object o) { Resp r = new Resp(); r.body = Json.write(o); return r; }
        static Resp error(int status, String msg) {
            Resp r = json(map("error", msg));
            r.status = status;
            return r;
        }
        static Resp html(String s) { Resp r = new Resp(); r.type = "text/html; charset=utf-8"; r.body = s; return r; }
        static Resp redirect(String url) { Resp r = new Resp(); r.redirect = url; return r; }
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    public static final String USERKEY = "username";
    private static final String STATEKEY = "loginstate";
    private static OpenId google;

    /**
     * @param path    context-relative path, e.g. "/api/state" or "/auth"
     * @param baseUrl scheme://host[:port] + context path, no trailing slash
     */
    public static Resp handle(String method, String path, Map<String, String> query, String body,
            Sess sess, String baseUrl, String contentType) {
        try {
            if (path.equals("/auth")) return auth(query, sess, baseUrl);
            if (!path.startsWith("/api/")) return Resp.error(404, "Not found");
            // CSRF: changes only by POST with an application/json body. Browsers send that
            // cross-site only after a CORS preflight, which this app never answers.
            if ("POST".equals(method)) {
                if (contentType == null || !contentType.toLowerCase().startsWith("application/json"))
                    return Resp.error(415, "Content-Type must be application/json");
            } else if (!READ_PATHS.contains(path)) {
                return Resp.error(405, "Use POST");
            }

            String user = (String) sess.attr(USERKEY);
            if (user != null && user.length() > 0 && !Store.usernameExists(Config.admin(), user)) {
                sess.invalidate(); // removed by an administrator: log out now, not when the session expires
                user = null;
            }
            if (path.equals("/api/state")) return state(user, sess);
            if (user == null || user.length() == 0) return Resp.error(401, "Not logged in");

            Map<String, Object> b = body != null && body.trim().length() > 0
                    ? Json.obj(Json.parse(body)) : new LinkedHashMap<String, Object>();

            if (path.equals("/api/logout")) { sess.invalidate(); return Resp.json(map("ok", Boolean.TRUE)); }

            if (path.equals("/api/db/save")) return dbSave(user, b);
            if (path.equals("/api/db/delete")) return dbDelete(user, b);
            if (path.equals("/api/db/connect")) return dbConnect(user, sess, b);
            if (path.equals("/api/db/disconnect")) return dbDisconnect(sess, b);
            if (path.equals("/api/db/deleteUrl")) return dbDeleteUrl(user, b);
            if (path.equals("/api/db/deleteLogin")) return dbDeleteLogin(user, b);

            if (path.equals("/api/metadata")) return metadata(sess, query.get("db"));
            if (path.equals("/api/query")) return query(user, sess, b);
            if (path.equals("/api/csv")) return csv(user, sess, b, false);
            if (path.equals("/api/xlsx")) return csv(user, sess, b, true);
            if (path.equals("/api/row/update")) return rowUpdate(sess, b);
            if (path.equals("/api/ai/chat")) return aiChat(sess, b);

            if (path.equals("/api/favorites")) return Resp.json(map("favorites",
                    Store.favorites(Config.admin(), user, req(query.get("db"), "db"))));
            if (path.equals("/api/favorite/save")) return favSave(user, b);
            if (path.equals("/api/favorite/delete")) return favDelete(user, b);

            if (path.equals("/api/history")) return Resp.json(map("history",
                    Store.history(Config.admin(), user, req(query.get("db"), "db"))));

            if ((path.startsWith("/api/user") || path.startsWith("/api/driver")) && !Store.isAdmin(Config.admin(), user))
                return Resp.error(403, "Only administrators can manage users and drivers");

            if (path.equals("/api/users")) return Resp.json(map("users", Store.users(Config.admin())));
            if (path.equals("/api/user/save")) return userSave(b);
            if (path.equals("/api/user/delete")) return userDelete(b);
            if (path.equals("/api/user/admin")) {
                Store.setAdmin(Config.admin(), req(Json.str(b.get("google"), ""), "google"), Json.bool(b.get("admin"), false));
                return Resp.json(map("ok", Boolean.TRUE));
            }

            if (path.equals("/api/drivers")) return Resp.json(map("drivers", Store.drivers(Config.admin())));
            if (path.equals("/api/driver/save")) return driverSave(b);
            if (path.equals("/api/driver/delete")) return driverDelete(b);

            return Resp.error(404, "Not found: " + path);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
            return Resp.error(400, redact(msg));
        }
    }

    private static final java.util.regex.Pattern SECRET_PARAM = java.util.regex.Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|token|apikey|api_key|accesskey|access_key)(\\s*[=:]\\s*)(?!(?:YES|NO)\\b)[^;&\\s,)'\"]+");
    private static final java.util.regex.Pattern URL_LOGIN = java.util.regex.Pattern.compile(
            "(://[^/:@\\s]+:)[^@/\\s]+@");

    /** Drivers put the JDBC URL into some errors; hide any password in it before it goes out. */
    static String redact(String msg) {
        if (msg == null) return null;
        String m = SECRET_PARAM.matcher(msg).replaceAll("$1$2***");
        return URL_LOGIN.matcher(m).replaceAll("$1***@");
    }

    private static final java.util.Set<String> READ_PATHS = new java.util.HashSet<String>(java.util.Arrays.asList(
            "/api/state", "/api/metadata", "/api/favorites", "/api/history", "/api/users", "/api/drivers"));

    private static String req(String v, String name) {
        if (v == null || v.trim().length() == 0) throw new IllegalArgumentException("Missing " + name);
        return v;
    }

    // ---------- state ----------

    private static Resp state(String user, Sess sess) throws SQLException {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (user == null || user.length() == 0) {
            out.put("auth", Boolean.FALSE);
            return Resp.json(out);
        }
        out.put("auth", Boolean.TRUE);
        out.put("user", user);
        out.put("admin", Boolean.valueOf(Store.isAdmin(Config.admin(), user)));
        String setup = Store.adminSetupProblem(Config.admin());
        if (setup != null) out.put("setupProblem", setup);
        out.put("forbidDestructive", Boolean.valueOf(Config.isForbidDestructive()));
        out.put("ai", map("enabled", Boolean.valueOf(Ai.enabled()),
                "model", Ai.enabled() ? Config.aiModel() : ""));
        Connection admin = Config.admin();
        List<Object> dbs = new ArrayList<Object>();
        for (Object o : Store.databases(admin)) {
            Map<String, Object> d = Json.obj(o);
            boolean mine = user.equals(Json.str(d.get("creator"), ""));
            boolean shared = Json.bool(d.get("shared"), false);
            boolean enabled = Json.bool(d.get("enabled"), false);
            if (!mine && !(shared && enabled)) continue; // same visibility rule as the old app
            String id = Json.str(d.get("id"), "");
            d.put("mine", Boolean.valueOf(mine));
            d.put("connected", Boolean.valueOf(sess.attr("conn:" + id) != null));
            d.put("urls", Store.urls(admin, id));
            d.put("logins", Store.logins(admin, user, id));
            dbs.add(d);
        }
        out.put("databases", dbs);
        return Resp.json(out);
    }

    // ---------- databases ----------

    private static Resp dbSave(String user, Map<String, Object> b) throws SQLException {
        String id = req(Json.str(b.get("id"), ""), "id").trim();
        String description = Json.str(b.get("description"), "");
        boolean shared = Json.bool(b.get("shared"), false);
        Connection admin = Config.admin();
        String creator = Store.databaseCreator(admin, id);
        if (creator == null) {
            try {
                Store.addDatabase(admin, id, description, user, shared);
            } catch (SQLException e) {
                throw new SQLException("Same database ID already defined");
            }
        } else {
            if (!creator.equals(user)) throw new SQLException("Database " + id + " is not created by you");
            Store.updateDatabase(admin, id, description, Json.bool(b.get("enabled"), true), shared);
        }
        return Resp.json(map("ok", Boolean.TRUE, "id", id));
    }

    private static Resp dbDelete(String user, Map<String, Object> b) throws SQLException {
        String id = req(Json.str(b.get("id"), ""), "id");
        Connection admin = Config.admin();
        String creator = Store.databaseCreator(admin, id);
        if (creator == null) throw new SQLException("Unknown database " + id);
        if (!creator.equals(user)) throw new SQLException("Database " + id + " is not created by you");
        Store.deleteDatabase(admin, id);
        return Resp.json(map("ok", Boolean.TRUE));
    }

    private static Resp dbConnect(String user, Sess sess, Map<String, Object> b) throws SQLException {
        String databaseId = req(Json.str(b.get("databaseId"), ""), "databaseId");
        String url = Json.str(b.get("url"), "");
        String newUrl = Json.str(b.get("newUrl"), "").trim();
        String login = Json.str(b.get("login"), "");
        String newLogin = Json.str(b.get("newLogin"), "").trim();
        String newPassword = Json.str(b.get("newPassword"), "");
        Connection admin = Config.admin();

        // Same visibility rule as state(): the creator's own databases, or shared + enabled ones.
        Map<String, Object> d = null;
        for (Object o : Store.databases(admin))
            if (databaseId.equals(Json.obj(o).get("id"))) d = Json.obj(o);
        if (d == null) throw new SQLException("Unknown database " + databaseId);
        boolean mine = user.equals(Json.str(d.get("creator"), ""));
        if (!mine && !(Json.bool(d.get("shared"), false) && Json.bool(d.get("enabled"), false)))
            throw new SQLException("Database " + databaseId + " is not shared with you");

        String useUrl = newUrl.length() > 0 ? newUrl : url;
        if (useUrl.length() == 0) throw new SQLException("No URL selected");
        checkJdbcUrl(useUrl); // before anything is saved
        if (newUrl.length() > 0) {
            // Only the creator adds URLs to the shared list: otherwise anyone could plant a URL
            // pointing at their own server and collect the next user's password.
            if (mine && !Store.urlExists(admin, databaseId, newUrl)) Store.addUrl(admin, databaseId, newUrl, user);
        } else if (useUrl.length() > 0 && !Store.urlExists(admin, databaseId, useUrl)) {
            throw new SQLException("Unknown URL for " + databaseId);
        }

        String useLogin;
        String usePassword;
        if (newLogin.length() > 0) {
            useLogin = newLogin;
            usePassword = newPassword;
            Store.saveLogin(admin, user, databaseId, newLogin, newPassword);
        } else {
            useLogin = login;
            String stored = useLogin.length() == 0 ? "" : Store.loginPassword(admin, user, databaseId, useLogin);
            usePassword = stored == null ? "" : stored;
        }

        Connection old = (Connection) sess.attr("conn:" + databaseId);
        if (old != null) try { old.close(); } catch (Exception ignore) {}
        Connection target = DriverManager.getConnection(useUrl, useLogin, usePassword);
        sess.attr("conn:" + databaseId, target);
        // Kept to reconnect; the password encrypted, since Tomcat may write sessions to disk.
        sess.attr("conninfo:" + databaseId, new String[] { useUrl, useLogin, Secret.encrypt(usePassword) });
        sess.attr("hist:" + databaseId, null);

        String product = "";
        try { product = target.getMetaData().getDatabaseProductName() + " "
                + target.getMetaData().getDatabaseProductVersion(); } catch (Exception ignore) {}
        return Resp.json(map("ok", Boolean.TRUE, "product", product,
                "message", useLogin + "@" + databaseId + " connected"));
    }

    private static final String[] FILE_DRIVERS = { "jdbc:sqlite:", "jdbc:h2:", "jdbc:hsqldb:", "jdbc:derby:" };
    /** Driver options that load classes, deserialize, read local files or write logs on this server. */
    private static final String[] BAD_OPTIONS = { "socketfactory", "sslfactory", "sslhostnameverifier",
            "sslpasswordcallback", "authenticationpluginclassname", "autodeserialize", "queryinterceptors",
            "statementinterceptors", "exceptioninterceptors", "connectionlifecycleinterceptors",
            "allowloadlocalinfile", "allowurlinlocalinfile", "loggerfile", "propertiestransform",
            "clientinfoprovider", "loadbalanceexceptionchecker", "loadbalancestrategy", "profilereventhandler",
            "logger=", "connectionpropertiesfile", "jaasapplicationname", "kerberosserverfile" };

    /**
     * Users type JDBC URLs, and the server opens them. Refuse the admin database,
     * file-based drivers (unless jdbc.allow lists them) and dangerous driver options.
     * jdbc.allow (comma-separated URL prefixes) limits URLs to those prefixes.
     */
    static void checkJdbcUrl(String url) throws SQLException {
        String lower = url.trim().toLowerCase();
        String adminUrl = Config.get("jdbcurl", null);
        if (adminUrl != null && urlBase(lower).equals(urlBase(adminUrl.toLowerCase())))
            throw new SQLException("The admin database can't be opened here");
        String allow = Config.get("jdbc.allow", null);
        if (allow != null) {
            boolean ok = false;
            for (String p : allow.split(",")) if (p.trim().length() > 0 && lower.startsWith(p.trim().toLowerCase())) ok = true;
            if (!ok) throw new SQLException("This JDBC URL is not allowed (see jdbc.allow in the configuration)");
        } else {
            for (String p : FILE_DRIVERS)
                if (lower.startsWith(p))
                    throw new SQLException(p + " URLs open files on the server; list the prefix in jdbc.allow to permit them");
        }
        String decoded = percentDecode(lower).replaceAll("\\s+", "");
        for (String bad : BAD_OPTIONS)
            if (lower.contains(bad) || decoded.contains(bad))
                throw new SQLException("JDBC URL option not allowed: " + bad.replace("=", ""));
    }

    /** The URL without its options (after ? or ;) and trailing slashes: same server and database. */
    static String urlBase(String url) {
        String u = url.trim();
        int cut = u.length();
        for (char ch : new char[] { '?', ';' }) {
            int i = u.indexOf(ch);
            if (i >= 0 && i < cut) cut = i;
        }
        u = u.substring(0, cut);
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    /** %xx decoding only (no '+' to space), so encoded option names can't slip past the list. */
    static String percentDecode(String s) {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '%' && i + 2 < s.length()) {
                try {
                    b.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                    continue;
                } catch (NumberFormatException ignore) {}
            }
            byte[] bytes = String.valueOf(ch).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            b.write(bytes, 0, bytes.length);
        }
        return new String(b.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).toLowerCase();
    }

    private static Resp dbDisconnect(Sess sess, Map<String, Object> b) {
        String databaseId = req(Json.str(b.get("databaseId"), ""), "databaseId");
        Connection c = (Connection) sess.attr("conn:" + databaseId);
        if (c != null) try { c.close(); } catch (Exception ignore) {}
        sess.attr("conn:" + databaseId, null);
        sess.attr("conninfo:" + databaseId, null);
        return Resp.json(map("ok", Boolean.TRUE));
    }

    private static Resp dbDeleteUrl(String user, Map<String, Object> b) throws SQLException {
        String databaseId = req(Json.str(b.get("databaseId"), ""), "databaseId");
        String url = req(Json.str(b.get("url"), ""), "url");
        Connection admin = Config.admin();
        for (Object o : Store.urls(admin, databaseId)) {
            Map<String, Object> u = Json.obj(o);
            if (url.equals(u.get("url")) && !user.equals(u.get("creator")))
                throw new SQLException("The URL is not created by you");
        }
        Store.deleteUrl(admin, databaseId, url);
        return Resp.json(map("ok", Boolean.TRUE));
    }

    private static Resp dbDeleteLogin(String user, Map<String, Object> b) throws SQLException {
        String databaseId = req(Json.str(b.get("databaseId"), ""), "databaseId");
        String login = req(Json.str(b.get("login"), ""), "login");
        Store.deleteLogin(Config.admin(), user, databaseId, login);
        return Resp.json(map("ok", Boolean.TRUE));
    }

    // ---------- target-database operations ----------

    /** Opens a connection from a session's conninfo (url, login, encrypted password). */
    private static Connection open(String[] info) throws SQLException {
        String pw = Secret.decrypt(info[2]);
        return DriverManager.getConnection(info[0], info[1], pw == null ? "" : pw);
    }

    /**
     * One request at a time on a session's connection to a database: a JDBC connection
     * can't run two statements at once (MySQL refuses while a result streams), and a
     * reconnect must not close it under another request.
     */
    private static Object lock(Sess sess, String databaseId) {
        synchronized (Core.class) {
            Object l = sess.attr("lock:" + databaseId);
            if (l == null) {
                l = new Object();
                sess.attr("lock:" + databaseId, l);
            }
            return l;
        }
    }

    /** Call while holding lock(sess, databaseId). */
    private static Connection target(Sess sess, String databaseId) throws SQLException {
        req(databaseId, "database");
        Connection c = (Connection) sess.attr("conn:" + databaseId);
        if (c == null) throw new SQLException("Not connected to " + databaseId);
        boolean ok = false;
        try { ok = !c.isClosed() && c.isValid(3); } catch (Exception ignore) {}
        if (!ok) {
            String[] info = (String[]) sess.attr("conninfo:" + databaseId);
            if (info == null) throw new SQLException("Not connected to " + databaseId);
            try { c.close(); } catch (Exception ignore) {}
            c = open(info);
            sess.attr("conn:" + databaseId, c);
        }
        return c;
    }

    private static Resp metadata(Sess sess, String databaseId) throws SQLException {
        req(databaseId, "database");
        synchronized (lock(sess, databaseId)) {
            return Resp.json(Db.metadata(target(sess, databaseId)));
        }
    }

    private static Resp query(String user, Sess sess, Map<String, Object> b) throws SQLException {
        String databaseId = req(Json.str(b.get("databaseId"), ""), "databaseId");
        String sql = req(Json.str(b.get("sql"), ""), "sql");
        List<Object> results;
        synchronized (lock(sess, databaseId)) {
            results = Db.execute(target(sess, databaseId), sql, Config.maxRows(), Config.isForbidDestructive());
        }
        try {
            logHistory(user, sess, databaseId, sql.trim());
        } catch (Exception e) {
            System.err.println("Warning: history not saved: " + e.getMessage());
        }
        return Resp.json(map("results", results));
    }

    /** Old SqlBean semantics: new HISTORY row unless it repeats the connection's last command. */
    private static void logHistory(String user, Sess sess, String databaseId, String sql) throws SQLException {
        Object[] last = (Object[]) sess.attr("hist:" + databaseId);
        Connection admin = Config.admin();
        if (last != null && sql.equals(last[1])) {
            Store.reexecuteHistory(admin, ((Long) last[0]).longValue(), databaseId, user);
        } else {
            long execTime = Store.addHistory(admin, databaseId, user, sql);
            sess.attr("hist:" + databaseId, new Object[] { Long.valueOf(execTime), sql });
        }
    }

    /** Full CSV export: display is capped at maxrows, but this streams every row. */
    private static Resp csv(String user, Sess sess, Map<String, Object> b, final boolean xlsx) throws SQLException {
        String databaseId = req(Json.str(b.get("databaseId"), ""), "databaseId");
        String sql = req(Json.str(b.get("sql"), ""), "sql");
        // Its own connection: an export can stream for minutes, and the user's grid keeps working meanwhile.
        final Connection c = sideConnection(sess, databaseId);
        final String one;
        try {
            int d = Db.dialect(c);
            List<String> stmts = Db.split(sql, d);
            if (stmts.size() != 1) throw new SQLException("CSV download runs a single statement");
            one = stmts.get(0);
            String problem = Config.isForbidDestructive() ? Db.destructiveProblem(one, d) : null;
            if (problem != null) throw new SQLException(problem);
        } catch (SQLException e) {
            try { c.close(); } catch (Exception ignore) {}
            throw e;
        }
        try {
            logHistory(user, sess, databaseId, sql.trim());
        } catch (Exception e) {
            System.err.println("Warning: history not saved: " + e.getMessage());
        }
        Resp r = new Resp();
        r.type = xlsx ? "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" : "text/csv; charset=utf-8";
        r.headers.put("Content-Disposition", "attachment; filename=" + databaseId.replaceAll("[^\\w.-]", "_") + (xlsx ? ".xlsx" : ".csv"));
        r.writer = new BodyWriter() {
            public void write(java.io.OutputStream os) throws java.io.IOException {
                try {
                    if (xlsx) Xlsx.write(c, one, os); else Db.writeCsv(c, one, os);
                } finally {
                    try { c.close(); } catch (Exception ignore) {}
                }
            }
        };
        return r;
    }

    /**
     * A separate connection with the user's URL and login, for work that must not share
     * the session's connection: the AI's read-only transactions would otherwise wrap
     * (and roll back) whatever the user runs at the same moment, and a long export
     * would hold up the user's queries. The caller closes it.
     */
    static Connection sideConnection(Sess sess, String databaseId) throws SQLException {
        req(databaseId, "database");
        String[] info = (String[]) sess.attr("conninfo:" + databaseId);
        if (info == null || sess.attr("conn:" + databaseId) == null)
            throw new SQLException("Not connected to " + databaseId);
        return open(info);
    }

    private static Resp aiChat(final Sess sess, Map<String, Object> b) throws Exception {
        final String databaseId = req(Json.str(b.get("databaseId"), ""), "databaseId");
        final Connection target = sideConnection(sess, databaseId);
        final List<Object> messages = Json.arr(b.get("messages"));
        final String editorSql = Json.str(b.get("editorSql"), "");
        final String resultCsv = Json.str(b.get("resultCsv"), "");
        final String reasoning = Json.str(b.get("reasoningEffort"), "none");
        Resp r = new Resp();
        r.type = "text/event-stream; charset=utf-8";
        r.headers.put("X-Accel-Buffering", "no"); // stop reverse proxies from buffering the stream
        r.writer = new BodyWriter() {
            public void write(java.io.OutputStream os) throws java.io.IOException {
                try {
                    Ai.chatStream(sess, databaseId, target, messages, editorSql, resultCsv, reasoning, os);
                } finally {
                    try { target.close(); } catch (Exception ignore) {}
                }
            }
        };
        return r;
    }

    private static Resp rowUpdate(Sess sess, Map<String, Object> b) throws SQLException {
        String databaseId = req(Json.str(b.get("databaseId"), ""), "databaseId");
        synchronized (lock(sess, databaseId)) {
            return Resp.json(Db.updateRow(target(sess, databaseId),
                    Json.str(b.get("table"), ""), Json.obj(b.get("pk")), Json.obj(b.get("set"))));
        }
    }

    // ---------- favorites ----------

    private static Resp favSave(String user, Map<String, Object> b) throws SQLException {
        String databaseId = req(Json.str(b.get("databaseId"), ""), "databaseId");
        String description = req(Json.str(b.get("description"), ""), "description");
        String sql = req(Json.str(b.get("sql"), ""), "sql");
        String id = Json.str(b.get("id"), "").trim();
        Connection admin = Config.admin();
        if (id.length() > 0 && Store.favoriteExists(admin, id, user, databaseId)) {
            Store.updateFavorite(admin, id, databaseId, user, description, sql);
        } else {
            if (id.length() == 0) id = randomId(10);
            Store.addFavorite(admin, id, databaseId, user, description, sql);
        }
        return Resp.json(map("ok", Boolean.TRUE, "id", id));
    }

    private static Resp favDelete(String user, Map<String, Object> b) throws SQLException {
        Store.deleteFavorite(Config.admin(),
                req(Json.str(b.get("id"), ""), "id"),
                req(Json.str(b.get("databaseId"), ""), "databaseId"), user);
        return Resp.json(map("ok", Boolean.TRUE));
    }

    // ---------- users / drivers ----------

    private static Resp userSave(Map<String, Object> b) throws SQLException {
        Store.addUser(Config.admin(),
                req(Json.str(b.get("google"), ""), "google"),
                req(Json.str(b.get("username"), ""), "username"));
        return Resp.json(map("ok", Boolean.TRUE));
    }

    private static Resp userDelete(Map<String, Object> b) throws SQLException {
        Store.deleteUser(Config.admin(), req(Json.str(b.get("google"), ""), "google"));
        return Resp.json(map("ok", Boolean.TRUE));
    }

    private static Resp driverSave(Map<String, Object> b) throws SQLException {
        Store.addDriver(Config.admin(), req(Json.str(b.get("driverClass"), ""), "driverClass"));
        return Resp.json(map("ok", Boolean.TRUE));
    }

    private static Resp driverDelete(Map<String, Object> b) throws SQLException {
        Store.deleteDriver(Config.admin(), req(Json.str(b.get("driverClass"), ""), "driverClass"));
        return Resp.json(map("ok", Boolean.TRUE));
    }

    // ---------- authentication (same flow as the old Authentication servlet) ----------

    private static synchronized OpenId google() throws java.io.IOException {
        if (Config.oidcClientId() == null || Config.oidcSecret() == null)
            throw new java.io.IOException(
                    "OpenID login is not configured — set openid.clientid and openid.secret in the configuration file");
        if (google == null) {
            google = new OpenId(Config.oidcConfigUrl(), Config.oidcClientId(),
                    Config.oidcSecret(), Config.oidcScope());
        }
        return google;
    }

    /** OAuth redirect URI: openid.authpoint from config (needed behind a reverse proxy), else derived. */
    private static String authPoint(String baseUrl) {
        String p = Config.oidcAuthPoint();
        return p != null ? p : baseUrl + "/auth";
    }

    private static Resp auth(Map<String, String> q, Sess sess, String baseUrl) {
        String provider = q.get("provider");
        if (provider != null && provider.equals("G")) {
            try {
                String state = randomId(14);
                sess.attr(STATEKEY, provider + state);
                return Resp.redirect(google().getAuthorizationEndpoint(authPoint(baseUrl), state));
            } catch (Exception e) {
                return Resp.html("<html><body>OpenID initialization failed: " + html(String.valueOf(e.getMessage()))
                        + "</body></html>");
            }
        }

        String message = "";
        String code = q.get("code");
        Object sstateObj = sess.attr(STATEKEY);
        if (code != null && code.length() > 0 && sstateObj != null) {
            String sstate = sstateObj.toString();
            if (sstate.length() > 1 && sstate.substring(1).equals(q.get("state"))) {
                sess.attr(STATEKEY, null);
                try {
                    Map<String, Object> tokens = google().exchangeCode(code, authPoint(baseUrl));
                    String idToken = Json.str(tokens.get("id_token"), null);
                    if (idToken != null) {
                        String[] parts = idToken.split("\\.");
                        if (parts.length == 3) {
                            Map<String, Object> claims = Json.obj(Json.parse(
                                    new String(Base64.getUrlDecoder().decode(parts[1]), "UTF-8")));
                            String email = Json.str(claims.get("email"), "");
                            Object verified = claims.get("email_verified");
                            String username = null;
                            // Only a provider-verified address identifies the account owner.
                            if (Boolean.TRUE.equals(verified) || "true".equals(verified)) {
                                username = Store.userByGoogle(Config.admin(), email);
                                if (username == null) username = Store.claimFirstUser(Config.admin(), email);
                            }
                            if (!(Boolean.TRUE.equals(verified) || "true".equals(verified))) {
                                message = "error:" + email + " is not a verified email address";
                            } else if (username != null) {
                                sess.attr(USERKEY, username);
                                message = "check";
                            } else {
                                message = "error:" + email + " is not registered!";
                            }
                        }
                    }
                } catch (Exception e) {
                    message = "error:" + e.getMessage();
                }
            }
        }
        String target = authPoint(baseUrl);
        int slashIdx = target.indexOf("/", 8);
        if (slashIdx > 0) {
            target = target.substring(0, slashIdx);
        }
        return Resp.html("<html><head><script>window.opener.postMessage(" + jsString(message)
                + ", " + jsString(target) + ");window.close();</script></head><body></body></html>");
    }

    // ---------- misc ----------

    /** A JavaScript string literal that is also safe inside an HTML script element. */
    static String jsString(String s) {
        return Json.write(s).replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
                .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    static String html(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static final String ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RND = new SecureRandom();

    static String randomId(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) sb.append(ALNUM.charAt(RND.nextInt(ALNUM.length())));
        return sb.toString();
    }
}
