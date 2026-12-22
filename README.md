# Java Web Database Administrator (jWebDBAdmin)

Current source: https://github.com/peprasetya/jWebDBAdmin — this is a full
rewrite of the original 2005 project archived at
https://sourceforge.net/projects/jwebdbadmin/ (kept there for history only;
no longer maintained).

A lightweight web SQL client with zero library dependencies — plain Java,
plain HTML/CSS/JS frontend. One `DBAdmin.war` runs on its own with
`java -jar`, or deploys into Tomcat 9. Drop-in replacement for the
classic jWebDBAdmin deployment: same admin-database schema (USERS, DBLIST,
DBURL, DBUSERS, DDRIVER, FAVORITES, HISTORY), same configuration keys, same
Google OpenID login flow and `/auth` endpoint. Package: `id.prasetya.jwebdbadmin`.

## Configuration (kept OUT of the repository and the WAR)

No credentials live in the source tree or the built artifact. The
configuration file (see `database.properties.sample`) is found in this order:

1. `-Ddbadmin.config=/path/to/file` (JVM system property)
2. `$JWEBDBADMIN_CONFIG` (environment variable)
3. `jwebdbadmin.properties` in the container's config dir —
   `${catalina.base}/conf/` (Tomcat), `${jboss.server.config.dir}/` (WildFly),
   `${com.sun.aas.instanceRoot}/config/` (GlassFish/Payara), `${jetty.base}/` (Jetty)
4. `~/.jwebdbadmin.properties` (user home)
5. `./database.properties` — running on its own
6. classpath `/database.properties` — legacy bundled WAR

On first start with no configuration anywhere, the app **creates a commented
template automatically** — at `${catalina.base}/conf/jwebdbadmin.properties`
under Tomcat, or `./database.properties` on its own — then logs its location;
edit it and restart. An existing file is never touched, so upgrades (new WAR
or synced classes) keep your settings.

`openid.clientid` / `openid.secret` are **required** for login (no built-in
defaults). Behind a reverse proxy also set `openid.authpoint` to the OAuth
redirect URI registered in the Google console.

## Run on its own (no Tomcat)

```sh
./build-war.sh                     # → build/DBAdmin.war
mkdir -p ~/dbadmin/drivers         # the folder it will run in
cp build/DBAdmin.war ~/dbadmin/
cp your-jdbc-driver.jar ~/dbadmin/drivers/
cd ~/dbadmin
java -jar DBAdmin.war              # http://127.0.0.1:8080/
```

- **Options**: `--port <number>` (default 8080, or `$JWEBDBADMIN_PORT`),
  `--host <address>` (default 127.0.0.1, or `$JWEBDBADMIN_HOST`; `0.0.0.0`
  accepts other machines), `--version`, `--help`.
- **JDBC drivers**: the jars in `drivers/`, in the folder it is started in. Java
  ignores a class path given beside `-jar`. After adding a jar, restart.
- **Configuration**: found as described above. The first start without one writes
  `./database.properties`; fill it in and restart. JVM options go before `-jar`:
  `java -Ddbadmin.config=/etc/dbadmin.properties -jar DBAdmin.war`.
- **Admin database**: `schema-mysql.sql` / `schema-sqlite.sql` create the tables
  for a fresh setup. Login always goes through Google OpenID — there is no bypass
  account.
- **Address**: the page is at `/`, not `/DBAdmin/`, so the redirect URI to
  register in the Google console is `http://127.0.0.1:8080/auth`.
- **https**: the server speaks plain http, so put a proxy in front of it when
  other machines use it. The proxy should pass on `Host` and set
  `X-Forwarded-Proto: https`, or set `openid.authpoint`. In nginx:

  ```nginx
  location / {
      proxy_pass http://127.0.0.1:8080;
      proxy_set_header Host $host;
      proxy_set_header X-Forwarded-Proto $scheme;
      proxy_read_timeout 1h;       # long queries
      client_max_body_size 50m;
  }
  ```

