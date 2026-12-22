package id.prasetya.jwebdbadmin.server;

import java.io.IOException;
import java.io.InputStream;

/**
 * The files of the web page, wherever they are: the war itself when it runs alone, a folder while developing.
 * Paths start with "/", as in "/index.html".
 */
interface Resources
{
  // Null when there is no such file
  InputStream open(String path) throws IOException;
  // Milliseconds, 0 when unknown
  long lastModified(String path);
}
