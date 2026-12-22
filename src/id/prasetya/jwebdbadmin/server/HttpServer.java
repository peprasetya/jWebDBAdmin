package id.prasetya.jwebdbadmin.server;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import id.prasetya.jwebdbadmin.Core;
import id.prasetya.jwebdbadmin.Json;

/**
 * jWebDBAdmin's own web server, for running without a servlet container: HTTP/1.1 with keep-alive, the files of
 * the web page, and /api/ and /auth handed to Core just as AppServlet does in Tomcat. It is Aether.ing's server
 * without the WebSockets, in Java 8. It speaks plain http: https is the work of a proxy in front of it.
 */
class HttpServer
{
  // Waiting for a request on an open connection, and for the next bytes inside one
  private static final int IDLE_MILLIS = 60 * 1000;
  // What is left unread of a request's body is skipped up to this size; beyond it the connection is closed
  private static final long DRAIN_BYTES = 1024 * 1024;
  private static final int MAX_CONNECTIONS = 1000;
  private static final int MAX_CACHED_FILE = 4 * 1024 * 1024;

  // A single write that has not finished after this long is to a client that stopped reading: the connection
  // is dropped, or the thread (and everyone waiting to send on the same socket) would wait for as long as TCP does
  private static final long WRITE_STALL_MILLIS = 60 * 1000;
  private static final long WATCH_SECONDS = 5;

  private static class StaticFile
  {
    byte[] bytes;
    long modified;
  }

  // What goes out on one connection, with the time its current write began
  private static class WatchedOutput extends java.io.FilterOutputStream
  {
    volatile long writingSince = 0;

    WatchedOutput(OutputStream out)
    {
      super(out);
    }

    @Override
    public void write(int b) throws IOException
    {
      writingSince = System.currentTimeMillis();
      try
      {
        out.write(b);
      }
      finally
      {
        writingSince = 0;
      }
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException
    {
      writingSince = System.currentTimeMillis();
      try
      {
        out.write(b, off, len);
      }
      finally
      {
        writingSince = 0;
      }
    }

    @Override
    public void flush() throws IOException
    {
      writingSince = System.currentTimeMillis();
      try
      {
        out.flush();
      }
      finally
      {
        writingSince = 0;
      }
    }
  }

  private final ServerSocket listener;
  private final Resources resources;
  private final SessionStore sessions = new SessionStore();
  private final ExecutorService workers = newExecutor();
  private final Map<Socket, WatchedOutput> connections = new ConcurrentHashMap<>();
  private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r ->
  {
    Thread t = new Thread(r, "jwebdbadmin-http-watchdog");
    t.setDaemon(true);
    return t;
  });
  private final Map<String, StaticFile> files = new ConcurrentHashMap<>();
  private volatile boolean stopping = false;

  HttpServer(String host, int port, Resources resources) throws IOException
  {
    this.resources = resources;
    this.listener = new ServerSocket();
    listener.setReuseAddress(true);
    listener.bind(host == null || host.isEmpty() || host.equals("*") ? new InetSocketAddress(port) : new InetSocketAddress(InetAddress.getByName(host), port), 200);
  }

  // Every connection has a thread of its own. Aether uses Java 21's virtual threads here; a JDBC driver that waits
  // inside a synchronized block would hold up all of them, so these are ordinary threads
  private static ExecutorService newExecutor()
  {
    return Executors.newCachedThreadPool(r ->
    {
      Thread t = new Thread(r, "jwebdbadmin-http");
      t.setDaemon(true);
      return t;
    });
  }

  int port()
  {
    return listener.getLocalPort();
  }

  void start()
  {
    sessions.start();
    // Not a daemon: this thread is what keeps the server running
    new Thread(this::accept, "jwebdbadmin-http-accept").start();
    watchdog.scheduleWithFixedDelay(this::watch, WATCH_SECONDS, WATCH_SECONDS, TimeUnit.SECONDS);
  }

  // Closing the socket is what frees a thread that waits in a write or a read
  private void watch()
  {
    try
    {
      long now = System.currentTimeMillis();
      for (Map.Entry<Socket, WatchedOutput> connection : connections.entrySet())
      {
        long since = connection.getValue().writingSince;
        if (since != 0 && now - since > WRITE_STALL_MILLIS) close(connection.getKey());
      }
    }
    catch (RuntimeException e)
    {
      System.out.println("WARN: connection watchdog: " + e);
    }
  }

  void stop()
  {
    if (stopping) return;
    stopping = true;
    try
    {
      listener.close();
    }
    catch (IOException e)
    {
      // Closing anyway
    }
    watchdog.shutdownNow();
    workers.shutdown();
    try
    {
      // Requests in flight get a moment to finish
      workers.awaitTermination(3, TimeUnit.SECONDS);
    }
    catch (InterruptedException e)
    {
      Thread.currentThread().interrupt();
    }
    for (Socket connection : connections.keySet()) close(connection);
    workers.shutdownNow();
    sessions.stop();
  }

