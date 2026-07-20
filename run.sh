#!/bin/sh
# DBAdmin standalone runner (testing only — production deploy is build-war.sh).
# Usage: ./run.sh [port] [bind-address]
# Reads ./database.properties (or -Ddbadmin.config). JDBC driver jars go in drivers/.
set -e
cd "$(dirname "$0")"
mkdir -p out drivers
if [ -z "$(find out -name '*.class' 2>/dev/null | head -1)" ] || \
   [ -n "$(find src -name '*.java' -newer out 2>/dev/null | head -1)" ]; then
  echo "Compiling…"
  javac -d out $(find src -name '*.java')
  touch out
fi
exec java -cp "out:drivers/*" id.prasetya.jwebdbadmin.Standalone "${1:-8080}" "${2:-127.0.0.1}"
