#!/bin/sh
# Build DBAdmin.war for Tomcat 9 (javax.servlet, Java 8 bytecode).
# Usage: ./build-war.sh [path/to/database.properties]
# If a properties file is given it is bundled at WEB-INF/classes/database.properties
# (same location the old deploy used). Without it, the WAR expects the file to be
# added later or -Ddbadmin.config to point at one.
set -e
cd "$(dirname "$0")"
SERVLET_JAR="${SERVLET_JAR:-war/lib/servlet-api-3.1.jar}"
if [ ! -f "$SERVLET_JAR" ]; then
  echo "servlet-api jar not found: $SERVLET_JAR (set SERVLET_JAR=/path/to/servlet-api.jar)" >&2
  exit 1
fi
rm -rf build
mkdir -p build/classes
javac --release 8 -cp "$SERVLET_JAR" -d build/classes $(find src src-war -name '*.java')
mkdir -p build/war/WEB-INF/classes
cp -R web/. build/war/
cp war/web.xml build/war/WEB-INF/
cp -R build/classes/. build/war/WEB-INF/classes/
if [ -n "$1" ] && [ -f "$1" ]; then
  cp "$1" build/war/WEB-INF/classes/database.properties
  echo "Bundled $1"
fi
(cd build/war && jar -cf ../DBAdmin.war .)
echo "Built build/DBAdmin.war"