  private static void close(Socket socket)
  {
    try
    {
      socket.close();
    }
    catch (IOException e)
    {
      // Closed is closed
    }
  }

  private void accept()
  {
    while (!stopping)
    {
      try
      {
        Socket socket = listener.accept();
        if (connections.size() >= MAX_CONNECTIONS)
        {
          close(socket);
          continue;
        }
        workers.execute(() -> serve(socket));
      }
      catch (IOException | RuntimeException e)
      {
        if (stopping) return;
        System.out.println("WARN: connection not accepted: " + e);
        // Out of file handles, for one: a moment's rest instead of the same failure a thousand times a second
        try
        {
          Thread.sleep(200);
        }
        catch (InterruptedException interrupted)
        {
          return;
        }
      }
    }
  }

  // One connection: request after request until either side closes it
  private void serve(Socket socket)
  {
    try
    {
      socket.setTcpNoDelay(true);
      InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
      WatchedOutput watched = new WatchedOutput(socket.getOutputStream());
      connections.put(socket, watched);
      OutputStream out = new BufferedOutputStream(watched, 16384);
      while (!stopping)
      {
        socket.setSoTimeout(IDLE_MILLIS);
        ServerRequest request;
        try
        {
          request = ServerRequest.read(in, socket, out);
        }
        catch (ServerRequest.Refused e)
        {
          ServerResponse refusal = new ServerResponse(out, null);
          refusal.closeAfter();
          refusal.sendError(e.status);
          refusal.complete();
          return;
        }
        // An address that climbs ("../", however it is written): the connection is dropped without an answer
        if (request == null || climbs(request.path())) return;
        ServerResponse response = new ServerResponse(out, request);
        answer(request, response);
        response.complete();
        // A body the browser was still waiting to be asked for (Expect) may never come: no next request on this connection
        if (!response.keepAlive() || request.awaitsContinue() || !request.drain(DRAIN_BYTES)) return;
      }
    }
    catch (SocketTimeoutException e)
    {
      // Nothing more came on this connection
    }
    catch (IOException e)
    {
      // The other side went away
    }
    catch (Throwable t)
    {
      System.out.println("ERROR: connection ended by " + t);
      t.printStackTrace(System.out);
    }
    finally
    {
      connections.remove(socket);
      close(socket);
    }
  }

  private void answer(ServerRequest request, ServerResponse response) throws IOException
  {
    if (request.isHttp11() && request.header("Host") == null) response.sendError(400);
    else if (request.path().startsWith("/api/") || request.path().equals("/auth")) api(request, response);
    else file(request, response);
  }

  // An address that tries to climb out of where it points: a ".." part, written plainly, percent-encoded, encoded
  // twice or with a backslash, or a NUL. The page never makes such an address, so it is not looked at further: the
  // connection is dropped without a word. A name that only contains dots
  // ("notes..md") is not one.
  private static boolean climbs(String rawPath)
  {
    String path = rawPath;
    // Decoded as often as it changes, so "%252e%252e" is seen for what it becomes
    for (int round = 0; round < 4; round++)
    {
      if (path.indexOf('\0') >= 0) return true;
      for (String part : path.split("[/\\\\]")) if (part.equals("..") || part.startsWith("..;")) return true;
      if (path.indexOf('%') < 0) return false;
      String decoded;
      try
      {
        decoded = URLDecoder.decode(path.replace("+", "%2B"), "UTF-8");
      }
      catch (IllegalArgumentException | UnsupportedEncodingException e)
      {
        // A broken escape beside an encoded dot or separator is not given the benefit of the doubt
        String lower = path.toLowerCase();
        return lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%00") || lower.contains("%25");
      }
      if (decoded.equals(path)) return false;
      path = decoded;
    }
    return true;
  }

  // ---------- /api/ and /auth ----------

