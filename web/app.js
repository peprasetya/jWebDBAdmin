'use strict';

/* ================= helpers / state ================= */

const $ = s => document.querySelector(s);
const el = (tag, cls, text) => {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
};

/* Context-path aware URL builder: works at root and at /DBAdmin-style contexts. */
const context = window.location.pathname.split('/')[1] || '';
const prefix = context && context !== 'index.html' ? '/' + context : '';
const appUrl = path => prefix + '/' + path.replace(/^\/+/, '');

let state = { auth: false, user: '', forbidDestructive: true, databases: [] };
let meta = null;            // schema of the active database
let favorites = [];
let history = [];
let currentDb = localStorage.getItem('dbadmin.db') || '';

const JSON_HDR = { 'Content-Type': 'application/json' };

async function api(path, body) {
  const r = await fetch(appUrl(path), body ? { method: 'POST', headers: JSON_HDR, body: JSON.stringify(body) } : {});
  let j;
  try { j = await r.json(); } catch (e) { throw new Error('Server error (' + r.status + ')'); }
  if (j && j.error) throw new Error(j.error);
  return j;
}

function status(msg, kind) {
  const s = $('#status');
  s.textContent = msg || '';
  s.className = kind || '';
}

function db(id) { return state.databases.find(d => d.id === id) || null; }

/* ================= login ================= */

function showLogin(show) {
  $('#loginView').hidden = !show;
  $('#appView').hidden = show;
}

$('#googleBtn').onclick = () => {
  $('#loginMsg').textContent = '';
  window.open(appUrl('auth?provider=G'), 'dbadminlogin', 'width=500,height=640');
};

window.addEventListener('message', async ev => {
  if (ev.origin !== window.location.origin) return;
  const data = String(ev.data || '');
  if (data === 'check') {
    await init();
  } else if (data.startsWith('error:')) {
    $('#loginMsg').textContent = 'account ' + data.slice(6);
  }
});

$('#logoutBtn').onclick = async () => {
  try { await api('api/logout', {}); } catch (e) {}
  location.reload();
};

/* ================= sidebar (mobile) ================= */

$('#menuBtn').onclick = () => {
  $('#sidebar').classList.toggle('open');
  $('#backdrop').classList.toggle('show', $('#sidebar').classList.contains('open'));
};
$('#backdrop').onclick = closeSidebar;
function closeSidebar() {
  $('#sidebar').classList.remove('open');
  $('#backdrop').classList.remove('show');
}

/* ================= databases ================= */

function renderDatabases() {
  const sel = $('#dbSelect');
  sel.innerHTML = '<option value="">— no database —</option>';
  const list = $('#dbList');
  list.innerHTML = '';
  for (const d of state.databases) {
    const opt = el('option', '', d.id + (d.description ? ' — ' + d.description : ''));
    opt.value = d.id;
    sel.appendChild(opt);

    const li = el('li', d.id === currentDb ? 'active' : '');
    li.appendChild(el('span', 'ic', d.connected ? '●' : '○'));
    const wrap = el('span', 'grow');
    wrap.appendChild(el('span', '', d.id));
    if (d.description) wrap.appendChild(el('span', 'sub', ' ' + d.description));
    li.appendChild(wrap);
    if (d.mine) {
      const edit = el('button', 'rowbtn', '✎');
      edit.title = 'Edit';
      edit.onclick = ev => { ev.stopPropagation(); openDbDialog(d); };
      li.appendChild(edit);
    }
    li.onclick = () => activateDb(d.id);
    list.appendChild(li);
  }
  if (!state.databases.length) list.appendChild(el('li', 'empty', 'No databases yet — click +'));
  sel.value = currentDb;
}

async function activateDb(id) {
  currentDb = id;
  localStorage.setItem('dbadmin.db', id);
  renderDatabases();
  meta = null;
  favorites = [];
  history = [];
  renderTables();
  renderFavorites();
  renderHistory();
  $('#connDot').className = 'dot';
  if (!id) return;
  const d = db(id);
  if (d && d.connected) {
    await afterConnect();
  } else if (d) {
    openConnDialog(d);
  }
}

async function afterConnect() {
  await Promise.all([loadMetadata(), loadFavorites(), loadHistory()]);
  closeSidebar();
  applyLink();
}

async function loadMetadata() {
  if (!currentDb) return;
  try {
    status('Loading schema…');
    meta = await api('api/metadata?db=' + encodeURIComponent(currentDb));
    $('#connDot').className = 'dot ok';
    $('#connDot').title = meta.product || 'Connected';
    status(meta.tables.length + ' tables — ' + (meta.product || ''));
  } catch (e) {
    meta = null;
    $('#connDot').className = 'dot err';
    $('#connDot').title = e.message;
    status(e.message, 'err');
  }
  renderTables();
}

$('#dbSelect').onchange = e => activateDb(e.target.value);
$('#refreshMetaBtn').onclick = loadMetadata;

/* database add/edit dialog */
function openDbDialog(d) {
  $('#dbDlgTitle').textContent = d ? 'Edit database' : 'New database';
  $('#dId').value = d ? d.id : '';
  $('#dId').disabled = !!d;
  $('#dDesc').value = d ? (d.description || '') : '';
  $('#dShared').checked = d ? !!d.shared : true;
  $('#dEnabledLine').hidden = !d;
  $('#dEnabled').checked = d ? !!d.enabled : true;
  $('#dDeleteBtn').hidden = !d;
  $('#dbDialog').showModal();
}
$('#addDbBtn').onclick = () => openDbDialog(null);
$('#dCancelBtn').onclick = () => $('#dbDialog').close();
$('#dSaveBtn').onclick = async () => {
  try {
    const body = {
      id: $('#dId').value.trim(),
      description: $('#dDesc').value.trim(),
      shared: $('#dShared').checked
    };
    if (!$('#dEnabledLine').hidden) body.enabled = $('#dEnabled').checked;
    await api('api/db/save', body);
    $('#dbDialog').close();
    await loadState();
  } catch (e) { alert(e.message); }
};
$('#dDeleteBtn').onclick = async () => {
  if (!confirm('Delete database entry "' + $('#dId').value + '"? (favorites/history stay in the admin DB)')) return;
  try {
    await api('api/db/delete', { id: $('#dId').value });
    $('#dbDialog').close();
    if (currentDb === $('#dId').value) currentDb = '';
    await loadState();
  } catch (e) { alert(e.message); }
};

/* connect dialog */
const NEW = '::new::';
let connTarget = null;

