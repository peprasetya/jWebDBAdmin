package id.prasetya.jwebdbadmin.launch;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What  java -jar DBAdmin.war  starts. A war keeps its classes in WEB-INF/classes, where Java does not look:
 * this class, at the top of the war, makes them loadable and hands over to id.prasetya.jwebdbadmin.server.Main.
 * Inside a servlet container it is never used.
 */
public class Launcher
{
  public static void main(String[] args) throws Exception
  {
    File war = new File(Launcher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    // Java's own classes, then the JDBC drivers, then the war: as Tomcat has them, with the drivers in its lib/
    ClassLoader java = ClassLoader.getSystemClassLoader().getParent();
    ClassLoader loader = new WarClassLoader(war, new URLClassLoader(drivers(), java));
    // DriverManager and ServiceLoader look here for drivers
    Thread.currentThread().setContextClassLoader(loader);
    try
    {
      loader.loadClass("id.prasetya.jwebdbadmin.server.Main").getMethod("run", File.class, String[].class).invoke(null, war, args);
    }
    catch (InvocationTargetException e)
    {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      System.err.println("jWebDBAdmin did not start: " + cause);
      cause.printStackTrace();
      System.exit(1);
    }
  }

  // The jars in drivers/, in the folder the program is started in: -jar makes Java ignore a class path
  private static URL[] drivers() throws Exception
  {
    List<URL> jars = new ArrayList<>();
    File[] found = new File("drivers").listFiles();
    if (found != null)
    {
      Arrays.sort(found);
      for (File file : found) if (file.isFile() && file.getName().toLowerCase().endsWith(".jar")) jars.add(file.toURI().toURL());
    }
    return jars.toArray(new URL[0]);
  }
}