  private void api(ServerRequest request, ServerResponse response) throws IOException
  {
    String method = request.method();
    if (!"GET".equals(method) && !"POST".equals(method))
    {
      response.setHeader("Allow", "GET, POST");
      error(response, 405, "Use GET or POST");
      return;
    }
    String body = null;
    try
    {
      if ("POST".equals(method)) body = request.body();
    }
    catch (ServerRequest.Refused e)
    {
      response.closeAfter();
      error(response, e.status, e.getMessage());
      return;
    }
    SessionStore.Stored session = sessions.enter(request.header("Cookie"));
    try
    {
      Core.Resp answer = Core.handle(method, request.path(), request.query(), body, session, request.baseUrl(), request.header("Content-Type"));
      // A new session, or one that got a new id because its user just logged in
      if (session.valid() && !session.id().equals(SessionStore.cookieValue(request.header("Cookie"), SessionStore.COOKIE))) response.addHeader("Set-Cookie", SessionStore.cookie(session.id(), request.isSecure()));
      response.setHeader("Cache-Control", "no-cache, no-store");
      if (answer.redirect != null)
      {
        response.sendRedirect(answer.redirect);
        return;
      }
      for (Map.Entry<String, String> header : answer.headers.entrySet()) response.setHeader(header.getKey(), header.getValue());
      if (answer.writer == null)
      {
        response.send(answer.status, answer.type, answer.body.getBytes(StandardCharsets.UTF_8));
        return;
      }
      // A download or the AI's reply: sent as it is made, each flush reaches the browser at once
      response.setStatus(answer.status);
      response.setHeader("Content-Type", answer.type);
      OutputStream out = new BufferedOutputStream(response.getOutputStream(), 8192);
      answer.writer.write(out);
      out.flush();
    }
    catch (IOException | RuntimeException | Error e)
    {
      // Too late for an error answer: the connection is cut, so a half download is not taken for a whole one
      if (response.isCommitted()) throw e;
      // Also an Error, as from a JDBC driver that misses a class: this request fails, the server goes on
      System.out.println("ERROR: " + method + " " + request.path() + " failed: " + e);
      // A download with a mistake in its SQL arrives as an IOException, and its message says it all
      if (!(e instanceof IOException)) e.printStackTrace(System.out);
      response.reset();
      error(response, 500, e.getMessage() != null ? e.getMessage() : e.toString());
    }
    finally
    {
      session.leave();
    }
  }

  // The form in which the page expects every error of /api/
  private static void error(ServerResponse response, int status, String message) throws IOException
  {
    response.setHeader("Cache-Control", "no-cache, no-store");
    response.send(status, "application/json; charset=utf-8", Json.write(Collections.singletonMap("error", message)).getBytes(StandardCharsets.UTF_8));
  }

  // ---------- the files of the web page ----------

  private void file(ServerRequest request, ServerResponse response) throws IOException
  {
    String method = request.method();
    if (!"GET".equals(method) && !"HEAD".equals(method))
    {
      response.setHeader("Allow", "GET, HEAD");
      response.sendError(405);
      return;
    }
    String path;
    try
    {
      path = URLDecoder.decode(request.path().replace("+", "%2B"), "UTF-8");
    }
    catch (IllegalArgumentException e)
    {
      response.sendError(400);
      return;
    }
    if (path.equals("/")) path = "/index.html";
    String upper = path.toUpperCase(Locale.ROOT);
    // Only what a browser may see: nothing above the application's folder, none of its inner parts
    if (path.contains("..") || path.contains("//") || path.indexOf('\\') >= 0 || path.indexOf('\0') >= 0 || path.endsWith("/") || upper.startsWith("/WEB-INF") || upper.startsWith("/META-INF") || upper.endsWith(".CLASS"))
    {
      response.sendError(404);
      return;
    }
    long modified = resources.lastModified(path);
    StaticFile file = files.get(path);
    if (file == null || file.modified != modified)
    {
      try (InputStream in = resources.open(path))
      {
        if (in == null)
        {
          response.sendError(404);
          return;
        }
        file = new StaticFile();
        file.bytes = readAll(in);
        file.modified = modified;
        if (file.bytes.length <= MAX_CACHED_FILE) files.put(path, file);
      }
    }
    // Kept by the browser, but asked for again each time: after an upgrade nobody works with the old page
    response.setHeader("Cache-Control", "no-cache");
    if (modified > 0)
    {
      response.setHeader("Last-Modified", ServerResponse.HTTP_DATE.format(Instant.ofEpochMilli(modified)));
      String since = request.header("If-Modified-Since");
      if (since != null)
      {
        try
        {
          if (modified / 1000 <= ZonedDateTime.parse(since, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond())
          {
            response.setStatus(304);
            return;
          }
        }
        catch (RuntimeException e)
        {
          // A date that cannot be read: the file is sent
        }
      }
    }
    response.send(200, contentType(path), file.bytes);
  }

  private static byte[] readAll(InputStream in) throws IOException
  {
    ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
    byte[] buffer = new byte[16384];
    for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) out.write(buffer, 0, n);
    return out.toByteArray();
  }

  private static String contentType(String path)
  {
    String extension = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    switch (extension)
    {
      case "css": return "text/css; charset=utf-8";
      case "js": return "text/javascript; charset=utf-8";
      case "json": case "map": return "application/json";
      case "webmanifest": return "application/manifest+json";
      case "svg": return "image/svg+xml";
      case "png": return "image/png";
      case "jpg": case "jpeg": return "image/jpeg";
      case "gif": return "image/gif";
      case "webp": return "image/webp";
      case "ico": return "image/x-icon";
      case "txt": return "text/plain; charset=utf-8";
      case "html": return "text/html; charset=utf-8";
      case "woff2": return "font/woff2";
      default: return "application/octet-stream";
    }
  }
}
