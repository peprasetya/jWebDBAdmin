package id.prasetya.jwebdbadmin.server;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/** The web page's files in a folder (web/ while developing, or an unpacked war). */
class FolderResources implements Resources
{
  private final File root;

  FolderResources(File root)
  {
    this.root = root;
  }

  // Never a file outside the folder, whatever the path says: checked on the real location, links followed
  private File file(String path)
  {
    File file = new File(root, path.replace('/', File.separatorChar));
    try
    {
      String inside = root.getCanonicalPath();
      String real = file.getCanonicalPath();
      if (real.equals(inside) || real.startsWith(inside + File.separator)) return file;
    }
    catch (IOException e)
    {
      // Not resolvable: not served
    }
    return null;
  }

  @Override
  public InputStream open(String path) throws IOException
  {
    File file = file(path);
    return file != null && file.isFile() ? new FileInputStream(file) : null;
  }

  @Override
  public long lastModified(String path)
  {
    File file = file(path);
    return file == null ? 0 : file.lastModified();
  }
}