The server is the one of [Aether.ing](https://aether.ing), without its
WebSockets: `src/…/server/`, started by the launcher in `src-launcher/`. Sessions
live in memory: they end after 30 minutes without use, and a restart logs everyone
out. While developing, `./run.sh [port] [bind-address]` compiles and runs from the
source folder without building the war.

## Deploy to Tomcat

```sh
./build-war.sh                     # → build/DBAdmin.war (no config bundled)
cp your.properties $CATALINA_BASE/conf/jwebdbadmin.properties
# drop build/DBAdmin.war into webapps/ replacing the old DBAdmin
```

Compiled with `--release 8` against `javax.servlet` (Tomcat 9 or older).
Existing data is used as-is; nothing to migrate. JDBC driver jars go in
Tomcat's `lib/`; classes listed in DDRIVER are registered at startup.

## Features

- **Login**: Google OpenID (popup, same flow/endpoint as the old app); the
  email must exist in USERS. Users are managed in Settings.
- **Databases**: DBLIST entries with shared/enabled flags; connect by picking a
  saved JDBC URL (DBURL) and a saved login (DBUSERS) or entering new ones.
- **Autocomplete** (Ctrl+Space or just type): SQL keywords, functions, tables
  after FROM/JOIN/INTO/UPDATE, columns with alias resolution (`a.` lists that
  table's columns), and full query templates on the first word of a statement.
- **Editable results**: single-table SELECTs that include the primary key can
  be edited by double-clicking a cell (Enter saves, Esc cancels, literal
  `NULL` sets null).
- **Favorites** per user+database with `{{name}}` parameters rendered as input
  fields — share a favorite and coworkers just fill the boxes and Run.
- **History** per user+database with the old EXECCOUNT dedupe.
- **CSV download**: the grid shows at most `maxrows` (default 1000) rows, but
  ⬇ CSV streams **every row** as `<database>.csv` for analysis in Excel.
- **AI assistant** (✨): any OpenAI-compatible `/chat/completions` endpoint
  (`ai.url`, `ai.key`, `ai.model`; e.g. Ollama). Replies **stream live over
  SSE** — tokens, reasoning, and each automatic tool run appear as they
  happen. A reasoning-effort selector (none/low/medium/high) sits next to the
  input. The system prompt includes the schema (tables, columns, PKs,
  indexes), the editor SQL, and the current result as CSV. Read-only
  statements run automatically through a tool; data-modifying SQL is never
  executed — it becomes a "Send to SQL editor" suggestion button.
- **Destructive guard**: DELETE/DROP/TRUNCATE (also inside `WITH` and MySQL
  `/*! */` comments) blocked unless `allowDestructiveQuery=true` —
  config-only, enforced server-side. It guards against slips, not against a
  user who means harm: UPDATE and ALTER still run.
- **Query timeouts**: `querytimeout=` (seconds, default 0 = none) for queries,
  exports and row edits; the AI's own queries stop after `ai.querytimeout=`
  (default 30).
- **Scripts**: statements are split per database: Postgres `$$` bodies and
  `E''` strings, MySQL `#` comments and backslash escapes stay intact. A
  procedure that returns several result sets shows all of them.
- **Administrators** (USERS.ISADMIN, added automatically to an existing
  database) manage users, admins and JDBC drivers in Settings. On a fresh
  install the first Google account to log in is registered as admin, so log in
  yourself right after installing; on an upgraded database the earliest user in
  HISTORY becomes admin. If the admin database user may not add the column, the
  app still works without admin rights and the page shows the ALTER TABLE to run.
- **JDBC URL guard**: users can't open the admin database, file-based drivers
  (sqlite/h2/hsqldb/derby) or known driver options that load classes or local
  files. That list can't know every option of every driver, so on a shared
  server set `jdbc.allow=` (comma-separated URL prefixes, e.g. your database
  hosts) to allow only the servers you mean.
- **Saved passwords encrypted** (AES-GCM) in DBUSERS with a key from
  `passwordkey=` (or derived from `openid.secret`); old plaintext rows are
  encrypted the next time they are used.
- Multiple statements separated by `;`, run-selection, Ctrl+Enter.
- Light/dark follows the OS automatically; dark mode is neutral black/gray.
- Responsive: works on mobile (slide-out sidebar).

## Compatibility notes

- **Java**: 8 or newer, on its own and in a container.
- **Servlet containers**: any `javax.servlet` container running Java 8+ —
  Tomcat 7/8/9, Jetty 9/10, GlassFish 4/5, Payara 5, WildFly ≤ 26, WebSphere
  Liberty (javaee features). It does **not** run on `jakarta.*` containers
  (Tomcat 10+, Jetty 11+, GlassFish 6+) without a namespace migration —
  though Tomcat 10.1's legacy mode can auto-convert javax WARs dropped into
  `webapps-javaee/`.
- Works with MariaDB 10 even under the old MySQL Connector/J 5.1: the app
  never calls `Statement.setMaxRows` (old drivers translate it into
  `SET SQL_SELECT_LIMIT=…`, which MariaDB rejects and which then poisons the
  connection with `…=DEFAULT` resets). The display limit is applied while
  reading, and MySQL-protocol results stream row-by-row.

## License

MIT — see [LICENSE](LICENSE).
