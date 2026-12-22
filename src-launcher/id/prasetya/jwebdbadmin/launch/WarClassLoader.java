package id.prasetya.jwebdbadmin.launch;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Loads the application from inside the war without unpacking it to disk: classes from WEB-INF/classes as they
 * are asked for, and the libraries of WEB-INF/lib (none by default) read into memory once at the start.
 */
final class WarClassLoader extends ClassLoader
{
  private static final String CLASSES = "WEB-INF/classes/";
  private static final String LIB = "WEB-INF/lib/";
  private static final String VERSIONS = "META-INF/versions/";

  static
  {
    registerAsParallelCapable();
  }

  private final JarFile war;
  private final Map<String, byte[]> libraries = new HashMap<>();

  WarClassLoader(File file, ClassLoader parent) throws IOException
  {
    super(parent);
    war = new JarFile(file);
    for (Enumeration<JarEntry> entries = war.entries(); entries.hasMoreElements();)
    {
      JarEntry entry = entries.nextElement();
      if (entry.getName().startsWith(LIB) && entry.getName().endsWith(".jar")) try (InputStream in = war.getInputStream(entry))
      {
        readLibrary(in);
      }
    }
  }

  // A library may carry newer variants of some classes for newer Java (META-INF/versions/<n>/): the newest this
  // Java can run wins, as it would if Java itself opened the jar
  private void readLibrary(InputStream jar) throws IOException
  {
    Map<String, byte[]> base = new HashMap<>();
    Map<Integer, Map<String, byte[]>> versions = new TreeMap<>();
    try (ZipInputStream zip = new ZipInputStream(jar))
    {
      for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry())
      {
        if (entry.isDirectory()) continue;
        String name = entry.getName();
        byte[] bytes = readAll(zip);
        int slash = name.startsWith(VERSIONS) ? name.indexOf('/', VERSIONS.length()) : -1;
        if (slash < 0)
        {
          base.put(name, bytes);
          continue;
        }
        try
        {
          versions.computeIfAbsent(Integer.parseInt(name.substring(VERSIONS.length(), slash)), k -> new HashMap<>()).put(name.substring(slash + 1), bytes);
        }
        catch (NumberFormatException e)
        {
          base.put(name, bytes);
        }
      }
    }
    boolean multiRelease = false;
    byte[] manifest = base.get("META-INF/MANIFEST.MF");
    if (manifest != null) multiRelease = "true".equalsIgnoreCase(new Manifest(new ByteArrayInputStream(manifest)).getMainAttributes().getValue("Multi-Release"));
    // "1.8" in Java 8, "11", "21" and so on after it
    String version = System.getProperty("java.specification.version");
    int java = Integer.parseInt(version.startsWith("1.") ? version.substring(2) : version);
    if (multiRelease) for (Map.Entry<Integer, Map<String, byte[]>> variant : versions.entrySet()) if (variant.getKey() <= java) base.putAll(variant.getValue());
    // The first library that has a name keeps it, as on a class path
    for (Map.Entry<String, byte[]> one : base.entrySet()) libraries.putIfAbsent(one.getKey(), one.getValue());
  }

  private static byte[] readAll(InputStream in) throws IOException
  {
    ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
    byte[] buffer = new byte[8192];
    for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) out.write(buffer, 0, n);
    return out.toByteArray();
  }

  private byte[] bytes(String name)
  {
    JarEntry entry = war.getJarEntry(CLASSES + name);
    if (entry != null && !entry.isDirectory()) try (InputStream in = war.getInputStream(entry))
    {
      return readAll(in);
    }
    catch (IOException e)
    {
      return null;
    }
    return libraries.get(name);
  }

  @Override
  protected Class<?> findClass(String name) throws ClassNotFoundException
  {
    byte[] bytes = bytes(name.replace('.', '/') + ".class");
    if (bytes == null) throw new ClassNotFoundException(name);
    int dot = name.lastIndexOf('.');
    if (dot > 0)
    {
      String packageName = name.substring(0, dot);
      synchronized (this)
      {
        if (getPackage(packageName) == null) definePackage(packageName, null, null, null, null, null, null, null);
      }
    }
    return defineClass(name, bytes, 0, bytes.length);
  }

  @Override
  protected URL findResource(String name)
  {
    final byte[] bytes = bytes(name);
    if (bytes == null) return null;
    try
    {
      return new URL("jwebdbadminwar", null, -1, "/" + name, new URLStreamHandler()
      {
        @Override
        protected URLConnection openConnection(URL url)
        {
          return new URLConnection(url)
          {
            @Override
            public void connect()
            {
            }

            @Override
            public InputStream getInputStream()
            {
              return new ByteArrayInputStream(bytes);
            }

            @Override
            public int getContentLength()
            {
              return bytes.length;
            }
          };
        }
      });
    }
    catch (IOException e)
    {
      return null;
    }
  }

  @Override
  protected Enumeration<URL> findResources(String name)
  {
    URL url = findResource(name);
    return url == null ? Collections.emptyEnumeration() : Collections.enumeration(Collections.singletonList(url));
  }
}
