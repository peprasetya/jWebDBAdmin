package id.prasetya.jwebdbadmin.server;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** The answer to one request on a connection of the built-in server. */
class ServerResponse
{
  // The form dates have in headers: always two digits for the day, which RFC_1123_DATE_TIME does not promise
  static final DateTimeFormatter HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

  private final OutputStream out;
  private final boolean http11;
  private final boolean head;
  private int status = 200;
  private final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
  private boolean committed = false;
  private boolean chunked = false;
  private boolean bodiless = false;
  private boolean keepAlive;
  private long declared = -1;
  private long written = 0;

  private final OutputStream body = new OutputStream()
  {
    @Override
    public void write(int b) throws IOException
    {
      write(new byte[] { (byte) b }, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException
    {
      if (len == 0) return;
      commit();
      written += len;
      if (bodiless) return;
      if (chunked)
      {
        out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(b, off, len);
        out.write('\r');
        out.write('\n');
      }
      else out.write(b, off, len);
    }

    @Override
    public void flush() throws IOException
    {
      commit();
      out.flush();
    }
  };

  ServerResponse(OutputStream out, ServerRequest request)
  {
    this.out = out;
    this.http11 = request == null || request.isHttp11();
    this.head = request != null && "HEAD".equals(request.method());
    this.keepAlive = http11 && (request == null || !hasToken(request.header("Connection"), "close"));
  }

  static boolean hasToken(String header, String token)
  {
    if (header == null) return false;
    for (String part : header.split(",")) if (part.trim().equalsIgnoreCase(token)) return true;
    return false;
  }

  boolean isCommitted()
  {
    return committed;
  }

  boolean keepAlive()
  {
    return keepAlive;
  }

  void closeAfter()
  {
    keepAlive = false;
  }

  // Forgets what was prepared, for an error answer in its place; only before anything was sent
  void reset()
  {
    if (committed) return;
    headers.clear();
    status = 200;
  }

  void setStatus(int status)
  {
    this.status = status;
  }

  void setHeader(String name, String value)
  {
    headers.remove(name);
    if (value != null) addHeader(name, value);
  }

  void addHeader(String name, String value)
  {
    if (name == null || value == null) return;
    // A line break in a value would let it start a header of its own
    headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value.replace('\r', ' ').replace('\n', ' '));
  }

  OutputStream getOutputStream()
  {
    return body;
  }

  void sendRedirect(String location)
  {
    setStatus(302);
    setHeader("Location", location);
  }

  void sendError(int status) throws IOException
  {
    send(status, "text/plain; charset=utf-8", ("Error " + status).getBytes(StandardCharsets.UTF_8));
  }

  void send(int status, String type, byte[] bytes) throws IOException
  {
    setStatus(status);
    setHeader("Content-Type", type);
    setHeader("Content-Length", String.valueOf(bytes.length));
    body.write(bytes);
  }

  // Status line and headers; from here on only the body can follow
  private void commit() throws IOException
  {
    if (committed) return;
    committed = true;
    bodiless = head || status < 200 || status == 204 || status == 304;
    List<String> length = headers.get("Content-Length");
    if (status >= 200 && status != 204)
    {
      if (length != null)
      {
        try
        {
          declared = Long.parseLong(length.get(0).trim());
        }
        catch (NumberFormatException e)
        {
          headers.remove("Content-Length");
        }
      }
      if (declared < 0 && !bodiless)
      {
        if (http11)
        {
          chunked = true;
          setHeader("Transfer-Encoding", "chunked");
        }
        else keepAlive = false;
      }
    }
    if (status >= 200 && !headers.containsKey("Date")) setHeader("Date", HTTP_DATE.format(Instant.now()));
    if (status >= 200 && !keepAlive) setHeader("Connection", "close");
    StringBuilder text = new StringBuilder(512);
    text.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
    for (Map.Entry<String, List<String>> header : headers.entrySet()) for (String value : header.getValue()) text.append(header.getKey()).append(": ").append(value).append("\r\n");
    text.append("\r\n");
    out.write(text.toString().getBytes(StandardCharsets.ISO_8859_1));
  }

  // The end of the answer. An answer shorter than it announced cannot be followed by another on this connection
  void complete() throws IOException
  {
    if (!committed)
    {
      if (status >= 200 && status != 204 && status != 304 && !headers.containsKey("Content-Length")) setHeader("Content-Length", "0");
      commit();
    }
    if (chunked && !bodiless) out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
    if (!bodiless && declared >= 0 && written != declared) keepAlive = false;
    out.flush();
  }

  private static String reason(int status)
  {
    switch (status)
    {
      case 100: return "Continue";
      case 200: return "OK";
      case 204: return "No Content";
      case 302: return "Found";
      case 304: return "Not Modified";
      case 400: return "Bad Request";
      case 401: return "Unauthorized";
      case 403: return "Forbidden";
      case 404: return "Not Found";
      case 405: return "Method Not Allowed";
      case 413: return "Content Too Large";
      case 414: return "URI Too Long";
      case 415: return "Unsupported Media Type";
      case 431: return "Request Header Fields Too Large";
      case 500: return "Internal Server Error";
      case 503: return "Service Unavailable";
      case 505: return "HTTP Version Not Supported";
      default: return status < 300 ? "OK" : status < 400 ? "Redirect" : status < 500 ? "Client Error" : "Server Error";
    }
  }
}
