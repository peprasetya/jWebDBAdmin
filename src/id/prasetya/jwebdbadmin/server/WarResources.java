package id.prasetya.jwebdbadmin.server;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** The web page's files read straight from DBAdmin.war: nothing is unpacked. */
class WarResources implements Resources
{
  private final JarFile war;

  WarResources(File file) throws IOException
  {
    this.war = new JarFile(file);
  }

  private JarEntry entry(String path)
  {
    JarEntry entry = war.getJarEntry(path.startsWith("/") ? path.substring(1) : path);
    return entry == null || entry.isDirectory() ? null : entry;
  }

  @Override
  public InputStream open(String path) throws IOException
  {
    JarEntry entry = entry(path);
    return entry == null ? null : war.getInputStream(entry);
  }

  @Override
  public long lastModified(String path)
  {
    JarEntry entry = entry(path);
    return entry == null ? 0 : Math.max(0, entry.getTime());
  }
}
