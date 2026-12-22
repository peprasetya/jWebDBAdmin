package id.prasetya.jwebdbadmin;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin-database access. Table and column names are identical to the old DBAdmin
 * (USERS, DBLIST, DBURL, DBUSERS, DDRIVER, FAVORITES, HISTORY) so an existing
 * deployment's data keeps working unchanged.
 */
public final class Store {

    private Store() {}

    private static Map<String, Object> row(String[] keys, Object... vals) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < keys.length; i++) m.put(keys[i], vals[i]);
        return m;
    }

    // ---------- USERS (GOOGLE, USERNAME) ----------

    static synchronized List<Object> users(Connection c) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        boolean col = hasAdminColumn(c);
        PreparedStatement ps = c.prepareStatement(col ? "Select GOOGLE,USERNAME,ISADMIN From USERS"
                : "Select GOOGLE,USERNAME From USERS");
        ResultSet rs = ps.executeQuery();
        while (rs.next()) out.add(row(new String[] { "google", "username", "admin" },
                rs.getString(1), rs.getString(2), Boolean.valueOf(col && rs.getInt(3) == 1)));
        rs.close();
        ps.close();
        return out;
    }

    // ---------- admin role (USERS.ISADMIN, added to older databases on first start) ----------

    private static synchronized int count(Connection c, String sql) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        ResultSet rs = ps.executeQuery();
        int n = rs.next() ? rs.getInt(1) : 0;
        rs.close();
        ps.close();
        return n;
    }

    /**
     * Adds USERS.ISADMIN when missing. If users exist but none is admin (a database
     * from the old DBAdmin), the first recorded user becomes admin: the one with the
     * earliest HISTORY entry, else the first USERS row.
     */
    static synchronized void ensureAdmin(Connection c) throws SQLException {
        try {
            count(c, "Select Count(*) From USERS Where ISADMIN=1");
        } catch (SQLException missing) {
            try {
                PreparedStatement ps = c.prepareStatement("Alter Table USERS Add ISADMIN INTEGER NOT NULL DEFAULT 0");
                try { ps.executeUpdate(); } finally { ps.close(); }
            } catch (SQLException e) {
                adminColumn = false;
                throw new SQLException(MISSING_ADMIN_COLUMN + " (" + e.getMessage() + ")", e);
            }
        }
        adminColumn = true;
        try {
            int shared = count(c, "Select Count(*) From (Select USERNAME From USERS Group By USERNAME Having Count(*) > 1) X");
            if (shared > 0) System.err.println("Warning: " + shared + " username(s) in USERS belong to more than one "
                    + "Google account; those accounts share saved logins and admin rights. Give each its own username.");
        } catch (SQLException ignore) {}
        if (count(c, "Select Count(*) From USERS Where ISADMIN=1") > 0) return;
        String first = null;
        PreparedStatement ps = c.prepareStatement(
                "Select H.USERNAME From HISTORY H, USERS U Where U.USERNAME=H.USERNAME Order By H.EXECTIME");
        try {
            ResultSet rs = ps.executeQuery();
            if (rs.next()) first = rs.getString(1);
            rs.close();
        } catch (SQLException ignore) {
        } finally {
            ps.close();
        }
        if (first == null) {
            ps = c.prepareStatement("Select USERNAME From USERS");
            ResultSet rs = ps.executeQuery();
            if (rs.next()) first = rs.getString(1);
            rs.close();
            ps.close();
        }
        if (first == null) return; // fresh install: the first login becomes admin
        setAdminByUsername(c, first, true);
        System.out.println("jWebDBAdmin: no administrator yet, made " + first + " admin");
    }

    private static synchronized void setAdminByUsername(Connection c, String username, boolean admin) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Update USERS Set ISADMIN=? Where USERNAME=?");
        ps.setInt(1, admin ? 1 : 0);
        ps.setString(2, username);
        ps.executeUpdate();
        ps.close();
    }

    static final String MISSING_ADMIN_COLUMN = "The admin database has no USERS.ISADMIN column and this "
            + "database user may not add it. Until someone runs "
            + "ALTER TABLE USERS ADD ISADMIN INTEGER NOT NULL DEFAULT 0, nobody has admin rights";

    private static volatile boolean adminColumn = true; // assumed until ensureAdmin() finds otherwise
    private static long lastAdminSetup = 0;

    /**
     * False while USERS.ISADMIN is missing (an older admin database whose user may not
     * ALTER it). The app keeps working without admin rights, and the migration is
     * tried again at most once a minute, so it starts working once the column exists.
     */
    static synchronized boolean hasAdminColumn(Connection c) {
        if (adminColumn) return true;
        long now = System.currentTimeMillis();
        if (now - lastAdminSetup > 60000L) {
            lastAdminSetup = now;
            try { ensureAdmin(c); } catch (SQLException e) { /* still missing */ }
        }
        return adminColumn;
    }

    /** The setup problem to show admins and users, or null when there is none. */
    static synchronized String adminSetupProblem(Connection c) {
        return hasAdminColumn(c) ? null : MISSING_ADMIN_COLUMN;
    }

    static synchronized boolean isAdmin(Connection c, String username) throws SQLException {
        if (!hasAdminColumn(c)) return false;
        PreparedStatement ps = c.prepareStatement("Select ISADMIN From USERS Where USERNAME=?");
        ps.setString(1, username);
        ResultSet rs = ps.executeQuery();
        boolean out = false;
        while (rs.next()) if (rs.getInt(1) == 1) out = true;
        rs.close();
        ps.close();
        return out;
    }

    static synchronized int adminCount(Connection c) throws SQLException {
        return count(c, "Select Count(*) From USERS Where ISADMIN=1");
    }

    /** Sets the admin flag by Google email; refuses to remove the last administrator. */
    static synchronized void setAdmin(Connection c, String google, boolean admin) throws SQLException {
        if (!hasAdminColumn(c)) throw new SQLException(MISSING_ADMIN_COLUMN);
        if (!admin) {
            PreparedStatement ps = c.prepareStatement("Select ISADMIN From USERS Where GOOGLE=?");
            ps.setString(1, google);
            ResultSet rs = ps.executeQuery();
            boolean was = rs.next() && rs.getInt(1) == 1;
            rs.close();
            ps.close();
            if (was && adminCount(c) <= 1) throw new SQLException("There must be at least one administrator");
        }
        PreparedStatement ps = c.prepareStatement("Update USERS Set ISADMIN=? Where GOOGLE=?");
        ps.setInt(1, admin ? 1 : 0);
        ps.setString(2, google);
        ps.executeUpdate();
        ps.close();
    }

    /**
     * Fresh install: when USERS is empty, the first Google account to log in is
     * registered (username = the part of the email before @) and made admin.
     * Returns the username, or null when users already exist.
     */
    static synchronized String claimFirstUser(Connection c, String google) throws SQLException {
        if (google == null || google.trim().isEmpty()) return null;
        if (count(c, "Select Count(*) From USERS") > 0) return null;
        String username = google.contains("@") ? google.substring(0, google.indexOf('@')) : google;
        if (username.length() > 64) username = username.substring(0, 64);
        PreparedStatement ps = c.prepareStatement(hasAdminColumn(c)
                ? "Insert Into USERS (GOOGLE,USERNAME,ISADMIN) Values (?,?,1)"
                : "Insert Into USERS (GOOGLE,USERNAME) Values (?,?)");
        ps.setString(1, google);
        ps.setString(2, username);
        ps.executeUpdate();
        ps.close();
        return username;
    }

    static synchronized boolean usernameExists(Connection c, String username) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Select Count(*) From USERS Where USERNAME=?");
        ps.setString(1, username);
        ResultSet rs = ps.executeQuery();
        boolean out = rs.next() && rs.getInt(1) > 0;
        rs.close();
        ps.close();
        return out;
    }

    static synchronized String userByGoogle(Connection c, String google) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Select USERNAME From USERS Where GOOGLE=?");
        ps.setString(1, google);
        ResultSet rs = ps.executeQuery();
        String out = rs.next() ? rs.getString(1) : null;
        rs.close();
        ps.close();
        return out;
    }

    /**
     * Saved logins, databases, favorites, history and the admin role all hang on the
     * username, so two accounts must never share one.
     */
    static synchronized void addUser(Connection c, String google, String username) throws SQLException {
        google = google.trim();
        username = username.trim();
        if (userByGoogle(c, google) != null) throw new SQLException(google + " is already registered");
        PreparedStatement q = c.prepareStatement("Select Count(*) From USERS Where LOWER(USERNAME)=LOWER(?)");
        q.setString(1, username);
        ResultSet r = q.executeQuery();
        boolean taken = r.next() && r.getInt(1) > 0;
        r.close();
        q.close();
        if (taken) throw new SQLException("The username " + username + " is already taken");
        PreparedStatement ps = c.prepareStatement("Insert Into USERS (GOOGLE,USERNAME) Values (?,?)");
        ps.setString(1, google);
        ps.setString(2, username);
        ps.executeUpdate();
        ps.close();
    }

    static synchronized void deleteUser(Connection c, String google) throws SQLException {
        setAdmin(c, google, false); // refuses to delete the last administrator
        PreparedStatement ps = c.prepareStatement("Delete From USERS Where GOOGLE=?");
        ps.setString(1, google);
        ps.executeUpdate();
        ps.close();
    }

    // ---------- DBLIST (ID, DESCRIPTION, MODIFIED, CREATOR, FLAG) ----------
    // FLAG bits: 1 = usable, 2 = enabled, 4 = shared. delete() sets FLAG=0.

    static synchronized List<Object> databases(Connection c) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement("Select ID,DESCRIPTION,CREATOR,FLAG From DBLIST Where FLAG>0");
        ResultSet rs = ps.executeQuery();
        while (rs.next()) {
            int flag = rs.getInt(4);
            Map<String, Object> m = row(new String[] { "id", "description", "creator" },
                    rs.getString(1), rs.getString(2), rs.getString(3));
            m.put("enabled", Boolean.valueOf((flag & 2) == 2));
            m.put("shared", Boolean.valueOf((flag & 4) == 4));
            out.add(m);
        }
        rs.close();
        ps.close();
        return out;
    }

    static synchronized void addDatabase(Connection c, String id, String description, String creator, boolean shared)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement("Insert Into DBLIST (ID,DESCRIPTION,CREATOR,FLAG) Values (?,?,?,?)");
        ps.setString(1, id);
        ps.setString(2, description);
        ps.setString(3, creator);
        ps.setInt(4, 3 + (shared ? 4 : 0));
        ps.executeUpdate();
        ps.close();
    }

    static synchronized void updateDatabase(Connection c, String id, String description, boolean enabled, boolean shared)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement("Update DBLIST Set DESCRIPTION=?,FLAG=? Where ID=?");
        ps.setString(1, description);
        ps.setInt(2, 1 + (enabled ? 2 : 0) + (shared ? 4 : 0));
        ps.setString(3, id);
        ps.executeUpdate();
        ps.close();
    }

    static synchronized void deleteDatabase(Connection c, String id) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Update DBLIST Set FLAG=? Where ID=?");
        ps.setInt(1, 0);
        ps.setString(2, id);
        ps.executeUpdate();
        ps.close();
    }

    static synchronized String databaseCreator(Connection c, String id) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Select CREATOR From DBLIST Where FLAG>0 And ID=?");
        ps.setString(1, id);
        ResultSet rs = ps.executeQuery();
        String out = rs.next() ? rs.getString(1) : null;
        rs.close();
        ps.close();
        return out;
    }

    // ---------- DBURL (DATABASEID, URL, CREATOR) ----------

    static synchronized List<Object> urls(Connection c, String databaseId) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement("Select DATABASEID,URL,CREATOR From DBURL Where DATABASEID=?");
        ps.setString(1, databaseId);
        ResultSet rs = ps.executeQuery();
        while (rs.next()) out.add(row(new String[] { "url", "creator" }, rs.getString(2), rs.getString(3)));
        rs.close();
        ps.close();
        return out;
    }

    static synchronized boolean urlExists(Connection c, String databaseId, String url) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Select URL From DBURL Where DATABASEID=? And URL=?");
        ps.setString(1, databaseId);
        ps.setString(2, url);
        ResultSet rs = ps.executeQuery();
        boolean out = rs.next();
        rs.close();
        ps.close();
        return out;
    }

    static synchronized void addUrl(Connection c, String databaseId, String url, String creator) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Insert Into DBURL (DATABASEID,URL,CREATOR) Values (?,?,?)");
        ps.setString(1, databaseId);
        ps.setString(2, url);
        ps.setString(3, creator);
        ps.executeUpdate();
        ps.close();
    }

    static synchronized void deleteUrl(Connection c, String databaseId, String url) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Delete From DBURL Where DATABASEID=? And URL=?");
        ps.setString(1, databaseId);
        ps.setString(2, url);
        ps.executeUpdate();
        ps.close();
    }

    // ---------- DBUSERS (USERNAME, DATABASEID, LOGIN, PASSWORD) ----------

    static synchronized List<Object> logins(Connection c, String username, String databaseId) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement(
                "Select LOGIN From DBUSERS Where USERNAME=? And DATABASEID=?");
        ps.setString(1, username);
        ps.setString(2, databaseId);
        ResultSet rs = ps.executeQuery();
        while (rs.next()) out.add(rs.getString(1));
        rs.close();
        ps.close();
        return out;
    }

    static synchronized String loginPassword(Connection c, String username, String databaseId, String login) throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Select PASSWORD From DBUSERS Where USERNAME=? And DATABASEID=? And LOGIN=?");
        ps.setString(1, username);
        ps.setString(2, databaseId);
        ps.setString(3, login);
        ResultSet rs = ps.executeQuery();
        String stored = rs.next() ? rs.getString(1) : null;
        rs.close();
        ps.close();
        String out = Secret.decrypt(stored);
        if (stored != null && out != null && !Secret.isEncrypted(stored)) {
            String enc = Secret.encrypt(out); // upgrade an old plaintext row in place
            if (Secret.isEncrypted(enc)) {
                PreparedStatement up = c.prepareStatement(
                        "Update DBUSERS Set PASSWORD=? Where USERNAME=? And DATABASEID=? And LOGIN=?");
                up.setString(1, enc);
                up.setString(2, username);
                up.setString(3, databaseId);
                up.setString(4, login);
                up.executeUpdate();
                up.close();
            }
        }
        return out;
    }

    static synchronized boolean loginExists(Connection c, String username, String databaseId, String login) throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Select LOGIN From DBUSERS Where USERNAME=? And DATABASEID=? And LOGIN=?");
        ps.setString(1, username);
        ps.setString(2, databaseId);
        ps.setString(3, login);
        ResultSet rs = ps.executeQuery();
        boolean out = rs.next();
        rs.close();
        ps.close();
        return out;
    }

    static synchronized void saveLogin(Connection c, String username, String databaseId, String login, String password)
            throws SQLException {
        if (!loginExists(c, username, databaseId, login)) {
            PreparedStatement ps = c.prepareStatement(
                    "Insert Into DBUSERS (USERNAME,DATABASEID,LOGIN,PASSWORD) Values (?,?,?,?)");
            ps.setString(1, username);
            ps.setString(2, databaseId);
            ps.setString(3, login);
            ps.setString(4, Secret.encrypt(password));
            ps.executeUpdate();
            ps.close();
        } else {
            PreparedStatement ps = c.prepareStatement(
                    "Update DBUSERS Set PASSWORD=? Where USERNAME=? And DATABASEID=? And LOGIN=?");
            ps.setString(1, Secret.encrypt(password));
            ps.setString(2, username);
            ps.setString(3, databaseId);
            ps.setString(4, login);
            ps.executeUpdate();
            ps.close();
        }
    }

    static synchronized void deleteLogin(Connection c, String username, String databaseId, String login) throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Delete From DBUSERS Where USERNAME=? And DATABASEID=? And LOGIN=?");
        ps.setString(1, username);
        ps.setString(2, databaseId);
        ps.setString(3, login);
        ps.executeUpdate();
        ps.close();
    }

    // ---------- DDRIVER (DRIVERCLASS) ----------

    static synchronized List<Object> drivers(Connection c) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement("Select DRIVERCLASS From DDRIVER");
        ResultSet rs = ps.executeQuery();
        while (rs.next()) {
            String cls = rs.getString(1);
            Map<String, Object> m = row(new String[] { "driverClass" }, cls);
            m.put("enabled", Boolean.valueOf(registerDriver(cls)));
            out.add(m);
        }
        rs.close();
        ps.close();
        return out;
    }

    static synchronized void addDriver(Connection c, String driverClass) throws SQLException {
        driverClass = driverClass.trim();
        if (driverClassOf(driverClass) == null)
            throw new SQLException(driverClass + " is not a JDBC driver class on this server");
        PreparedStatement ps = c.prepareStatement("Insert Into DDRIVER (DRIVERCLASS) Values (?)");
        ps.setString(1, driverClass);
        ps.executeUpdate();
        ps.close();
        registerDriver(driverClass);
    }

    static synchronized void deleteDriver(Connection c, String driverClass) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Delete From DDRIVER Where DRIVERCLASS=?");
        ps.setString(1, driverClass);
        ps.executeUpdate();
        ps.close();
    }

    static synchronized void registerDrivers(Connection c) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Select DRIVERCLASS From DDRIVER");
        ResultSet rs = ps.executeQuery();
        while (rs.next()) registerDriver(rs.getString(1));
        rs.close();
        ps.close();
    }

    private static final java.util.Set<String> registered = new java.util.HashSet<String>();

    /** The class, if it exists and is a java.sql.Driver; it is not initialized here. */
    private static Class<?> driverClassOf(String name) {
        try {
            Class<?> k = Class.forName(name, false, Store.class.getClassLoader());
            return java.sql.Driver.class.isAssignableFrom(k) ? k : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Only real JDBC drivers are instantiated, and each only once. */
    private static synchronized boolean registerDriver(String driverClass) {
        if (registered.contains(driverClass)) return true;
        Class<?> k = driverClassOf(driverClass);
        if (k == null) return false;
        try {
            DriverManager.registerDriver((java.sql.Driver) k.newInstance());
            registered.add(driverClass);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------- FAVORITES (FAVORITEID, DATABASEID, USERNAME, DESCRIPTION, SQLCOMMAND) ----------

    static synchronized List<Object> favorites(Connection c, String username, String databaseId) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement(
                "Select FAVORITEID,DESCRIPTION,SQLCOMMAND From FAVORITES Where USERNAME=? And DATABASEID=? Order By FAVORITEID");
        ps.setString(1, username);
        ps.setString(2, databaseId);
        ResultSet rs = ps.executeQuery();
        while (rs.next()) out.add(row(new String[] { "id", "description", "sql" },
                rs.getString(1), rs.getString(2), rs.getString(3)));
        rs.close();
        ps.close();
        return out;
    }

    static synchronized boolean favoriteExists(Connection c, String favoriteId, String username, String databaseId)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Select FAVORITEID From FAVORITES Where FAVORITEID=? And USERNAME=? And DATABASEID=?");
        ps.setString(1, favoriteId);
        ps.setString(2, username);
        ps.setString(3, databaseId);
        ResultSet rs = ps.executeQuery();
        boolean out = rs.next();
        rs.close();
        ps.close();
        return out;
    }

    static synchronized void addFavorite(Connection c, String favoriteId, String databaseId, String username,
            String description, String sql) throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Insert Into FAVORITES (FAVORITEID,DATABASEID,USERNAME,DESCRIPTION,SQLCOMMAND) Values (?,?,?,?,?)");
        ps.setString(1, favoriteId);
        ps.setString(2, databaseId);
        ps.setString(3, username);
        ps.setString(4, description);
        ps.setString(5, sql);
        ps.executeUpdate();
        ps.close();
    }

    static synchronized void updateFavorite(Connection c, String favoriteId, String databaseId, String username,
            String description, String sql) throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Update FAVORITES Set DESCRIPTION=?,SQLCOMMAND=? Where FAVORITEID=? And DATABASEID=? And USERNAME=?");
        ps.setString(1, description);
        ps.setString(2, sql);
        ps.setString(3, favoriteId);
        ps.setString(4, databaseId);
        ps.setString(5, username);
        ps.executeUpdate();
        ps.close();
    }

    static synchronized void deleteFavorite(Connection c, String favoriteId, String databaseId, String username)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Delete From FAVORITES Where FAVORITEID=? And DATABASEID=? And USERNAME=?");
        ps.setString(1, favoriteId);
        ps.setString(2, databaseId);
        ps.setString(3, username);
        ps.executeUpdate();
        ps.close();
    }

    // ---------- HISTORY (EXECTIME, DATABASEID, USERNAME, SQLCOMMAND, EXECCOUNT, LASTEXEC) ----------

    static synchronized List<Object> history(Connection c, String username, String databaseId) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement(
                "Select EXECTIME,SQLCOMMAND,EXECCOUNT,LASTEXEC From HISTORY Where USERNAME=? And DATABASEID=? Order By EXECTIME desc");
        ps.setString(1, username);
        ps.setString(2, databaseId);
        ResultSet rs = ps.executeQuery();
        int i = 0;
        while (rs.next() && i < 100) {
            out.add(row(new String[] { "execTime", "sql", "count", "lastExec" },
                    Long.valueOf(rs.getLong(1)), rs.getString(2),
                    Integer.valueOf(rs.getInt(3)), Long.valueOf(rs.getLong(4))));
            i++;
        }
        rs.close();
        ps.close();
        return out;
    }

    private static long lastExecTime = 0;

    static synchronized long addHistory(Connection c, String databaseId, String username, String sql) throws SQLException {
        // EXECTIME is part of the key: two runs in the same millisecond must not collide.
        long execTime = Math.max(System.currentTimeMillis(), lastExecTime + 1);
        lastExecTime = execTime;
        PreparedStatement ps = c.prepareStatement(
                "Insert Into HISTORY (EXECTIME,DATABASEID,USERNAME,SQLCOMMAND,EXECCOUNT,LASTEXEC) Values (?,?,?,?,1,?)");
        ps.setLong(1, execTime);
        ps.setString(2, databaseId);
        ps.setString(3, username);
        ps.setString(4, sql);
        ps.setLong(5, execTime);
        ps.executeUpdate();
        ps.close();
        return execTime;
    }

    static synchronized void reexecuteHistory(Connection c, long execTime, String databaseId, String username)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Update HISTORY Set EXECCOUNT=EXECCOUNT+1,LASTEXEC=? Where EXECTIME=? And DATABASEID=? And USERNAME=?");
        ps.setLong(1, System.currentTimeMillis());
        ps.setLong(2, execTime);
        ps.setString(3, databaseId);
        ps.setString(4, username);
        ps.executeUpdate();
        ps.close();
    }
}
