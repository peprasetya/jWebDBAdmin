package id.prasetya.jwebdbadmin.server;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.util.jar.Manifest;

import id.prasetya.jwebdbadmin.Config;

/**
 * jWebDBAdmin without a servlet container:  java -jar DBAdmin.war [--port 8080] [--host 127.0.0.1]
 * The launcher at the top of the war calls run with the war; from classes in a folder (run.sh), main needs --webapp.
 */
public class Main
{
  private static final String USAGE =
    "jWebDBAdmin, a web SQL client\n" +
    "  java -jar DBAdmin.war [--port <number>] [--host <address>]\n\n" +
    "  --port     the port to listen on (default 8080, or JWEBDBADMIN_PORT)\n" +
    "  --host     the address to listen on (default 127.0.0.1, or JWEBDBADMIN_HOST); 0.0.0.0 accepts other machines\n" +
    "  --webapp   a folder with the web page's files, when not started from the war\n" +
    "  --version  which build this is\n\n" +
    "JDBC driver jars go in drivers/, in the folder the program is started in. The configuration is\n" +
    "database.properties in that folder, or one of the other places named in the README.\n" +
    "The server speaks plain http: for https, and for signing in from other machines, put a proxy in front of it.\n" +
    "The same DBAdmin.war also deploys into Tomcat 9.";

  public static void main(String[] args) throws Exception
  {
    run(null, args);
  }

  public static void run(File war, String[] args) throws Exception
  {
    String host = System.getenv("JWEBDBADMIN_HOST") != null ? System.getenv("JWEBDBADMIN_HOST") : "127.0.0.1";
    String port = System.getenv("JWEBDBADMIN_PORT") != null ? System.getenv("JWEBDBADMIN_PORT") : "8080";
    File webapp = null;
    for (int i = 0; i < args.length; i++)
    {
      String option = args[i];
      if (option.equals("--help") || option.equals("-h")) exit(0, USAGE);
      else if (option.equals("--version")) exit(0, "jWebDBAdmin " + version(war));
      else if (i + 1 >= args.length) exit(2, "Option " + option + " is not understood.\n\n" + USAGE);
      else if (option.equals("--port")) port = args[++i];
      else if (option.equals("--host")) host = args[++i];
      else if (option.equals("--webapp")) webapp = new File(args[++i]);
      else exit(2, "Option " + option + " is not understood.\n\n" + USAGE);
    }
    int portNumber = -1;
    try
    {
      portNumber = Integer.parseInt(port.trim());
    }
    catch (NumberFormatException e)
    {
      // Said below
    }
    if (portNumber < 0 || portNumber > 65535) exit(2, "The port must be a number from 0 to 65535, not \"" + port + "\".");
    Resources resources = null;
    if (webapp != null)
    {
      if (!new File(webapp, "index.html").isFile()) exit(2, "No web page in " + webapp.getAbsolutePath() + " (it has no index.html).");
      resources = new FolderResources(webapp);
    }
    else if (war != null && war.isFile()) resources = new WarResources(war);
    else if (war != null && war.isDirectory()) resources = new FolderResources(war);
    else exit(2, "Start with  java -jar DBAdmin.war , or name the web page's folder with --webapp.");

    HttpServer server = null;
    try
    {
      // The port first: when it is taken, nothing else has been started yet
      server = new HttpServer(host, portNumber, resources);
    }
    catch (BindException e)
    {
      exit(1, "Cannot listen on " + host + ":" + portNumber + " (" + e.getMessage() + "). Is another program using the port? Choose another with --port.");
    }
    catch (IOException e)
    {
      exit(1, "Cannot listen on " + host + ":" + portNumber + ": " + e.getMessage());
    }
    // Read now and not at the first request: a first start leaves a template to fill in
    Config.props();
    Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "jwebdbadmin-shutdown"));
    server.start();
    System.out.println("jWebDBAdmin is running at http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + server.port() + "/  (started in " + new File("").getAbsolutePath() + ")");
  }

  private static String version(File war) throws IOException
  {
    if (war == null || !war.isFile()) return "(not started from the war)";
    try (InputStream in = new WarResources(war).open("/META-INF/MANIFEST.MF"))
    {
      return new Manifest(in).getMainAttributes().getValue("Implementation-Version");
    }
  }

  private static void exit(int code, String message)
  {
    (code == 0 ? System.out : System.err).println(message);
    System.exit(code);
  }
}
