package id.prasetya.jwebdbadmin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * Standalone runner for testing (no Tomcat needed).
 * Usage: java id.prasetya.jwebdbadmin.Standalone [port] [bind-address]
 * The production deployment is the WAR built by build-war.sh.
 */
public final class Standalone {

    static Path webDir;

    public static void main(String[] args) throws Exception {
        Path base = Paths.get("").toAbsolutePath();
        if (!Files.isDirectory(base.resolve("web")) && Files.isDirectory(base.resolve("v2/web")))
            base = base.resolve("v2");
        webDir = base.resolve("web");

        Config.props(); // load config now (creates a template on first run)
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        String host = args.length > 1 ? args[1] : "127.0.0.1";
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        server.createContext("/", new Handler());
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("jWebDBAdmin (standalone) at http://" + host + ":" + port + "/");
    }

    // ---------- sessions (cookie-based) ----------

    private static final Map<String, SessImpl> SESSIONS = new ConcurrentHashMap<String, SessImpl>();
    private static final long SESSION_TTL = 30L * 60 * 1000;

    static final class SessImpl implements Core.Sess {
        final Map<String, Object> attrs = new ConcurrentHashMap<String, Object>();
        volatile long touched = System.currentTimeMillis();
        volatile boolean dead = false;

        public Object attr(String key) { return attrs.get(key); }
        public void attr(String key, Object value) {
            if (value == null) attrs.remove(key); else attrs.put(key, value);
        }
        public void invalidate() { attrs.clear(); dead = true; }
    }

    private static SessImpl session(HttpExchange ex) {
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        String sid = null;
        if (cookie != null) {
            for (String part : cookie.split(";")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length == 2 && kv[0].equals("DBADMINSESSION")) sid = kv[1];
            }
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, SessImpl> e : SESSIONS.entrySet())
            if (now - e.getValue().touched > SESSION_TTL || e.getValue().dead) SESSIONS.remove(e.getKey());
        SessImpl s = sid != null ? SESSIONS.get(sid) : null;
        if (s == null) {
            sid = Core.randomId(32);
            s = new SessImpl();
            SESSIONS.put(sid, s);
            ex.getResponseHeaders().add("Set-Cookie", "DBADMINSESSION=" + sid + "; Path=/; HttpOnly; SameSite=Lax");
        }
        s.touched = now;
        return s;
    }

    // ---------- request handling ----------

    static final class Handler implements com.sun.net.httpserver.HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            try {
                String path = ex.getRequestURI().getPath();
                if (path.startsWith("/api/") || path.equals("/auth")) {
                    api(ex, path);
                } else {
                    staticFile(ex, path);
                }
            } catch (Exception e) {
                byte[] out = ("{\"error\":\"" + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}")
                        .getBytes("UTF-8");
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(500, out.length);
                OutputStream os = ex.getResponseBody();
                os.write(out);
                os.close();
            }
        }
    }

    private static void api(HttpExchange ex, String path) throws IOException {
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
        String body = null;
        if ("POST".equals(ex.getRequestMethod())) {
            InputStream is = ex.getRequestBody();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            body = new String(bos.toByteArray(), "UTF-8");
        }
        SessImpl sess = session(ex);
        String hostHdr = ex.getRequestHeaders().getFirst("Host");
        String baseUrl = "http://" + (hostHdr != null ? hostHdr : "localhost");

        Core.Resp r = Core.handle(ex.getRequestMethod(), path, query, body, sess, baseUrl,
                ex.getRequestHeaders().getFirst("Content-Type"));
        if (r.redirect != null) {
            ex.getResponseHeaders().set("Location", r.redirect);
            ex.sendResponseHeaders(302, -1);
            ex.close();
            return;
        }
        ex.getResponseHeaders().set("Content-Type", r.type);
        ex.getResponseHeaders().set("Cache-Control", "no-cache, no-store");
        for (Map.Entry<String, String> h : r.headers.entrySet())
            ex.getResponseHeaders().set(h.getKey(), h.getValue());
        if (r.writer != null) {
            ex.sendResponseHeaders(r.status, 0); // chunked stream
            OutputStream os = ex.getResponseBody();
            try { r.writer.write(os); } finally { os.close(); }
            return;
        }
        byte[] out = r.body.getBytes("UTF-8");
        ex.sendResponseHeaders(r.status, out.length);
        OutputStream os = ex.getResponseBody();
        os.write(out);
        os.close();
    }

    private static Map<String, String> parseQuery(String raw) throws IOException {
        Map<String, String> out = new HashMap<String, String>();
        if (raw == null) return out;
        for (String kv : raw.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0) out.put(URLDecoder.decode(kv.substring(0, eq), "UTF-8"),
                    URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
        }
        return out;
    }

    private static void staticFile(HttpExchange ex, String path) throws IOException {
        if (path.equals("/")) path = "/index.html";
        Path f = webDir.resolve(path.substring(1)).normalize();
        if (!f.startsWith(webDir) || !Files.isRegularFile(f)) {
            byte[] nf = "Not found".getBytes("UTF-8");
            ex.sendResponseHeaders(404, nf.length);
            OutputStream os = ex.getResponseBody();
            os.write(nf);
            os.close();
            return;
        }
        String name = f.getFileName().toString();
        String type = name.endsWith(".html") ? "text/html; charset=utf-8"
                : name.endsWith(".css") ? "text/css; charset=utf-8"
                : name.endsWith(".js") ? "application/javascript; charset=utf-8"
                : name.endsWith(".svg") ? "image/svg+xml"
                : name.endsWith(".png") ? "image/png"
                : "application/octet-stream";
        byte[] out = Files.readAllBytes(f);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, out.length);
        OutputStream os = ex.getResponseBody();
        os.write(out);
        os.close();
    }
}
