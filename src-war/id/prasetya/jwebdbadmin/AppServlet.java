package id.prasetya.jwebdbadmin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.HashMap;
import java.util.Map;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

/**
 * Tomcat adapter: maps /api/* and /auth to Core. Static files (index.html,
 * app.css, app.js) are served by Tomcat's default servlet from the WAR root.
 */
public class AppServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    public void init() {
        Config.props(); // load config at deploy time (creates a template on first run)
    }

    protected void service(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        String method = request.getMethod();
        if (!method.equals("GET") && !method.equals("POST")) {
            response.sendError(405);
            return;
        }
        String path = request.getRequestURI().substring(request.getContextPath().length());
        int semi = path.indexOf(';'); // strip ;jsessionid=...
        if (semi >= 0) path = path.substring(0, semi);

        Map<String, String> query = new HashMap<String, String>();
        java.util.Enumeration<String> names = request.getParameterNames();
        while (names.hasMoreElements()) {
            String n = names.nextElement();
            query.put(n, request.getParameter(n));
        }

        String body = null;
        if (method.equals("POST")) {
            StringBuilder sb = new StringBuilder();
            BufferedReader r = request.getReader();
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            body = sb.toString();
        }

        final HttpSession session = request.getSession(true);
        Core.Sess sess = new Core.Sess() {
            public Object attr(String key) {
                Object v = session.getAttribute(key);
                return v instanceof Closing ? ((Closing) v).value : v;
            }
            public void attr(String key, Object value) {
                if (value instanceof AutoCloseable) value = new Closing((AutoCloseable) value);
                // A login gets a new session id: the old one may be known to someone else (session fixation).
                if (Core.USERKEY.equals(key) && value != null) request.changeSessionId();
                if (value == null) session.removeAttribute(key);
                else session.setAttribute(key, value);
            }
            public void invalidate() { session.invalidate(); }
        };

        String scheme = request.getScheme();
        int port = request.getServerPort();
        boolean dfl = (scheme.equals("http") && port == 80) || (scheme.equals("https") && port == 443);
        String baseUrl = scheme + "://" + request.getServerName() + (dfl ? "" : ":" + port) + request.getContextPath();

        Core.Resp resp = Core.handle(method, path, query, body, sess, baseUrl, request.getContentType());
        if (resp.redirect != null) {
            response.sendRedirect(resp.redirect);
            return;
        }
        response.setStatus(resp.status);
        response.setContentType(resp.type);
        response.setHeader("Cache-Control", "no-cache, no-store");
        for (Map.Entry<String, String> h : resp.headers.entrySet())
            response.setHeader(h.getKey(), h.getValue());
        if (resp.writer != null) {
            resp.writer.write(response.getOutputStream());
            return;
        }
        PrintWriter out = response.getWriter();
        out.print(resp.body);
        out.flush();
    }

    /**
     * Holds a database connection in the HttpSession and closes it when it leaves the
     * session: logout, timeout, replacement or shutdown. Not Serializable, so Tomcat
     * never writes it to disk with a persisted session.
     */
    static final class Closing implements javax.servlet.http.HttpSessionBindingListener {
        final AutoCloseable value;
        Closing(AutoCloseable value) { this.value = value; }
        public void valueBound(javax.servlet.http.HttpSessionBindingEvent e) {}
        public void valueUnbound(javax.servlet.http.HttpSessionBindingEvent e) {
            try { value.close(); } catch (Exception ignore) {}
        }
    }
}
