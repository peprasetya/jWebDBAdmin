package id.prasetya.jwebdbadmin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Map;

/**
 * Minimal OpenID Connect client (authorization-code flow), ported from the old
 * DBAdmin OpenID class but using the built-in Json codec instead of org.json.
 */
public final class OpenId {

    private final String configURL;
    private final String clientId;
    private final String secret;
    private final String scope;
    private Map<String, Object> configuration;

    OpenId(String configURL, String clientId, String secret, String scope) throws IOException {
        this.configURL = configURL;
        this.clientId = clientId;
        this.secret = secret;
        this.scope = scope;
        refresh();
    }

    static String encode(String data) {
        try {
            return URLEncoder.encode(data, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return data;
        }
    }

    void refresh() throws IOException {
        configuration = Json.obj(Json.parse(fetch(configURL)));
    }

    String getAuthorizationEndpoint(String redirectURI, String state) {
        String url = Json.str(configuration.get("authorization_endpoint"), null);
        if (url == null) return "#";
        return url + "?scope=" + encode(scope) + "&response_type=code&state=" + encode(state)
                + "&client_id=" + encode(clientId) + "&redirect_uri=" + encode(redirectURI);
    }

    /** redirectURI must be the one sent to the authorization endpoint. */
    Map<String, Object> exchangeCode(String code, String redirectURI) throws IOException {
        String tokenEndpoint = Json.str(configuration.get("token_endpoint"), null);
        if (tokenEndpoint == null) throw new IOException("No token_endpoint in OpenID configuration");
        String data = "client_id=" + encode(clientId) + "&client_secret=" + encode(secret)
                + "&grant_type=authorization_code&redirect_uri=" + encode(redirectURI) + "&code=" + encode(code);
        HttpURLConnection conn = (HttpURLConnection) new URL(tokenEndpoint).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoInput(true);
        conn.setDoOutput(true);
        conn.setRequestProperty("Accept", "*/*");
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        OutputStream os = conn.getOutputStream();
        os.write(data.getBytes("UTF-8"));
        os.flush();
        os.close();
        return Json.obj(Json.parse(readAll(conn.getInputStream())));
    }

    private static String fetch(String url) throws IOException {
        return readAll(new URL(url).openConnection().getInputStream());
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
}
