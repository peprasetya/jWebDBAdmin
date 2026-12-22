package id.prasetya.jwebdbadmin;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Configuration (same keys as the old DBAdmin's database.properties).
 * The file is looked up OUTSIDE the deployed artifact so no credentials live
 * in the WAR or the source repository. Lookup order:
 *   1. -Ddbadmin.config=/path/to/file        (JVM system property)
 *   2. $JWEBDBADMIN_CONFIG                   (environment variable)
 *   3. the container's config dir, jwebdbadmin.properties in:
 *        ${catalina.base}/conf/              (Tomcat)
 *        ${jboss.server.config.dir}/         (WildFly / JBoss)
 *        ${com.sun.aas.instanceRoot}/config/ (GlassFish / Payara)
 *        ${jetty.base}/                      (Jetty)
 *   4. ~/.jwebdbadmin.properties             (user home)
 *   5. ./database.properties                 (running on its own)
 *   6. classpath /database.properties        (legacy, e.g. bundled WAR)
 *
 * Keys: driver, jdbcurl, user, password, testsyntax, allowDestructiveQuery,
 *   maxrows, ai.url, ai.key, ai.model,
 *   openid.configurl, openid.clientid, openid.secret, openid.scope, openid.authpoint
 */
public final class Config {

    private Config() {}

    private static Properties props;
    private static Connection adminConn;
    private static boolean driversRegistered = false;

    public static synchronized Properties props() {
        if (props == null) {
            props = new Properties();
            InputStream is = null;
            String source = null;
            try {
                String p = System.getProperty("dbadmin.config");
                if (p == null || p.trim().isEmpty()) p = System.getenv("JWEBDBADMIN_CONFIG");
                if (p != null && !p.trim().isEmpty() && Files.exists(Paths.get(p.trim()))) {
                    is = new FileInputStream(p.trim());
                    source = p.trim();
                }
                if (is == null) {
                    java.nio.file.Path dir = containerConfigDir();
                    if (dir != null && Files.exists(dir.resolve("jwebdbadmin.properties"))) {
                        source = dir.resolve("jwebdbadmin.properties").toString();
                        is = new FileInputStream(source);
                    }
                }
                if (is == null) {
                    java.nio.file.Path home = Paths.get(System.getProperty("user.home", "."), ".jwebdbadmin.properties");
                    if (Files.exists(home)) {
                        source = home.toString();
                        is = new FileInputStream(home.toFile());
                    }
                }
                if (is == null && Files.exists(Paths.get("database.properties"))) {
                    is = new FileInputStream("database.properties");
                    source = "./database.properties";
                }
                if (is == null) {
                    is = Config.class.getResourceAsStream("/database.properties");
                    if (is != null) source = "classpath:/database.properties";
                }
                if (is != null) {
                    props.load(is);
                    System.out.println("jWebDBAdmin configuration: " + source);
                } else {
                    createTemplate();
                }
            } catch (IOException e) {
                System.err.println("Warning: cannot read configuration: " + e.getMessage());
            } finally {
                if (is != null) try { is.close(); } catch (IOException ignore) {}
            }
        }
        return props;
    }

    /** The running servlet container's configuration directory, if recognizable. */
    private static java.nio.file.Path containerConfigDir() {
        String p = System.getProperty("catalina.base");                 // Tomcat
        if (p != null) return Paths.get(p, "conf");
        p = System.getProperty("jboss.server.config.dir");              // WildFly / JBoss
        if (p != null) return Paths.get(p);
        p = System.getProperty("com.sun.aas.instanceRoot");             // GlassFish / Payara
        if (p != null) return Paths.get(p, "config");
        p = System.getProperty("jetty.base");                           // Jetty
        if (p != null) return Paths.get(p);
        return null;
    }

    /** First run without any config: write a commented template for the admin to edit. */
    private static void createTemplate() {
        java.nio.file.Path dir = containerConfigDir();
        java.nio.file.Path target = dir != null
                ? dir.resolve("jwebdbadmin.properties")
                : Paths.get("database.properties");
        try {
            if (Files.exists(target)) return; // never touch an existing file
            String nl = System.lineSeparator();
            String tpl = "# jWebDBAdmin configuration — created automatically on first start." + nl
                    + "# Fill it in and restart the application (config is read once at startup)." + nl
                    + nl
                    + "# --- admin database (USERS / DBLIST / DBURL / DBUSERS / DDRIVER / FAVORITES / HISTORY) ---" + nl
                    + "#driver=com.mysql.jdbc.Driver" + nl
                    + "jdbcurl=jdbc:mysql://127.0.0.1:3306/jwebdbadmin" + nl
                    + "user=jwebdbadmin" + nl
                    + "password=change-me" + nl
                    + "testsyntax=select 1" + nl
                    + nl
                    + "# JDBC URL prefixes users may connect to, comma-separated (unset = any except" + nl
                    + "# file-based sqlite/h2/hsqldb/derby, which can read files on this server)" + nl
                    + "#jdbc.allow=jdbc:mysql:,jdbc:mariadb:,jdbc:postgresql:" + nl
                    + nl
                    + "# key for encrypting saved database passwords (unset = derived from openid.secret);" + nl
                    + "# changing it makes saved passwords unreadable, so users enter them again" + nl
                    + "#passwordkey=" + nl
                    + nl
                    + "# --- behavior ---" + nl
                    + "allowDestructiveQuery=false" + nl
                    + "# display limit for the web grid; the CSV download always exports ALL rows" + nl
                    + "maxrows=1000" + nl
                    + nl
                    + "# --- OpenID login (REQUIRED) ---" + nl
                    + "openid.clientid=your-client-id.apps.googleusercontent.com" + nl
                    + "openid.secret=your-client-secret" + nl
                    + "#openid.authpoint=https://your.host/DBAdmin/auth" + nl
                    + nl
                    + "# --- AI assistant (any OpenAI-compatible endpoint; unset = disabled) ---" + nl
                    + "#ai.url=http://127.0.0.1:11434/v1" + nl
                    + "#ai.key=ollama" + nl
                    + "#ai.model=qwen3.5:9b" + nl;
            Files.write(target, tpl.getBytes("UTF-8"));
            System.err.println("jWebDBAdmin: no configuration found — created a template at "
                    + target.toAbsolutePath() + " — edit it and restart.");
        } catch (Exception e) {
            System.err.println("Warning: no configuration found and could not create a template at "
                    + target.toAbsolutePath() + " (" + e.getMessage() + ") — set -Ddbadmin.config, "
                    + "$JWEBDBADMIN_CONFIG, or ${catalina.base}/conf/jwebdbadmin.properties");
        }
    }

    static String get(String key, String dflt) {
        String v = props().getProperty(key);
        return v == null || v.trim().isEmpty() ? dflt : v.trim();
    }

    /**
     * Shared connection to the admin database (USERS/DBLIST/FAVORITES/HISTORY/...).
     * Every Store method is synchronized on Store.class, and so is this, so the health
     * check never closes the connection while another request is using it.
     */
    static Connection admin() throws SQLException {
        synchronized (Store.class) {
            return adminLocked();
        }
    }

    private static Connection adminLocked() throws SQLException {
        if (adminConn != null) {
            try {
                String test = get("testsyntax", null);
                if (test == null) {
                    if (adminConn.isValid(5)) return adminConn;
                    throw new SQLException("admin connection is no longer valid");
                }
                java.sql.Statement st = adminConn.createStatement();
                try { st.executeQuery(test).close(); } finally { st.close(); }
                return adminConn;
            } catch (SQLException e) {
                try { adminConn.close(); } catch (Exception ignore) {}
                adminConn = null;
            }
        }
        String driver = get("driver", null);
        if (driver != null) {
            try {
                DriverManager.registerDriver((java.sql.Driver) Class.forName(driver).newInstance());
            } catch (Exception e) {
                System.err.println("Warning: cannot load driver " + driver + ": " + e);
            }
        }
        String url = get("jdbcurl", null);
        if (url == null) throw new SQLException("jdbcurl is not set in database.properties");
        String user = get("user", null);
        adminConn = user == null ? DriverManager.getConnection(url)
                : DriverManager.getConnection(url, user, get("password", ""));
        if (!driversRegistered) {
            driversRegistered = true;
            try { Store.registerDrivers(adminConn); } catch (Exception e) {
                System.err.println("Warning: DDRIVER registration: " + e.getMessage());
            }
            try { Store.ensureAdmin(adminConn); } catch (Exception e) {
                System.err.println("Warning: USERS.ISADMIN setup: " + e.getMessage());
            }
        }
        return adminConn;
    }

    /** Old semantics: destructive queries forbidden unless allowDestructiveQuery=true (config only). */
    static boolean isForbidDestructive() {
        return !"true".equals(get("allowDestructiveQuery", "false"));
    }

    /** Display limit for the web grid; CSV download always exports every row. */
    static int maxRows() {
        try { return Integer.parseInt(get("maxrows", "1000")); } catch (NumberFormatException e) { return 1000; }
    }

    /** Seconds before a query, export or row edit is cancelled; 0 (the default) means no limit. */
    static int queryTimeout() { return seconds("querytimeout", 0); }

    /** Seconds before a query the AI runs by itself is cancelled; default 30, 0 means no limit. */
    static int aiQueryTimeout() { return seconds("ai.querytimeout", 30); }

    private static int seconds(String key, int dflt) {
        try { return Math.max(0, Integer.parseInt(get(key, String.valueOf(dflt)).trim())); }
        catch (NumberFormatException e) { return dflt; }
    }

    // AI assistant (OpenAI-compatible endpoint, e.g. Ollama). Absent url or model = feature off.
    static String aiUrl()   { return get("ai.url", null); }
    static String aiKey()   { return get("ai.key", ""); }
    static String aiModel() { return get("ai.model", null); }

    // OpenID provider config. Client id/secret have NO built-in defaults — they are
    // deployment credentials and belong in the external properties file only.
    static String oidcConfigUrl() { return get("openid.configurl", "https://accounts.google.com/.well-known/openid-configuration"); }
    static String oidcClientId() { return get("openid.clientid", null); }
    static String oidcSecret()   { return get("openid.secret", null); }
    static String oidcScope()    { return get("openid.scope", "email profile"); }
    /** Registered OAuth redirect URI; set it when running behind a reverse proxy. */
    static String oidcAuthPoint() { return get("openid.authpoint", null); }
}
