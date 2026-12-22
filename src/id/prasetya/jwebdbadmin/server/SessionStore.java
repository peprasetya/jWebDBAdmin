package id.prasetya.jwebdbadmin.server;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import id.prasetya.jwebdbadmin.Core;

/**
 * The browser sessions of the built-in server (in Tomcat the container's own sessions are used).
 *
 * A session is found by the "DBADMINSESSION" cookie, a random id the browser cannot guess, and lives in memory
 * only: after a restart everyone logs in again. It holds the user's open database connections, so whatever ends
 * a session (logout, no use for a while, the server stopping) also closes those.
 */
class SessionStore
{
  static final String COOKIE = "DBADMINSESSION";
  // Seconds without a request after which a session ends, the same as session-timeout in web.xml
  private static final int MAX_INACTIVE_SECONDS = 30 * 60;
  // A session nobody has logged in to (any visitor without a cookie gets one) ends sooner, and only so many
  // of them are kept: a flood of requests without a cookie cannot fill the memory
  private static final int ANONYMOUS_INACTIVE_SECONDS = 10 * 60;
  private static final int MAX_ANONYMOUS = 10000;
  private static final long SWEEP_MINUTES = 5;
  private static final long CLOSE_SECONDS = 3;

  private final Map<String, Stored> sessions = new ConcurrentHashMap<>();
  private final SecureRandom random = new SecureRandom();
  // How many sessions with a login the last count found: what the map may hold beyond MAX_ANONYMOUS
  private volatile int loggedInSeen = 0;
  // A driver may let close() wait for the query that still runs, so no request waits for it
  private final ExecutorService closer = Executors.newCachedThreadPool(r -> daemon(r, "jwebdbadmin-closer"));
  private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "jwebdbadmin-session-sweeper"));

  private static Thread daemon(Runnable work, String name)
  {
    Thread t = new Thread(work, name);
    t.setDaemon(true);
    return t;
  }

  class Stored implements Core.Sess
  {
    private volatile String id;
    private volatile long lastAccessed = System.currentTimeMillis();
    private boolean valid = true;
    // Requests being answered now: a session is not idle while its query still runs
    private int inUse = 0;
    private final Map<String, Object> attributes = new HashMap<>();

    Stored(String id)
    {
      this.id = id;
    }

    String id()
    {
      return id;
    }

    synchronized boolean valid()
    {
      return valid;
    }

    synchronized boolean loggedIn()
    {
      return attributes.get(Core.USERKEY) != null;
    }

    synchronized boolean expired(long now)
    {
      if (inUse > 0) return false;
      return now - lastAccessed > (loggedIn() ? MAX_INACTIVE_SECONDS : ANONYMOUS_INACTIVE_SECONDS) * 1000L;
    }

    // False: the session ended a moment ago
    private synchronized boolean enter()
    {
      if (!valid) return false;
      inUse++;
      lastAccessed = System.currentTimeMillis();
      return true;
    }

    synchronized void leave()
    {
      inUse--;
      lastAccessed = System.currentTimeMillis();
    }

    @Override
    public synchronized Object attr(String key)
    {
      return attributes.get(key);
    }

    @Override
    public synchronized void attr(String key, Object value)
    {
      if (!valid)
      {
        // A connection that was opened while the user logged out: nobody would ever close it
        close(value);
        return;
      }
      if (key.equals(Core.USERKEY) && value != null) login(value);
      if (value == null) attributes.remove(key);
      else attributes.put(key, value);
    }

    // The id from before the login may be known to someone else (session fixation), so a login gets a new one.
    // Another user on the same browser does not get the connections of the one before
    private void login(Object user)
    {
      Object before = attributes.get(Core.USERKEY);
      if (before != null && !before.equals(user)) clear();
      sessions.remove(id);
      id = newId();
      sessions.put(id, this);
    }

    private void clear()
    {
      for (Object value : attributes.values()) close(value);
      attributes.clear();
    }

    @Override
    public synchronized void invalidate()
    {
      if (!valid) return;
      valid = false;
      sessions.remove(id);
      clear();
    }
  }

  private void close(Object value)
  {
    if (!(value instanceof AutoCloseable)) return;
    closer.execute(() ->
    {
      try
      {
        ((AutoCloseable) value).close();
      }
      catch (Exception e)
      {
        // Closed is closed
      }
    });
  }

  void start()
  {
    sweeper.scheduleWithFixedDelay(this::sweep, SWEEP_MINUTES, SWEEP_MINUTES, TimeUnit.MINUTES);
  }

  void stop()
  {
    sweeper.shutdownNow();
    for (Stored session : new ArrayList<>(sessions.values())) session.invalidate();
    closer.shutdown();
    try
    {
      closer.awaitTermination(CLOSE_SECONDS, TimeUnit.SECONDS);
    }
    catch (InterruptedException e)
    {
      Thread.currentThread().interrupt();
    }
  }

  private void sweep()
  {
    try
    {
      long now = System.currentTimeMillis();
      for (Stored session : new ArrayList<>(sessions.values())) if (session.expired(now)) session.invalidate();
    }
    catch (RuntimeException e)
    {
      System.out.println("WARN: session sweep failed: " + e);
    }
  }

  // The session a request's Cookie header names, or a new one. The caller says leave() when the request is answered
  Stored enter(String cookieHeader)
  {
    String id = cookieValue(cookieHeader, COOKIE);
    Stored session = id == null ? null : sessions.get(id);
    if (session != null && session.expired(System.currentTimeMillis())) session.invalidate();
    if (session != null && session.enter()) return session;
    if (sessions.size() >= MAX_ANONYMOUS + loggedInSeen) trim(System.currentTimeMillis());
    session = new Stored(newId());
    session.enter();
    sessions.put(session.id, session);
    return session;
  }

  private String newId()
  {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    StringBuilder id = new StringBuilder();
    for (byte b : bytes) id.append(String.format("%02x", b));
    return id.toString();
  }

  // Too many sessions without a login: the expired ones go, and if that is not enough the tenth that was used
  // longest ago, so the next nine hundred visitors do not each cause a count
  private synchronized void trim(long now)
  {
    List<Stored> anonymous = new ArrayList<>();
    int loggedIn = 0;
    for (Stored session : new ArrayList<>(sessions.values()))
    {
      if (session.loggedIn()) loggedIn++;
      else if (session.expired(now)) session.invalidate();
      else anonymous.add(session);
    }
    loggedInSeen = loggedIn;
    int surplus = anonymous.size() - (MAX_ANONYMOUS - MAX_ANONYMOUS / 10);
    if (anonymous.size() < MAX_ANONYMOUS || surplus <= 0) return;
    // The times are read once: requests go on changing them while this sorts
    long[][] byUse = new long[anonymous.size()][];
    for (int i = 0; i < byUse.length; i++) byUse[i] = new long[] { anonymous.get(i).lastAccessed, i };
    Arrays.sort(byUse, (x, y) -> Long.compare(x[0], y[0]));
    for (int i = 0; i < surplus; i++) anonymous.get((int) byUse[i][1]).invalidate();
    System.out.println("WARN: more than " + MAX_ANONYMOUS + " sessions without a login, the " + surplus + " used longest ago were ended");
  }

  // The Set-Cookie value for a session. No Max-Age: it ends with the browser.
  // HttpOnly keeps scripts away from it; SameSite=Lax keeps it off requests that other sites start
  static String cookie(String id, boolean secure)
  {
    return COOKIE + "=" + id + "; Path=/; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : "");
  }

  static String cookieValue(String cookieHeader, String name)
  {
    if (cookieHeader == null) return null;
    for (String part : cookieHeader.split(";"))
    {
      String pair = part.trim();
      int eq = pair.indexOf('=');
      if (eq > 0 && pair.substring(0, eq).trim().equals(name)) return pair.substring(eq + 1).trim();
    }
    return null;
  }
}