function openConnDialog(d) {
  connTarget = d;
  $('#connDlgTitle').textContent = 'Connect to ' + d.id;
  const us = $('#cUrlSel');
  us.innerHTML = '';
  for (const u of d.urls) {
    const o = el('option', '', u.url);
    o.value = u.url;
    us.appendChild(o);
  }
  const on = el('option', '', '— new URL… —');
  on.value = NEW;
  us.appendChild(on);
  us.value = d.urls.length ? d.urls[0].url : NEW;

  const ls = $('#cLoginSel');
  ls.innerHTML = '';
  for (const l of d.logins) {
    const o = el('option', '', l);
    o.value = l;
    ls.appendChild(o);
  }
  const ln = el('option', '', '— new login… —');
  ln.value = NEW;
  ls.appendChild(ln);
  ls.value = d.logins.length ? d.logins[0] : NEW;

  $('#cNewUrl').value = '';
  $('#cNewLogin').value = '';
  $('#cNewPassword').value = '';
  $('#connMsg').textContent = '';
  $('#connMsg').className = 'testmsg';
  syncConnDialog();
  $('#connDialog').showModal();
}
function syncConnDialog() {
  $('#cNewUrlLine').hidden = $('#cUrlSel').value !== NEW;
  $('#cNewLoginLines').hidden = $('#cLoginSel').value !== NEW;
}
$('#cUrlSel').onchange = syncConnDialog;
$('#cLoginSel').onchange = syncConnDialog;
$('#cCancelBtn').onclick = () => $('#connDialog').close();
$('#cConnectBtn').onclick = async () => {
  const m = $('#connMsg');
  m.textContent = 'Connecting…';
  m.className = 'testmsg';
  const body = { databaseId: connTarget.id };
  if ($('#cUrlSel').value === NEW) body.newUrl = $('#cNewUrl').value.trim();
  else body.url = $('#cUrlSel').value;
  if ($('#cLoginSel').value === NEW) {
    body.newLogin = $('#cNewLogin').value.trim();
    body.newPassword = $('#cNewPassword').value;
  } else {
    body.login = $('#cLoginSel').value;
  }
  try {
    const r = await api('api/db/connect', body);
    $('#connDialog').close();
    status(r.message + ' — ' + r.product, 'ok');
    await loadState();
    await afterConnect();
  } catch (e) {
    m.textContent = '✗ ' + e.message;
    m.className = 'testmsg err';
  }
};

/* ================= deep links ================= */
/* Sidebar rows are real <a href> elements, so ⌘/Ctrl+click, middle-click and
   "Open link in new tab" work like they did in the original JSP app. The target
   is kept in the URL fragment: it is never sent to the server (no SQL in access
   logs) and the new tab reads it on startup. */

let pendingLink = null;

function linkTo(params) {
  const p = new URLSearchParams();
  if (currentDb) p.set('db', currentDb);
  for (const k in params) if (params[k]) p.set(k, params[k]);
  return location.pathname + '#' + p.toString();
}

