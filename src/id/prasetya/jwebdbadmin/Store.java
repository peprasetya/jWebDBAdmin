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

    static List<Object> users(Connection c) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement("Select GOOGLE,USERNAME From USERS");
        ResultSet rs = ps.executeQuery();
        while (rs.next()) out.add(row(new String[] { "google", "username" }, rs.getString(1), rs.getString(2)));
        rs.close();
        return out;
    }

    static String userByGoogle(Connection c, String google) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Select USERNAME From USERS Where GOOGLE=?");
        ps.setString(1, google);
        ResultSet rs = ps.executeQuery();
        String out = rs.next() ? rs.getString(1) : null;
        rs.close();
        return out;
    }

    static void addUser(Connection c, String google, String username) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Insert Into USERS (GOOGLE,USERNAME) Values (?,?)");
        ps.setString(1, google);
        ps.setString(2, username);
        ps.executeUpdate();
    }

    static void deleteUser(Connection c, String google) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Delete From USERS Where GOOGLE=?");
        ps.setString(1, google);
        ps.executeUpdate();
    }

    // ---------- DBLIST (ID, DESCRIPTION, MODIFIED, CREATOR, FLAG) ----------
    // FLAG bits: 1 = usable, 2 = enabled, 4 = shared. delete() sets FLAG=0.

    static List<Object> databases(Connection c) throws SQLException {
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
        return out;
    }

    static void addDatabase(Connection c, String id, String description, String creator, boolean shared)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement("Insert Into DBLIST (ID,DESCRIPTION,CREATOR,FLAG) Values (?,?,?,?)");
        ps.setString(1, id);
        ps.setString(2, description);
        ps.setString(3, creator);
        ps.setInt(4, 3 + (shared ? 4 : 0));
        ps.executeUpdate();
    }

    static void updateDatabase(Connection c, String id, String description, boolean enabled, boolean shared)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement("Update DBLIST Set DESCRIPTION=?,FLAG=? Where ID=?");
        ps.setString(1, description);
        ps.setInt(2, 1 + (enabled ? 2 : 0) + (shared ? 4 : 0));
        ps.setString(3, id);
        ps.executeUpdate();
    }

    static void deleteDatabase(Connection c, String id) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Update DBLIST Set FLAG=? Where ID=?");
        ps.setInt(1, 0);
        ps.setString(2, id);
        ps.executeUpdate();
    }

    static String databaseCreator(Connection c, String id) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Select CREATOR From DBLIST Where FLAG>0 And ID=?");
        ps.setString(1, id);
        ResultSet rs = ps.executeQuery();
        String out = rs.next() ? rs.getString(1) : null;
        rs.close();
        return out;
    }

    // ---------- DBURL (DATABASEID, URL, CREATOR) ----------

    static List<Object> urls(Connection c, String databaseId) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement("Select DATABASEID,URL,CREATOR From DBURL Where DATABASEID=?");
        ps.setString(1, databaseId);
        ResultSet rs = ps.executeQuery();
        while (rs.next()) out.add(row(new String[] { "url", "creator" }, rs.getString(2), rs.getString(3)));
        rs.close();
        return out;
    }

    static boolean urlExists(Connection c, String databaseId, String url) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Select URL From DBURL Where DATABASEID=? And URL=?");
        ps.setString(1, databaseId);
        ps.setString(2, url);
        ResultSet rs = ps.executeQuery();
        boolean out = rs.next();
        rs.close();
        return out;
    }

    static void addUrl(Connection c, String databaseId, String url, String creator) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Insert Into DBURL (DATABASEID,URL,CREATOR) Values (?,?,?)");
        ps.setString(1, databaseId);
        ps.setString(2, url);
        ps.setString(3, creator);
        ps.executeUpdate();
    }

    static void deleteUrl(Connection c, String databaseId, String url) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Delete From DBURL Where DATABASEID=? And URL=?");
        ps.setString(1, databaseId);
        ps.setString(2, url);
        ps.executeUpdate();
    }

    // ---------- DBUSERS (USERNAME, DATABASEID, LOGIN, PASSWORD) ----------

    static List<Object> logins(Connection c, String username, String databaseId) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement(
                "Select LOGIN From DBUSERS Where USERNAME=? And DATABASEID=?");
        ps.setString(1, username);
        ps.setString(2, databaseId);
        ResultSet rs = ps.executeQuery();
        while (rs.next()) out.add(rs.getString(1));
        rs.close();
        return out;
    }

    static String loginPassword(Connection c, String username, String databaseId, String login) throws SQLException {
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

    static boolean loginExists(Connection c, String username, String databaseId, String login) throws SQLException {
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

    static void saveLogin(Connection c, String username, String databaseId, String login, String password)
            throws SQLException {
        if (!loginExists(c, username, databaseId, login)) {
            PreparedStatement ps = c.prepareStatement(
                    "Insert Into DBUSERS (USERNAME,DATABASEID,LOGIN,PASSWORD) Values (?,?,?,?)");
            ps.setString(1, username);
            ps.setString(2, databaseId);
            ps.setString(3, login);
            ps.setString(4, Secret.encrypt(password));
            ps.executeUpdate();
        } else {
            PreparedStatement ps = c.prepareStatement(
                    "Update DBUSERS Set PASSWORD=? Where USERNAME=? And DATABASEID=? And LOGIN=?");
            ps.setString(1, Secret.encrypt(password));
            ps.setString(2, username);
            ps.setString(3, databaseId);
            ps.setString(4, login);
            ps.executeUpdate();
        }
    }

    static void deleteLogin(Connection c, String username, String databaseId, String login) throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Delete From DBUSERS Where USERNAME=? And DATABASEID=? And LOGIN=?");
        ps.setString(1, username);
        ps.setString(2, databaseId);
        ps.setString(3, login);
        ps.executeUpdate();
    }

    // ---------- DDRIVER (DRIVERCLASS) ----------

    static List<Object> drivers(Connection c) throws SQLException {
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
        return out;
    }

    static void addDriver(Connection c, String driverClass) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Insert Into DDRIVER (DRIVERCLASS) Values (?)");
        ps.setString(1, driverClass);
        ps.executeUpdate();
        registerDriver(driverClass);
    }

    static void deleteDriver(Connection c, String driverClass) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Delete From DDRIVER Where DRIVERCLASS=?");
        ps.setString(1, driverClass);
        ps.executeUpdate();
    }

    static void registerDrivers(Connection c) throws SQLException {
        PreparedStatement ps = c.prepareStatement("Select DRIVERCLASS From DDRIVER");
        ResultSet rs = ps.executeQuery();
        while (rs.next()) registerDriver(rs.getString(1));
        rs.close();
    }

    private static boolean registerDriver(String driverClass) {
        try {
            DriverManager.registerDriver((java.sql.Driver) Class.forName(driverClass).newInstance());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------- FAVORITES (FAVORITEID, DATABASEID, USERNAME, DESCRIPTION, SQLCOMMAND) ----------

    static List<Object> favorites(Connection c, String username, String databaseId) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        PreparedStatement ps = c.prepareStatement(
                "Select FAVORITEID,DESCRIPTION,SQLCOMMAND From FAVORITES Where USERNAME=? And DATABASEID=? Order By FAVORITEID");
        ps.setString(1, username);
        ps.setString(2, databaseId);
        ResultSet rs = ps.executeQuery();
        while (rs.next()) out.add(row(new String[] { "id", "description", "sql" },
                rs.getString(1), rs.getString(2), rs.getString(3)));
        rs.close();
        return out;
    }

    static boolean favoriteExists(Connection c, String favoriteId, String username, String databaseId)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Select FAVORITEID From FAVORITES Where FAVORITEID=? And USERNAME=? And DATABASEID=?");
        ps.setString(1, favoriteId);
        ps.setString(2, username);
        ps.setString(3, databaseId);
        ResultSet rs = ps.executeQuery();
        boolean out = rs.next();
        rs.close();
        return out;
    }

    static void addFavorite(Connection c, String favoriteId, String databaseId, String username,
            String description, String sql) throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Insert Into FAVORITES (FAVORITEID,DATABASEID,USERNAME,DESCRIPTION,SQLCOMMAND) Values (?,?,?,?,?)");
        ps.setString(1, favoriteId);
        ps.setString(2, databaseId);
        ps.setString(3, username);
        ps.setString(4, description);
        ps.setString(5, sql);
        ps.executeUpdate();
    }

    static void updateFavorite(Connection c, String favoriteId, String databaseId, String username,
            String description, String sql) throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Update FAVORITES Set DESCRIPTION=?,SQLCOMMAND=? Where FAVORITEID=? And DATABASEID=? And USERNAME=?");
        ps.setString(1, description);
        ps.setString(2, sql);
        ps.setString(3, favoriteId);
        ps.setString(4, databaseId);
        ps.setString(5, username);
        ps.executeUpdate();
    }

    static void deleteFavorite(Connection c, String favoriteId, String databaseId, String username)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Delete From FAVORITES Where FAVORITEID=? And DATABASEID=? And USERNAME=?");
        ps.setString(1, favoriteId);
        ps.setString(2, databaseId);
        ps.setString(3, username);
        ps.executeUpdate();
    }

    // ---------- HISTORY (EXECTIME, DATABASEID, USERNAME, SQLCOMMAND, EXECCOUNT, LASTEXEC) ----------

    static List<Object> history(Connection c, String username, String databaseId) throws SQLException {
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
        return out;
    }

    static long addHistory(Connection c, String databaseId, String username, String sql) throws SQLException {
        long execTime = System.currentTimeMillis();
        PreparedStatement ps = c.prepareStatement(
                "Insert Into HISTORY (EXECTIME,DATABASEID,USERNAME,SQLCOMMAND,EXECCOUNT,LASTEXEC) Values (?,?,?,?,1,?)");
        ps.setLong(1, execTime);
        ps.setString(2, databaseId);
        ps.setString(3, username);
        ps.setString(4, sql);
        ps.setLong(5, execTime);
        ps.executeUpdate();
        return execTime;
    }

    static void reexecuteHistory(Connection c, long execTime, String databaseId, String username)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement(
                "Update HISTORY Set EXECCOUNT=EXECCOUNT+1,LASTEXEC=? Where EXECTIME=? And DATABASEID=? And USERNAME=?");
        ps.setLong(1, System.currentTimeMillis());
        ps.setLong(2, execTime);
        ps.setString(3, databaseId);
        ps.setString(4, username);
        ps.executeUpdate();
    }
}
