#!/bin/sh
# Build DBAdmin.war (javax.servlet, Java 8 bytecode). The one war runs on its own with
#   java -jar build/DBAdmin.war
# and deploys into Tomcat 9.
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
javac --release 8 -encoding UTF-8 -cp "$SERVLET_JAR" -d build/classes $(find src src-war -name '*.java')
mkdir -p build/war/WEB-INF/classes
cp -R web/. build/war/
cp war/web.xml build/war/WEB-INF/
cp -R build/classes/. build/war/WEB-INF/classes/
# The launcher goes to the top of the war: it is what  java -jar DBAdmin.war  starts
javac --release 8 -encoding UTF-8 -d build/war $(find src-launcher -name '*.java')
if [ -n "$1" ] && [ -f "$1" ]; then
  cp "$1" build/war/WEB-INF/classes/database.properties
  echo "Bundled $1"
fi
VERSION="$(git describe --tags --always --dirty 2>/dev/null || echo unknown)"
cat > build/MANIFEST.MF <<MANIFEST
Manifest-Version: 1.0
Implementation-Title: jWebDBAdmin
Implementation-Version: $VERSION
Main-Class: id.prasetya.jwebdbadmin.launch.Launcher
MANIFEST
(cd build/war && jar -cfm ../DBAdmin.war ../MANIFEST.MF .)
echo "Built build/DBAdmin.war ($VERSION)"