function readLink() {
  const p = new URLSearchParams(location.hash.replace(/^#/, ''));
  const l = {};
  for (const k of ['db', 'fav', 'table', 'sql']) if (p.get(k)) l[k] = p.get(k);
  return Object.keys(l).length ? l : null;
}

/** A link that stays in the SPA on a plain click and opens a tab on ⌘/Ctrl+click. */
function linkRow(href, activate, cls) {
  const a = el('a', 'rowlink ' + (cls || 'rowmain'));
  a.href = href;
  a.onclick = ev => {
    ev.stopPropagation();
    if (ev.button !== 0 || ev.metaKey || ev.ctrlKey || ev.shiftKey || ev.altKey) return;
    ev.preventDefault();
    window.history.replaceState(null, '', href);   // keep the address bar shareable
    activate();
  };
  return a;
}

/** Open whatever the URL fragment pointed at (called once the database is ready). */
function applyLink() {
  const l = pendingLink;
  if (!l) return;
  pendingLink = null;
  if (l.fav) {
    const f = favorites.find(x => x.id === l.fav);
    if (f) loadFavorite(f);
    else status('Favorite not found — it may have been deleted', 'err');
  } else if (l.table) {
    // Run only a table the schema really has: a crafted link (#table=x;UPDATE ...)
    // must never execute SQL by itself.
    const t = meta && meta.tables.find(x => x.name === l.table);
    $('#sql').value = 'SELECT * FROM ' + (t ? sqlName(t.name) : l.table);
    onEditorChanged();
    if (t) runQuery();
    else status('Table not found — review the query and press Run', 'err');
  } else if (l.sql) {
    $('#sql').value = l.sql;
    onEditorChanged();
    closeSidebar();
    const firstParam = $('#paramInputs input');
    (firstParam || $('#sql')).focus();
  }
}

/* Editing the fragment in the address bar (or Back/Forward) does not reload the
   page, so open the new target here. replaceState() never fires this event. */
window.addEventListener('hashchange', () => {
  const l = readLink();
  if (!l) return;
  pendingLink = l;
  if (l.db && l.db !== currentDb) activateDb(l.db);   // → afterConnect() → applyLink()
  else applyLink();
});

/* ================= tables sidebar ================= */

/** A table name as SQL: quoted when it has odd characters, capitals or is a common keyword. */
const SQL_WORDS = new Set(['order', 'group', 'user', 'select', 'table', 'from', 'where', 'key', 'index',
  'desc', 'limit', 'values', 'check', 'column', 'default', 'grant', 'references', 'union', 'join', 'all']);
function sqlName(name) {
  const q = (meta && meta.quote) || '"';
  const plain = /^[A-Za-z_][A-Za-z0-9_]*$/.test(name) && !SQL_WORDS.has(name.toLowerCase())
    && (q === '`' || name === name.toLowerCase()
        || (name === name.toUpperCase() && !/^PostgreSQL/i.test((meta && meta.product) || '')));
  if (plain) return name;
  const close = q === '[' ? ']' : q;
  return q + name.split(close).join(close + close) + close;
}

const expandedTables = new Set();

function renderTables() {
  const list = $('#tableList');
  list.innerHTML = '';
  if (!meta) {
    list.appendChild(el('li', 'empty', currentDb ? 'Not connected' : 'Select a database'));
    return;
  }
  const filter = $('#tableFilter').value.trim().toLowerCase();
  for (const t of meta.tables) {
    if (filter && !t.name.toLowerCase().includes(filter)) continue;
    const li = el('li');
    li.appendChild(el('span', 'ic', t.type === 'VIEW' ? '◇' : '▦'));
    li.appendChild(el('span', 'grow', t.name));
    const sel = linkRow(linkTo({ table: t.name }), () => {
      $('#sql').value = 'SELECT * FROM ' + sqlName(t.name);
      onEditorChanged();
      runQuery();
    }, 'rowbtn');
    sel.textContent = '▶';
    sel.title = 'SELECT * FROM ' + sqlName(t.name) + '   (⌘/Ctrl+click = new tab)';
    li.appendChild(sel);
    li.onclick = () => {
      expandedTables.has(t.name) ? expandedTables.delete(t.name) : expandedTables.add(t.name);
      renderTables();
    };
    list.appendChild(li);
    if (expandedTables.has(t.name)) {
      const cols = el('ul', 'cols');
      for (const c of t.columns) {
        const cl = el('li');
        cl.appendChild(el('b', '', c.name));
        cl.appendChild(document.createTextNode('  ' + c.type));
        cl.title = 'Insert column name';
        cl.onclick = ev => { ev.stopPropagation(); insertAtCursor(c.name); };
        cols.appendChild(cl);
      }
      list.appendChild(cols);
    }
  }
  if (!list.children.length) list.appendChild(el('li', 'empty', 'No tables match'));
}
$('#tableFilter').oninput = renderTables;

function insertAtCursor(text) {
  const ta = $('#sql');
  const s = ta.selectionStart, e = ta.selectionEnd;
  ta.value = ta.value.slice(0, s) + text + ta.value.slice(e);
  ta.selectionStart = ta.selectionEnd = s + text.length;
  ta.focus();
  onEditorChanged();
}

/* ================= favorites ================= */

async function loadFavorites() {
  if (!currentDb) { favorites = []; renderFavorites(); return; }
  try {
    favorites = (await api('api/favorites?db=' + encodeURIComponent(currentDb))).favorites;
  } catch (e) { favorites = []; }
  renderFavorites();
}

function renderFavorites() {
  const list = $('#favList');
  list.innerHTML = '';
  for (const f of favorites) {
    const li = el('li');
    const a = linkRow(linkTo({ fav: f.id }), () => loadFavorite(f));
    a.appendChild(el('span', 'ic', '★'));
    a.appendChild(el('span', 'grow', f.description || f.id));
    a.title = f.sql + '\n\n⌘/Ctrl+click = new tab';
    li.appendChild(a);
    const edit = el('button', 'rowbtn', '✎');
    edit.title = 'Edit';
    edit.onclick = ev => { ev.stopPropagation(); openFavDialog(f); };
    li.appendChild(edit);
    list.appendChild(li);
  }
  if (!favorites.length)
    list.appendChild(el('li', 'empty', currentDb
      ? 'Write a query, then ☆ Favorite. Use {{name}} for parameters.'
      : 'Select a database'));
}

function loadFavorite(f) {
  $('#sql').value = f.sql;
  onEditorChanged();
  closeSidebar();
  const firstParam = $('#paramInputs input');
  if (firstParam) firstParam.focus();
  else $('#sql').focus();
  status('Loaded favorite "' + (f.description || f.id) + '"');
}

function openFavDialog(f) {
  $('#favDlgTitle').textContent = f ? 'Edit favorite' : 'Save favorite';
  $('#fId').value = f ? f.id : '';
  $('#fName').value = f ? (f.description || '') : '';
  $('#fSql').value = f ? f.sql : $('#sql').value;
  $('#fDeleteBtn').hidden = !f;
  $('#favDialog').showModal();
}
$('#saveFavBtn').onclick = () => {
  if (!currentDb) { status('Select a database first', 'err'); return; }
  if (!$('#sql').value.trim()) { status('Nothing to save — the editor is empty', 'err'); return; }
  openFavDialog(null);
};
$('#fCancelBtn').onclick = () => $('#favDialog').close();
$('#fSaveBtn').onclick = async () => {
  try {
    await api('api/favorite/save', {
      id: $('#fId').value, databaseId: currentDb,
      description: $('#fName').value.trim(), sql: $('#fSql').value
    });
    $('#favDialog').close();
    await loadFavorites();
  } catch (e) { alert(e.message); }
};
$('#fDeleteBtn').onclick = async () => {
  if (!confirm('Delete this favorite?')) return;
  await api('api/favorite/delete', { id: $('#fId').value, databaseId: currentDb });
  $('#favDialog').close();
  await loadFavorites();
};

/* ================= history ================= */

async function loadHistory() {
  if (!currentDb) { history = []; renderHistory(); return; }
  try {
    history = (await api('api/history?db=' + encodeURIComponent(currentDb))).history;
  } catch (e) { history = []; }
  renderHistory();
}

function renderHistory() {
  const list = $('#histList');
  list.innerHTML = '';
  for (const h of history.slice(0, 30)) {
    const li = el('li');
    const a = linkRow(linkTo({ sql: h.sql }), () => {
      $('#sql').value = h.sql;
      onEditorChanged();
      closeSidebar();
      $('#sql').focus();
    });
    const wrap = el('span', 'grow');
    wrap.appendChild(el('span', 'histSql', h.sql));
    wrap.appendChild(el('span', 'sub', h.count + '× · ' + new Date(h.lastExec).toLocaleString()));
    a.appendChild(wrap);
    a.title = h.sql + '\n\n⌘/Ctrl+click = new tab';
    li.appendChild(a);
    list.appendChild(li);
  }
  if (!history.length)
    list.appendChild(el('li', 'empty', currentDb ? 'No queries yet' : 'Select a database'));
}

/* ================= parameters ({{name}}) ================= */

let paramValues = {};

function scanParams() {
  const names = [...new Set(
    [...$('#sql').value.matchAll(/\{\{\s*([\w][\w .-]*?)\s*\}\}/g)].map(m => m[1])
  )];
  const panel = $('#paramsPanel');
  const box = $('#paramInputs');
  if (!names.length) { panel.hidden = true; box.innerHTML = ''; return; }
  panel.hidden = false;
  const existing = {};
  box.querySelectorAll('input').forEach(i => existing[i.dataset.name] = i.value);
  box.innerHTML = '';
  for (const n of names) {
    const lab = el('label', '', n);
    const inp = el('input');
    inp.dataset.name = n;
    inp.value = existing[n] ?? paramValues[n] ?? '';
    inp.placeholder = 'value…';
    inp.oninput = () => { paramValues[n] = inp.value; };
    inp.onkeydown = e => { if ((e.key || e.code).startsWith('Enter') || e.code === 'NumpadEnter') { e.preventDefault(); runQuery(); } };
    lab.appendChild(inp);
    box.appendChild(lab);
  }
}

function substituteParams(sql) {
  return sql.replace(/\{\{\s*([\w][\w .-]*?)\s*\}\}/g, (_, n) => {
    const inp = $('#paramInputs input[data-name="' + CSS.escape(n) + '"]');
    return inp ? inp.value : '';
  });
}

/* ================= autocomplete ================= */

const KEYWORDS = ('SELECT FROM WHERE AND OR NOT NULL IS IN LIKE BETWEEN ORDER BY GROUP HAVING LIMIT OFFSET ' +
  'INSERT INTO VALUES UPDATE SET DELETE JOIN INNER LEFT RIGHT FULL OUTER CROSS ON AS DISTINCT UNION ALL ' +
  'EXISTS CASE WHEN THEN ELSE END CREATE TABLE ALTER DROP TRUNCATE INDEX VIEW PRIMARY KEY FOREIGN REFERENCES ' +
  'DEFAULT CONSTRAINT UNIQUE CHECK ASC DESC USING WITH RECURSIVE DESCRIBE SHOW EXPLAIN COMMIT ROLLBACK BEGIN ' +
  'TRANSACTION ADD COLUMN RENAME TO IF ANY SOME INTERSECT EXCEPT FETCH FIRST NEXT ROWS ONLY TOP').split(' ');

const FUNCTIONS = ('COUNT SUM AVG MIN MAX ABS ROUND FLOOR CEIL CEILING MOD POWER SQRT UPPER LOWER LENGTH ' +
  'CHAR_LENGTH TRIM LTRIM RTRIM SUBSTRING SUBSTR REPLACE CONCAT COALESCE NULLIF IFNULL LEAST GREATEST NOW ' +
  'CURRENT_DATE CURRENT_TIME CURRENT_TIMESTAMP CURDATE CURTIME DATE_ADD DATE_SUB DATEDIFF DATE_FORMAT EXTRACT ' +
  'YEAR MONTH DAY HOUR MINUTE SECOND CAST CONVERT ROW_NUMBER RANK DENSE_RANK OVER PARTITION GROUP_CONCAT ' +
  'STRING_AGG IF LPAD RPAD INSTR POSITION LOCATE REVERSE SIGN EXP LN LOG RANDOM RAND').split(' ');

/* Templates offered for the first word of an empty statement.
   cursor = caret position within the inserted text (at the [Table] slot). */
const TEMPLATES = [
  { label: 'SELECT', text: 'Select * From  Where ', cursor: 14 },
  { label: 'UPDATE', text: 'Update  Set  Where ', cursor: 7 },
  { label: 'INSERT', text: 'Insert Into  () Values ()', cursor: 12 },
  { label: 'DELETE', text: 'Delete From  Where ', cursor: 12 }
];

const ac = { open: false, items: [], sel: 0, partial: '' };

function metaTable(name) {
  if (!meta) return null;
  const n = name.toLowerCase().replace(/^.*\./, '');
  return meta.tables.find(t => t.name.toLowerCase() === n) || null;
}

function unq(s) { return s.replace(/^[`"]|[`"]$/g, ''); }

/* Extract {table, alias} pairs from a statement. */
function tableRefs(stmt) {
  const refs = [];
  const stopRe = /\b(where|group|order|having|limit|offset|on|set|values|select|union|join|inner|left|right|full|cross|natural|straight_join|using|returning)\b/i;
  const re = /\b(from|update|into|join)\s+/gi;
  let m;
  while ((m = re.exec(stmt))) {
    let rest = stmt.slice(re.lastIndex);
    const stop = rest.match(stopRe);
    if (stop) rest = rest.slice(0, stop.index);
    const kw = m[1].toLowerCase();
    if (kw !== 'from') rest = rest.split('(')[0];
    const items = kw === 'from' ? rest.split(',') : [rest];
    for (const it of items) {
      const parts = it.trim().split(/\s+/);
      if (!parts[0] || parts[0].startsWith('(')) continue;
      const table = unq(parts[0]);
      let alias = null;
      if (parts[1] && /^as$/i.test(parts[1])) alias = parts[2];
      else if (parts[1]) alias = parts[1];
      if (alias && !/^[A-Za-z_]\w*$/.test(alias)) alias = null;
      refs.push({ table, alias: alias ? unq(alias) : null });
    }
  }
  return refs;
}

function currentStatement(text, pos) {
  let start = 0;
  for (let i = 0; i < pos; i++) if (text[i] === ';') start = i + 1;
  let end = text.indexOf(';', pos);
  if (end < 0) end = text.length;
  return text.slice(start, end);
}

function lastClause(pre) {
  const m = [...pre.matchAll(/\b(select|from|where|set|values|group|order|having|on|limit|join|update|into)\b/gi)];
  return m.length ? m[m.length - 1][1].toLowerCase() : '';
}

function buildSuggestions(forced) {
  const ta = $('#sql');
  const pos = ta.selectionStart;
  const text = ta.value;
  const before = text.slice(0, pos);
  const stmt = currentStatement(text, pos);
  const partial = (before.match(/[\w$]*$/) || [''])[0];
  const pre = before.slice(0, before.length - partial.length);
  const refs = tableRefs(stmt);
  const items = [];
  const seen = new Set();
  const push = (label, type, detail, insert, cursor) => {
    const key = type + ':' + label.toLowerCase();
    if (seen.has(key)) return;
    seen.add(key);
    items.push({ label, type, detail: detail || '', insert: insert || label, cursor });
  };

  // first word of an empty statement -> full query templates
  const stmtStart = text.lastIndexOf(';', pos - 1) + 1;
  if (text.slice(stmtStart, pos - partial.length).trim() === '') {
    for (const t of TEMPLATES) push(t.label, 'kw', t.text.trim() + '…', t.text, t.cursor);
  }

  const qual = pre.match(/([A-Za-z_][\w$]*)\.$/);
  if (qual) {
    const q = qual[1].toLowerCase();
    const ref = refs.find(r => r.alias && r.alias.toLowerCase() === q) ||
                refs.find(r => r.table.toLowerCase() === q || r.table.toLowerCase().endsWith('.' + q));
    const tb = metaTable(ref ? ref.table : q);
    if (tb) for (const c of tb.columns) push(c.name, 'col', c.type);
    return { items: filterItems(items, partial), partial };
  }

  const prevM = pre.match(/([\w$]+|,|\()\s*$/);
  const prev = prevM ? prevM[1].toLowerCase() : '';
  const clause = lastClause(pre);

  if (['from', 'join', 'into', 'update', 'table', 'describe', 'truncate'].includes(prev) ||
      (prev === ',' && clause === 'from')) {
    if (meta) for (const t of meta.tables) push(t.name, 'tbl', t.type === 'VIEW' ? 'view' : '');
    return { items: filterItems(items, partial), partial };
  }

  const insCols = pre.match(/\binto\s+([`"\w.$]+)\s*\([^)]*$/i);
  const updSet = clause === 'set' && refs.length;
  if (insCols || updSet) {
    const tb = metaTable(insCols ? unq(insCols[1]) : refs[0].table);
    if (tb) for (const c of tb.columns) push(c.name, 'col', c.type);
    if (!insCols) { for (const f of FUNCTIONS) push(f, 'fn', '', f + '('); for (const k of KEYWORDS) push(k, 'kw'); }
    return { items: filterItems(items, partial), partial };
  }

  for (const r of refs) {
    const tb = metaTable(r.table);
    if (tb) for (const c of tb.columns) push(c.name, 'col', (r.alias || tb.name) + ' · ' + c.type);
  }
  if (!forced && !partial) return { items: [], partial };
  for (const f of FUNCTIONS) push(f, 'fn', '', f + '(');
  for (const k of KEYWORDS) push(k, 'kw');
  if (meta && (!refs.length || clause === '' || clause === 'select'))
    for (const t of meta.tables) push(t.name, 'tbl', t.type === 'VIEW' ? 'view' : '');
  return { items: filterItems(items, partial), partial };
}

function filterItems(items, partial) {
  if (!partial) return items.slice(0, 60);
  const p = partial.toLowerCase();
  const starts = [], contains = [];
  for (const it of items) {
    const l = it.label.toLowerCase();
    if (l === p) continue;
    if (l.startsWith(p)) starts.push(it);
    else if (l.includes(p)) contains.push(it);
  }
  return starts.concat(contains).slice(0, 60);
}

let mirror = null;
function caretXY(ta) {
  if (!mirror) {
    mirror = el('div');
    mirror.style.cssText = 'position:absolute;visibility:hidden;top:0;left:0;overflow:hidden;';
    $('#editorWrap').appendChild(mirror);
  }
  const cs = getComputedStyle(ta);
  for (const p of ['fontFamily', 'fontSize', 'fontWeight', 'lineHeight', 'letterSpacing',
    'paddingTop', 'paddingLeft', 'paddingRight', 'borderTopWidth', 'borderLeftWidth', 'tabSize', 'boxSizing'])
    mirror.style[p] = cs[p];
  mirror.style.whiteSpace = 'pre-wrap';
  mirror.style.wordBreak = 'break-word';
  mirror.style.width = ta.clientWidth + 'px';
  mirror.textContent = ta.value.slice(0, ta.selectionStart);
  const marker = el('span', '', '​');
  mirror.appendChild(marker);
  const lh = parseFloat(cs.lineHeight) || 20;
  return {
    left: marker.offsetLeft - ta.scrollLeft,
    top: marker.offsetTop - ta.scrollTop + lh
  };
}

function showAc(forced) {
  const { items, partial } = buildSuggestions(forced);
  if (!items.length) { hideAc(); return; }
  ac.open = true;
  ac.items = items;
  ac.sel = 0;
  ac.partial = partial;
  const box = $('#acBox');
  box.innerHTML = '';
  items.forEach((it, i) => {
    const d = el('div', 'acItem' + (i === 0 ? ' sel' : ''));
    const tag = el('span', 'acTag ' + it.type,
      it.type === 'col' ? 'c' : it.type === 'tbl' ? 't' : it.type === 'fn' ? 'ƒ' : 'k');
    d.appendChild(tag);
    d.appendChild(el('span', 'lbl', it.label));
    if (it.detail) d.appendChild(el('span', 'det', it.detail));
    d.onmousedown = e => { e.preventDefault(); applyAc(i); };
    box.appendChild(d);
  });
  const ta = $('#sql');
  const c = caretXY(ta);
  box.hidden = false;
  const left = Math.max(0, Math.min(c.left, ta.clientWidth - box.offsetWidth - 4));
  const top = Math.max(0, Math.min(c.top + 2, ta.offsetHeight - 8));
  box.style.left = left + 'px';
  box.style.top = top + 'px';
}

function hideAc() {
  ac.open = false;
  $('#acBox').hidden = true;
}

function moveAc(delta) {
  const box = $('#acBox');
  ac.sel = (ac.sel + delta + ac.items.length) % ac.items.length;
  box.querySelectorAll('.acItem').forEach((d, i) => d.classList.toggle('sel', i === ac.sel));
  box.children[ac.sel].scrollIntoView({ block: 'nearest' });
}

function applyAc(idx) {
  const it = ac.items[idx !== undefined ? idx : ac.sel];
  if (!it) return;
  const ta = $('#sql');
  const pos = ta.selectionStart;
  const start = pos - ac.partial.length;
  ta.value = ta.value.slice(0, start) + it.insert + ta.value.slice(pos);
  const caret = start + (it.cursor !== undefined ? it.cursor : it.insert.length);
  ta.selectionStart = ta.selectionEnd = caret;
  hideAc();
  ta.focus();
  scanParams();
  if (it.cursor !== undefined) showAc(true); // template: suggest tables at the [Table] slot
}

const sqlTa = $('#sql');

function onEditorChanged() {
  scanParams();
}

sqlTa.addEventListener('input', e => {
  scanParams();
  const ch = e.data;
  if (ch === '.' || (ch && /[\w$]/.test(ch))) showAc(false);
  else if (ac.open) showAc(false);
});

sqlTa.addEventListener('keydown', e => {
  const key = e.key || e.code; // some environments deliver key="" — fall back to code
  if ((e.ctrlKey || e.metaKey) && (key === 'Enter' || key === 'NumpadEnter')) {
    e.preventDefault(); hideAc(); runQuery(); return;
  }
  if (e.ctrlKey && e.code === 'Space') { e.preventDefault(); showAc(true); return; }
  if (!ac.open) return;
  switch (key) {
    case 'ArrowDown': e.preventDefault(); moveAc(1); break;
    case 'ArrowUp': e.preventDefault(); moveAc(-1); break;
    case 'Enter':
    case 'NumpadEnter':
    case 'Tab': e.preventDefault(); applyAc(); break;
    case 'Escape': e.preventDefault(); hideAc(); break;
  }
});

sqlTa.addEventListener('blur', () => setTimeout(hideAc, 150));
sqlTa.addEventListener('click', hideAc);
sqlTa.addEventListener('scroll', hideAc);

/* ================= run + results ================= */

$('#runBtn').onclick = () => runQuery();
$('#clearBtn').onclick = () => {
  $('#sql').value = '';
  $('#results').innerHTML = '';
  onEditorChanged();
  status('');
  $('#sql').focus();
};

async function runQuery() {
  const ta = $('#sql');
  let sql = ta.selectionStart !== ta.selectionEnd
    ? ta.value.slice(ta.selectionStart, ta.selectionEnd)
    : ta.value;
  if (!sql.trim()) { status('Nothing to run', 'err'); return; }
  if (!currentDb) { status('Select a database first', 'err'); return; }
  sql = substituteParams(sql);
  const btn = $('#runBtn');
  btn.disabled = true;
  status('Running…');
  try {
    const r = await api('api/query', { databaseId: currentDb, sql });
    renderResults(r.results);
    const n = r.results.length;
    status(n + (n === 1 ? ' statement' : ' statements') + ' executed', 'ok');
  } catch (e) {
    $('#results').innerHTML = '';
    const block = el('div', 'resBlock');
    block.appendChild(el('div', 'resErr', e.message));
    $('#results').appendChild(block);
    status('Error', 'err');
    askAiAboutError(sql, e.message);
  } finally {
    btn.disabled = false;
    loadHistory();
  }
}

/* When AI is configured, a failed statement automatically asks the model for a
   fix — it already has the schema, the editor SQL, and now the error message. */
function askAiAboutError(sql, errorMessage) {
  if (!state.ai || !state.ai.enabled || aiBusy || !meta) return;
  // policy/connection errors are not fixable SQL — don't waste a model call
  if (/Destructive SQL is not allowed|Not connected/i.test(errorMessage)) return;
  $('#aiPanel').hidden = false;
  sendAi('This SQL failed — suggest a corrected statement:\n\n'
    + sql.trim() + '\n\nError message:\n' + errorMessage);
}

let lastResults = null; // last rendered results, for the AI context CSV

function renderResults(results) {
  lastResults = results;
  const wrap = $('#results');
  wrap.innerHTML = '';
  for (const res of results) {
    const block = el('div', 'resBlock');
    if (res.columns) {
      const meta_ = el('div', 'resMeta');
      meta_.appendChild(el('span', '', res.rows.length + (res.truncated ? '+ rows (truncated)' : ' rows') +
        ' · ' + res.ms + ' ms'));
      if (res.editable)
        meta_.appendChild(el('span', 'editBadge', '✎ editable — double-click a cell'));
      block.appendChild(meta_);
      block.appendChild(buildGrid(res));
    } else {
      const div = el('div', 'resOk');
      div.appendChild(el('span', '',
        'OK — ' + (res.updateCount >= 0 ? res.updateCount + ' row(s) affected' : 'done') + ' · ' + res.ms + ' ms'));
      block.appendChild(div);
    }
    wrap.appendChild(block);
  }
}

function buildGrid(res) {
  const scroll = el('div', 'tblScroll');
  const table = el('table', 'grid');
  const thead = el('thead');
  const hr = el('tr');
  for (const c of res.columns) {
    const th = el('th', '', c.name);
    th.appendChild(el('span', 'ctype', c.type));
    hr.appendChild(th);
  }
  thead.appendChild(hr);
  table.appendChild(thead);

  const tbody = el('tbody');
  const colNames = res.columns.map(c => c.name);
  const pkIdx = res.editable ? res.editable.pk.map(p => colNames.findIndex(n => n.toLowerCase() === p.toLowerCase())) : [];

  res.rows.forEach(row => {
    const current = row.slice();
    const tr = el('tr');
    row.forEach((val, ci) => {
      const td = el('td');
      setCell(td, val);
      if (res.editable) {
        td.classList.add('editable');
        td.ondblclick = () => editCell(td, tr, current, ci, res, pkIdx);
      }
      tr.appendChild(td);
    });
    tbody.appendChild(tr);
  });
  table.appendChild(tbody);
  scroll.appendChild(table);
  return scroll;
}

function setCell(td, val) {
  td.innerHTML = '';
  if (val === null || val === undefined) td.appendChild(el('span', 'null', 'NULL'));
  else td.textContent = val;
  td.title = val === null || val === undefined ? 'NULL' : String(val);
}

function editCell(td, tr, current, ci, res, pkIdx) {
  if (td.querySelector('input')) return;
  const oldVal = current[ci];
  const inp = el('input');
  inp.value = oldVal === null || oldVal === undefined ? '' : oldVal;
  inp.placeholder = 'NULL';
  inp.title = 'Enter = save · Esc = cancel · type NULL for null';
  td.innerHTML = '';
  td.appendChild(inp);
  inp.focus();
  inp.select();

  let done = false;
  const cancel = () => { if (done) return; done = true; setCell(td, oldVal); };
  const commit = async () => {
    if (done) return;
    done = true;
    let newVal = inp.value;
    if (newVal === 'NULL') newVal = null;
    if (newVal === oldVal || (newVal === '' && oldVal === null)) { setCell(td, oldVal); return; }
    const pk = {};
    res.editable.pk.forEach((p, i) => { pk[res.columns[pkIdx[i]].name] = current[pkIdx[i]]; });
    setCell(td, newVal);
    try {
      await api('api/row/update', {
        databaseId: currentDb, table: res.editable.table,
        pk, set: { [res.columns[ci].name]: newVal }
      });
      current[ci] = newVal;
      td.classList.remove('saved');
      void td.offsetWidth;
      td.classList.add('saved');
      status('Row updated', 'ok');
    } catch (e) {
      setCell(td, oldVal);
      td.classList.remove('failed');
      void td.offsetWidth;
      td.classList.add('failed');
      status('Update failed: ' + e.message, 'err');
    }
  };
  inp.onkeydown = e => {
    const key = e.key || e.code;
    if (key === 'Enter' || key === 'NumpadEnter') { e.preventDefault(); commit(); inp.blur(); }
    else if (key === 'Escape') { e.preventDefault(); cancel(); }
    e.stopPropagation();
  };
  inp.onblur = commit;
}

/* ================= CSV download (full result, no row limit) ================= */

async function downloadResult(kind) {
  const ta = $('#sql');
  let sql = ta.selectionStart !== ta.selectionEnd
    ? ta.value.slice(ta.selectionStart, ta.selectionEnd)
    : ta.value;
  if (!sql.trim()) { status('Nothing to download', 'err'); return; }
  if (!currentDb) { status('Select a database first', 'err'); return; }
  sql = substituteParams(sql);
  const label = kind.toUpperCase();
  status('Preparing ' + label + '…');
  try {
    const r = await fetch(appUrl('api/' + kind), { method: 'POST', headers: JSON_HDR, body: JSON.stringify({ databaseId: currentDb, sql }) });
    const ct = r.headers.get('Content-Type') || '';
    if (!r.ok || ct.includes('json')) {
      const j = await r.json();
      throw new Error(j.error || 'Download failed');
    }
    const blob = await r.blob();
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = currentDb + '.' + kind;
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 30000);
    status(label + ' downloaded (' + (blob.size / 1024).toFixed(1) + ' KB, all rows)', 'ok');
    loadHistory();
  } catch (e) {
    status(label + ': ' + e.message, 'err');
  }
}
$('#csvBtn').onclick = () => downloadResult('csv');
$('#xlsxBtn').onclick = () => downloadResult('xlsx');

/* ================= AI assistant ================= */

let aiMessages = [];
let aiBusy = false;

$('#aiBtn').onclick = () => { $('#aiPanel').hidden = !$('#aiPanel').hidden; if (!$('#aiPanel').hidden) $('#aiInput').focus(); };
$('#aiCloseBtn').onclick = () => { $('#aiPanel').hidden = true; };
$('#aiClearBtn').onclick = () => {
  aiMessages = [];
  $('#aiMsgs').innerHTML = '';
  $('#aiMsgs').appendChild(el('div', 'aiHint', 'Conversation cleared.'));
};
$('#aiSendBtn').onclick = () => sendAi();
$('#aiReason').value = localStorage.getItem('dbadmin.aiReason') || 'none';
$('#aiReason').onchange = () => localStorage.setItem('dbadmin.aiReason', $('#aiReason').value);
$('#aiInput').addEventListener('keydown', e => {
  const key = e.key || e.code;
  if ((key === 'Enter' || key === 'NumpadEnter') && !e.shiftKey) { e.preventDefault(); sendAi(); }
});

function resultCsvForAi() {
  if (!lastResults) return '';
  const res = lastResults.find(r => r.columns);
  if (!res) return '';
  const esc = v => {
    const s = v === null || v === undefined ? '' : String(v);
    return /[",\n\r]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s;
  };
  const lines = [res.columns.map(c => esc(c.name)).join(',')];
  for (const row of res.rows) lines.push(row.map(esc).join(','));
  let csv = lines.join('\r\n');
  if (csv.length > 300000) csv = csv.slice(0, 300000) + '\r\n... truncated ...';
  return csv;
}

function aiBubble(cls) {
  const d = el('div', 'aiMsg ' + cls);
  $('#aiMsgs').appendChild(d);
  $('#aiMsgs').scrollTop = $('#aiMsgs').scrollHeight;
  return d;
}

function renderAiReply(container, text, suggestions, toolRuns) {
  container.innerHTML = '';
  const addText = t => { if (t.trim()) container.appendChild(el('span', 'txt', t)); };
  const addSql = sql => {
    const block = el('div', 'aiSqlBlock');
    const pre = el('pre', '', sql);
    block.appendChild(pre);
    const btn = el('button', 'toEd', '→ Send to SQL editor');
    btn.onclick = () => {
      $('#sql').value = sql;
      onEditorChanged();
      status('Query loaded from AI — review and press Run', 'ok');
      $('#sql').focus();
    };
    block.appendChild(btn);
    container.appendChild(block);
  };
  const re = /```(?:sql)?\s*\n?([\s\S]*?)```/gi;
  let last = 0, m;
  while ((m = re.exec(text))) {
    addText(text.slice(last, m.index));
    if (m[1].trim()) addSql(m[1].trim());
    last = re.lastIndex;
  }
  addText(text.slice(last));
  for (const s of suggestions || []) {
    if (!text.includes(s)) addSql(s); // suggestion the model didn't already show in a code block
  }
  if (toolRuns && toolRuns.length) {
    const runs = el('div', 'aiRuns');
    for (const r of toolRuns) {
      const one = r.ok ? '▸ ran: ' + r.sql : '▸ failed: ' + r.sql + ' — ' + (r.error || '');
      runs.appendChild(el('div', '', one));
    }
    container.appendChild(runs);
  }
  $('#aiMsgs').scrollTop = $('#aiMsgs').scrollHeight;
}

/* SSE over fetch: the server pushes token/think/run/ran/done/error events
   while the model streams, so there is live progress instead of a long wait. */
async function sendAi(autoText) {
  if (aiBusy) return;
  const q = autoText !== undefined ? autoText : $('#aiInput').value.trim();
  if (!q) return;
  if (!currentDb || !meta) { aiBubble('bot aiErr').textContent = 'Connect to a database first.'; return; }
  if (autoText === undefined) $('#aiInput').value = '';
  aiMessages.push({ role: 'user', content: q });
  aiBubble('user').textContent = q;

  const wait = aiBubble('bot');
  const thinkEl = el('span', 'aiThinkLive');
  const textEl = el('span', 'txt');
  const runsEl = el('div', 'aiRuns');
  thinkEl.textContent = 'Thinking…';
  wait.appendChild(thinkEl);
  wait.appendChild(textEl);
  wait.appendChild(runsEl);
  const scroll = () => { $('#aiMsgs').scrollTop = $('#aiMsgs').scrollHeight; };

  aiBusy = true;
  $('#aiSendBtn').disabled = true;
  let gotDone = false;
  let stage = 'request';
  try {
    const resp = await fetch(appUrl('api/ai/chat'), {
      method: 'POST',
      headers: { 'Accept': 'text/event-stream', 'Content-Type': 'application/json' },
      body: JSON.stringify({
        databaseId: currentDb,
        messages: aiMessages,
        editorSql: $('#sql').value,
        resultCsv: resultCsvForAi(),
        reasoningEffort: $('#aiReason').value
      })
    });
    stage = 'response';
    const ct = resp.headers.get('Content-Type') || '';
    if (!ct.includes('text/event-stream')) {
      // not an SSE stream: show whatever actually came back, useful as-is
      const raw = await resp.text();
      let msg;
      try { msg = JSON.parse(raw).error; } catch (e) {}
      throw new Error(msg || ('HTTP ' + resp.status + ' ' + ct + ' — ' + raw.slice(0, 200)));
    }
    const handle = (evt, data) => {
      if (evt === 'token') { textEl.textContent += data.t; scroll(); }
      else if (evt === 'think') { thinkEl.textContent = (thinkEl.textContent === 'Thinking…' ? '' : thinkEl.textContent) + data.t; scroll(); }
      else if (evt === 'run') { runsEl.appendChild(el('div', '', '▸ running: ' + data.sql)); scroll(); }
      else if (evt === 'ran') {
        const line = data.ok ? '▸ ran: ' + data.sql : '▸ failed: ' + data.sql + ' — ' + (data.error || '');
        if (runsEl.lastChild) runsEl.lastChild.textContent = line;
        else runsEl.appendChild(el('div', '', line));
        thinkEl.textContent = 'Thinking…';
        textEl.textContent = '';
        scroll();
      }
      else if (evt === 'done') {
        gotDone = true;
        aiMessages.push({ role: 'assistant', content: data.reply || '' });
        renderAiReply(wait, data.reply || '(no reply)', data.suggestions, data.toolRuns);
      }
      else if (evt === 'error') { throw new Error(data.error || 'AI error'); }
    };
    let buf = '';
    const feed = chunk => {
      buf += chunk;
      let idx;
      while ((idx = buf.indexOf('\n\n')) >= 0) {
        const block = buf.slice(0, idx);
        buf = buf.slice(idx + 2);
        let evt = 'message', data = null;
        for (const line of block.split('\n')) {
          if (line.startsWith('event:')) evt = line.slice(6).trim();
          else if (line.startsWith('data:')) { try { data = JSON.parse(line.slice(5).trim()); } catch (e) {} }
        }
        if (data !== null) handle(evt, data);
      }
    };
    if (resp.body && resp.body.getReader) {
      stage = 'stream';
      const reader = resp.body.getReader();
      const dec = new TextDecoder();
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        feed(dec.decode(value, { stream: true }));
      }
    } else {
      // old browser without streaming fetch: read everything, then parse
      stage = 'stream (buffered)';
      feed(await resp.text());
    }
    if (!gotDone) throw new Error('Connection closed before the reply finished');
  } catch (e) {
    console.error('AI chat failed at stage "' + stage + '":', e);
    if (!gotDone) {
      wait.className = 'aiMsg bot aiErr';
      wait.textContent = '[' + stage + '] ' + (e.message || e);
      aiMessages.pop(); // keep history consistent with what the server saw
    }
  } finally {
    aiBusy = false;
    $('#aiSendBtn').disabled = false;
  }
}

/* ================= settings ================= */

$('#settingsBtn').onclick = async () => {
  $('#sDestructiveInfo').textContent = 'Destructive queries (DELETE, DROP, TRUNCATE): '
    + (state.forbidDestructive ? 'BLOCKED' : 'allowed')
    + ' — configured with allowDestructiveQuery in database.properties, next to the database, AI and OpenID settings.';
  $('#adminSection').hidden = !state.admin;
  if (state.admin) await Promise.all([loadUsers(), loadDrivers()]);
  $('#settingsDialog').showModal();
};
$('#sCloseBtn').onclick = () => $('#settingsDialog').close();

async function loadUsers() {
  const list = $('#userList');
  list.innerHTML = '';
  try {
    const users = (await api('api/users')).users;
    for (const u of users) {
      const li = el('li');
      li.appendChild(el('span', 'grow', u.username + ' — ' + u.google));
      const adm = el('button', '', u.admin ? 'admin ✓' : 'make admin');
      adm.title = u.admin ? 'Remove admin rights' : 'Let this user manage users and drivers';
      adm.onclick = async () => {
        try { await api('api/user/admin', { google: u.google, admin: !u.admin }); }
        catch (e) { alert(e.message); }
        await loadUsers();
      };
      li.appendChild(adm);
      const del = el('button', '', '✕');
      del.title = 'Delete';
      del.onclick = async () => {
        if (!confirm('Delete user ' + u.username + '?')) return;
        try { await api('api/user/delete', { google: u.google }); } catch (e) { alert(e.message); }
        await loadUsers();
      };
      li.appendChild(del);
      list.appendChild(li);
    }
  } catch (e) { list.appendChild(el('li', '', e.message)); }
}
$('#uAddBtn').onclick = async () => {
  try {
    await api('api/user/save', { google: $('#uGoogle').value.trim(), username: $('#uName').value.trim() });
    $('#uGoogle').value = '';
    $('#uName').value = '';
    await loadUsers();
  } catch (e) { alert(e.message); }
};

async function loadDrivers() {
  const list = $('#driverList');
  list.innerHTML = '';
  try {
    const drivers = (await api('api/drivers')).drivers;
    for (const d of drivers) {
      const li = el('li');
      li.appendChild(el('span', 'grow', (d.enabled ? '✓ ' : '✗ ') + d.driverClass));
      const del = el('button', '', '✕');
      del.title = 'Delete';
      del.onclick = async () => {
        await api('api/driver/delete', { driverClass: d.driverClass });
        await loadDrivers();
      };
      li.appendChild(del);
      list.appendChild(li);
    }
    if (!drivers.length) list.appendChild(el('li', '', 'No drivers registered (modern JDBC drivers auto-register)'));
  } catch (e) { list.appendChild(el('li', '', e.message)); }
}
$('#drvAddBtn').onclick = async () => {
  try {
    await api('api/driver/save', { driverClass: $('#drvClass').value.trim() });
    $('#drvClass').value = '';
    await loadDrivers();
  } catch (e) { alert(e.message); }
};

/* ================= init ================= */

async function loadState() {
  state = await api('api/state');
  if (!state.auth) { showLogin(true); return false; }
  showLogin(false);
  $('#userName').textContent = state.user;
  const ai = state.ai || {};
  $('#aiBtn').hidden = !ai.enabled;
  $('#aiModel').textContent = ai.model || '';
  if (currentDb && !db(currentDb)) currentDb = '';
  renderDatabases();
  if (state.setupProblem) status(state.setupProblem, 'err');
  return true;
}

async function init() {
  try {
    pendingLink = readLink();
    if (pendingLink && pendingLink.db) {
      currentDb = pendingLink.db;
      localStorage.setItem('dbadmin.db', currentDb);
    }
    if (!await loadState()) return;
    const d = currentDb ? db(currentDb) : null;
    if (d && d.connected) {
      await afterConnect();
    } else {
      renderTables(); renderFavorites(); renderHistory();
      // opened in a new tab without a live connection — offer to connect so the link can open
      if (d && pendingLink) openConnDialog(d);
    }
  } catch (e) {
    showLogin(true);
    $('#loginMsg').textContent = 'Cannot reach server: ' + e.message;
  }
}

init();
