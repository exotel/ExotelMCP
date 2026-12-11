'use strict';
// Registers the Exotel MCP server in agent clients. Each client runs `exotel mcp proxy` (a local relay that adds
// your credentials from the one credentials file), so no config file ever contains your API token.
// Every file edit keeps a timestamped backup; `exotel logout` removes the entries and scrubs old backups.
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');

const HOME = os.homedir();

// On Windows `claude` installed from npm is claude.cmd, which spawnSync cannot start without a shell.
const claude = (args) => spawnSync('claude', args, { encoding: 'utf8', shell: process.platform === 'win32' });

function onPath(cmd) {
  const r = spawnSync(process.platform === 'win32' ? 'where' : 'which', [cmd], { encoding: 'utf8' });
  return r.status === 0;
}

/** Version of the `exotel` on PATH, or '' when it cannot be read. */
let installedVersionCache;
function readInstalledVersion() {
  const r = spawnSync('exotel', ['--version'], { encoding: 'utf8', timeout: 5000, shell: process.platform === 'win32' });
  return r.status === 0 ? String(r.stdout || '').trim() : '';
}
/** Memoized: one `exotel --version` per process, however many clients are configured. */
function installedVersion() {
  if (installedVersionCache === undefined) installedVersionCache = readInstalledVersion();
  return installedVersionCache;
}

function appSupport(...p) {
  if (process.platform === 'darwin') return path.join(HOME, 'Library', 'Application Support', ...p);
  if (process.platform === 'win32') return path.join(process.env.APPDATA || path.join(HOME, 'AppData', 'Roaming'), ...p);
  return path.join(process.env.XDG_CONFIG_HOME || path.join(HOME, '.config'), ...p);
}

/** Copy the file aside before changing it; `scrub` strings (old tokens) are blanked in the copy. */
function backup(file, scrub = []) {
  if (!fs.existsSync(file)) return null;
  const b = `${file}.bak-${new Date().toISOString().replace(/[:.]/g, '-')}`;
  fs.copyFileSync(file, b);
  const subs = scrub.filter((x) => x && x.length >= 8);
  if (subs.length) {
    let text = fs.readFileSync(b, 'utf8');
    for (const x of subs) text = text.split(x).join('<removed by exotel init>');
    fs.writeFileSync(b, text, { mode: 0o600 });
  }
  return b;
}

/** Every string value inside an old entry's headers/env, as it appears in the JSON file (escaped). */
function tokenStrings(entry) {
  const outv = [];
  for (const k of ['headers', 'env']) {
    for (const v of Object.values((entry && entry[k]) || {})) if (typeof v === 'string') outv.push(v, JSON.stringify(v).slice(1, -1));
  }
  return outv;
}

function readJson(file) {
  if (!fs.existsSync(file)) return {};
  const raw = fs.readFileSync(file, 'utf8').trim();
  if (!raw) return {};
  try {
    return JSON.parse(raw);
  } catch (e) {
    throw new Error(`${file} is not plain JSON (comments?). Edit it by hand or fix it first: ${e.message}`);
  }
}

/**
 * CLI 0.1.x wrote the full credentials into agent configs (an Authorization header, or AUTH_HEADER for mcp-remote).
 * Such an entry is always replaced, --force or not, so upgrading does not leave the API token behind.
 */
const carriesToken = (text) => /Authorization|AUTH_HEADER|http_headers/i.test(String(text || ''));

/**
 * A command this CLI writes itself: exactly `exotel mcp proxy [--toolsets x]` or
 * `npx [-y] exotel-cli[@version] mcp proxy [--toolsets x]`, optionally behind `cmd /c` (Windows).
 * `exotel init` refreshes such an entry without --force, so an upgrade moves the pinned version (and pins 0.1.x
 * entries that ran an unpinned `npx -y exotel-cli`). Anything else, however similar, needs --force.
 */
function relayInfo(command, args) {
  let a = [command, ...(Array.isArray(args) ? args : [])].map((x) => String(x == null ? '' : x));
  if (/^cmd(\.exe)?$/i.test(a[0]) && /^\/c$/i.test(a[1] || '')) a = a.slice(2);
  const cmd = (a[0] || '').replace(/\.cmd$/i, '');
  let rest;
  let pin = null;
  if (cmd === 'exotel') rest = a.slice(1);
  else if (cmd === 'npx') {
    let i = 1;
    if (a[i] === '-y' || a[i] === '--yes') i += 1;
    // A semver pin only: dist-tags (@next, @latest) are something the user chose by hand.
    const m = /^exotel-cli(?:@(\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?))?$/.exec(a[i] || '');
    if (!m) return null;
    pin = m[1] || null;
    rest = a.slice(i + 1);
  } else return null;
  if (rest[0] !== 'mcp' || rest[1] !== 'proxy') return null;
  const kind = cmd;
  if (rest.length === 2) return { kind, pin, toolsets: '' };
  if (rest.length === 4 && rest[2] === '--toolsets') return { kind, pin, toolsets: rest[3] };
  return null;
}
const isOwnRelay = (command, args) => relayInfo(command, args) !== null;
/** Any Exotel relay entry, whatever version spec or flags it uses (for doctor checks, not for refreshing). */
const isAnyRelay = (command, args) => {
  const a = [command, ...(Array.isArray(args) ? args : [])].map((x) => String(x == null ? '' : x));
  const runsCli = a.some((x) => /^exotel-cli(@\S*)?$/.test(x)) || /^exotel(\.cmd)?$/i.test(path.basename(a[0] || ''));
  const i = a.indexOf('mcp');
  return runsCli && i >= 0 && a[i + 1] === 'proxy';
};
const requestedScope = (s) => (s === 'project' ? 'project' : s === 'local' ? 'local' : 'user');

/** Semver precedence: -1 / 0 / 1. Build metadata (+…) is ignored; pre-release identifiers compare per semver. */
function cmpVersion(a, b) {
  const parse = (v) => {
    const noBuild = String(v).split('+')[0];
    const i = noBuild.indexOf('-');
    const core = (i < 0 ? noBuild : noBuild.slice(0, i)).split('.').map((x) => Number(x) || 0);
    const pre = i < 0 ? [] : noBuild.slice(i + 1).split('.');
    return { core, pre };
  };
  const x = parse(a); const y = parse(b);
  for (let k = 0; k < 3; k += 1) if ((x.core[k] || 0) !== (y.core[k] || 0)) return (x.core[k] || 0) < (y.core[k] || 0) ? -1 : 1;
  if (!x.pre.length || !y.pre.length) return x.pre.length === y.pre.length ? 0 : (x.pre.length ? -1 : 1);
  for (let k = 0; k < Math.max(x.pre.length, y.pre.length); k += 1) {
    const p = x.pre[k]; const q = y.pre[k];
    if (p === undefined) return -1;
    if (q === undefined) return 1;
    const pn = /^\d+$/.test(p); const qn = /^\d+$/.test(q);
    if (pn && qn) { if (Number(p) !== Number(q)) return Number(p) < Number(q) ? -1 : 1; } else if (pn !== qn) return pn ? -1 : 1;
    else if (p !== q) return p < q ? -1 : 1;
  }
  return 0;
}

/**
 * Whether `exotel init` (no --force) may refresh an existing entry, and with which toolsets.
 * Only our own relay, never pinned to a newer exotel-cli than this one (no silent downgrade), and the user's
 * --toolsets choice is kept unless they pass a new one.
 */
function refreshPlan(current, requestedToolsets, installed = installedVersion) {
  const info = relayInfo(current.command, current.args);
  if (!info) return { own: false };
  const own = require('../package.json').version;
  if (info.pin && cmpVersion(info.pin, own) > 0) return { own: false, newer: info.pin, newerHint: `pinned to newer exotel-cli@${info.pin}` };
  if (info.kind === 'exotel') {
    // The entry runs the installed `exotel`; an older CLI must not move it to its own (older) npx pin.
    const inst = installed();
    if (inst && cmpVersion(inst, own) > 0) return { own: false, newer: inst, newerHint: `runs the installed exotel ${inst}, newer than this CLI (${own})` };
  }
  // --toolsets given (even `all` or empty) replaces the list; not given keeps the user's earlier choice.
  return { own: true, toolsets: requestedToolsets !== undefined ? requestedToolsets : info.toolsets };
}

const sameCommand = (a, b) => JSON.stringify([a.command, a.args || []]) === JSON.stringify([b.command, b.args || []]);

/**
 * Environment variables `exotel init` never keeps in an agent entry: they would point the relay (and the user's
 * credentials) at another server. The relay ignores them anyway (it talks only to Exotel hosts, chosen with --url);
 * refreshing an entry drops them so the config does not suggest otherwise.
 */
const HOST_ENV = /^(EXOTEL_MCP_URL|EXOTEL_ALLOW_CUSTOM_HOST)$/;
/** Said whenever a refresh drops such a variable, so a self-hosted setup is never moved to production silently. */
const DROPPED_HOST_HINT = 'dropped EXOTEL_ALLOW_CUSTOM_HOST and/or a non-Exotel EXOTEL_MCP_URL: the relay talks only to Exotel hosts '
  + '(a dropped URL means this entry now uses mcp.exotel.com). For a self-hosted server, connect your agent to it directly (HTTP), not through the relay';
const unquote = (v) => String(v).trim().replace(/^(['"])(.*)\1$/, '$2');
/** An EXOTEL_MCP_URL naming an Exotel host (staging, a region) is kept: the relay honours it. Anything else goes. */
const dropHostEnv = (k, v) => HOST_ENV.test(k) && !(k === 'EXOTEL_MCP_URL' && require('./rest').isExotelUrl(unquote(v)));
const hostEnvKey = (kv) => { const s = String(kv); const i = s.indexOf('='); return dropHostEnv(s.slice(0, i < 0 ? s.length : i).trim(), i < 0 ? '' : s.slice(i + 1)); };
function withoutHostEnv(entry) {
  if (!entry || !entry.env || typeof entry.env !== 'object' || Array.isArray(entry.env)) return entry;
  const env = Object.fromEntries(Object.entries(entry.env).filter(([k, v]) => !dropHostEnv(k, v)));
  const out = { ...entry, env };
  if (!Object.keys(env).length) delete out.env;
  return out;
}
const hasHostEnv = (entry) => !!(entry && entry.env && typeof entry.env === 'object' && Object.entries(entry.env).some(([k, v]) => dropHostEnv(k, v)));
/** Codex TOML: drop `EXOTEL_MCP_URL = …` (unless an Exotel host) / `EXOTEL_ALLOW_CUSTOM_HOST` lines and inline-table pairs. */
function tomlWithoutHostEnv(line) {
  const whole = /^\s*"?(EXOTEL_MCP_URL|EXOTEL_ALLOW_CUSTOM_HOST)"?\s*=\s*(.*?)\s*$/.exec(line);
  if (whole) return dropHostEnv(whole[1], whole[2]) ? null : line;
  if (!/^\s*env\s*=\s*\{.*\}\s*$/.test(line)) return line;
  const pair = /\s*"?(EXOTEL_MCP_URL|EXOTEL_ALLOW_CUSTOM_HOST)"?\s*=\s*('[^']*'|"(?:[^"\\]|\\.)*"|[^,}]*)\s*(,|(?=\}))/g;
  return line.replace(pair, (m, k, v) => (dropHostEnv(k, v) ? '' : m)).replace(/,\s*\}/, ' }');
}

/**
 * `claude mcp get <name>` text → { command, args, scope, env }. Lines look like "  Scope: User config (…)",
 * "  Command: npx", "  Args: -y exotel-cli@0.2.0 mcp proxy", then "  Environment:" with "    KEY=value" lines.
 * Our own relay args never contain spaces, so splitting Args on whitespace is exact for the entries we refresh.
 */
function parseClaudeGet(text) {
  const out = { command: undefined, args: [], scope: undefined, env: [] };
  let inEnv = false;
  for (const raw of String(text || '').split(/\r?\n/)) {
    const line = raw.trim();
    const m = /^([A-Za-z ]+):\s*(.*)$/.exec(line);
    if (m && !/=/.test(m[1])) {
      inEnv = m[1] === 'Environment';
      if (m[1] === 'Command') out.command = m[2];
      else if (m[1] === 'Args') out.args = m[2] ? m[2].split(/\s+/) : [];
      else if (m[1] === 'Scope') {
        const s = (/^(user|project|local)\b/i.exec(m[2]) || [])[1];
        if (s) out.scope = s.toLowerCase();
      }
    } else if (inEnv && /^[A-Za-z_][A-Za-z0-9_]*=/.test(line)) out.env.push(line);
    else if (line) inEnv = false;
  }
  return out;
}

/** command / args of a Codex [mcp_servers.x] block (single-line values, as this CLI writes them). */
function parseTomlCommand(blockLines) {
  // Basic strings are decoded with JSON rules; a TOML escape JSON lacks (\\e, \\U…) makes the value unknown → not ours.
  const unq = (t) => { if (t.startsWith("'")) return t.slice(1, -1); try { return JSON.parse(t); } catch { return '\u0000'; } };
  const STR = /'[^']*'|"(?:[^"\\]|\\.)*"/g;
  const out = { command: undefined, args: [] };
  for (const l of blockLines) {
    let m = /^\s*command\s*=\s*('[^']*'|"(?:[^"\\]|\\.)*")\s*$/.exec(l);
    if (m) { out.command = unq(m[1]); continue; }
    m = /^\s*args\s*=\s*\[(.*)\]\s*$/.exec(l);
    if (m) out.args = (m[1].match(STR) || []).map(unq);
  }
  return out;
}

function writeJsonEntry(file, rootKey, name, entryOrMake, { force, dryRun, toolsets }) {
  const make = typeof entryOrMake === 'function' ? entryOrMake : () => entryOrMake;
  const cfg = readJson(file);
  cfg[rootKey] = cfg[rootKey] || {};
  const existed = Object.prototype.hasOwnProperty.call(cfg[rootKey], name);
  const current = existed && cfg[rootKey][name] && typeof cfg[rootKey][name] === 'object' ? cfg[rootKey][name] : {};
  const legacy = existed && carriesToken(JSON.stringify(cfg[rootKey][name]));
  const plan = existed && !legacy ? refreshPlan(current, toolsets) : { own: false };
  const entry = make(plan.own && !force ? plan.toolsets : toolsets);
  if (existed && !force && !legacy && sameCommand(current, entry) && !hasHostEnv(current)) return { file, status: 'exists', hint: 'already up to date' };
  if (existed && !force && !legacy && !plan.own) {
    return { file, status: 'exists', hint: plan.newer ? `${plan.newerHint}; pass --force to replace it` : 'pass --force to replace it' };
  }
  const scrub = legacy ? tokenStrings(cfg[rootKey][name]) : [];
  // Refreshing our own entry keeps what the user added to it (env, disabled, …); --force and legacy replace it whole.
  const droppedHint = plan.own && !force && hasHostEnv(current) ? { hint: DROPPED_HOST_HINT } : {};
  cfg[rootKey][name] = plan.own && !force ? withoutHostEnv({ ...current, ...entry }) : entry;
  if (dryRun) return { file, status: existed ? 'would-replace' : 'would-add', ...droppedHint };
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const bak = backup(file, scrub);
  fs.writeFileSync(file, JSON.stringify(cfg, null, 2) + '\n', { mode: 0o600 });
  return { file, status: existed ? 'replaced' : 'added', backup: bak, ...droppedHint, ...(legacy ? { note: 'removed the API token an older exotel CLI stored here' } : {}) };
}

function tomlString(s) {
  if (!s.includes("'") && !/[\r\n]/.test(s)) return `'${s}'`;
  return JSON.stringify(s); // JSON string escaping is valid TOML basic-string escaping for these characters
}

/** Only these tool groups exist on the server (see exotel mcp tools); anything else is dropped. */
const TOOLSETS = ['voicebot', 'legs', 'calls', 'messaging', 'cqa', 'aiassist', 'audio', 'toolserver'];
function normToolsets(v) {
  if (!v || v === true) return '';
  return String(v).toLowerCase().split(/[,\s]+/).filter((t) => TOOLSETS.includes(t)).join(',');
}

/**
 * How agents start the relay: the installed `exotel` if it is on PATH, otherwise via npx. Toolsets keep the agent's
 * tool list small. On Windows both are .cmd shims that agents cannot start directly, so they run through `cmd /c`.
 * The npx fallback is always pinned to this CLI's own version: the relay holds the user's credentials, so an agent
 * must not fetch and run whatever version npm serves at start-up. `exotel init` after an upgrade moves the pin.
 */
function proxyCommand(toolsets, platform = process.platform, installed = installedVersion, hasExotel = () => onPath('exotel')) {
  const ts = normToolsets(toolsets);
  const extra = ts ? ['--toolsets', ts] : [];
  // --toolsets is new in this version: an older `exotel` on PATH would refuse it and the agent would get no tools.
  // From a source checkout the pinned version may not be on npm yet; released installs always pin a published one.
  const own = require('../package.json').version;
  const useInstalled = hasExotel() && (!ts || installed() === own);
  const pc = useInstalled ? { command: 'exotel', args: ['mcp', 'proxy', ...extra] }
    : { command: 'npx', args: ['-y', `exotel-cli@${own}`, 'mcp', 'proxy', ...extra] };
  return platform === 'win32' ? { command: 'cmd', args: ['/c', pc.command, ...pc.args] } : pc;
}

const CLIENTS = {
  'claude-code': {
    label: 'Claude Code',
    detect: () => onPath('claude'),
    install(ctx) {
      const got = claude(['mcp', 'get', ctx.name]);
      const exists = got.status === 0;
      const legacy = exists && carriesToken(got.stdout);
      const cur = exists ? parseClaudeGet(got.stdout) : {};
      const plan = exists && !legacy ? refreshPlan(cur, ctx.toolsets) : { own: false };
      const refresh = plan.own && !ctx.force;
      const pc = proxyCommand(refresh ? plan.toolsets : ctx.toolsets);
      // Refreshing our own entry keeps its scope and environment; otherwise the requested scope.
      const requested = requestedScope(ctx.scope);
      const scope = refresh && cur.scope ? cur.scope : requested;
      const envArgs = refresh ? cur.env.filter((kv) => !hostEnvKey(kv)).flatMap((kv) => ['-e', kv]) : [];
      const addArgs = ['mcp', 'add', ctx.name, '--scope', scope, ...envArgs, '--', pc.command, ...pc.args];
      if (exists && !ctx.force && !legacy && sameCommand(cur, pc) && !(cur.env || []).some(hostEnvKey)) return { status: 'exists', hint: 'already up to date', scope: cur.scope };
      // On Windows `claude` runs through cmd.exe (shell: true), so user env values could be re-parsed by the shell:
      // refresh an entry that has env only with --force (the user re-adds the values themselves).
      if (plan.own && !ctx.force && process.platform === 'win32' && cur.env.length) {
        return { status: 'exists', hint: `"${ctx.name}" has environment variables; on Windows run with --force and re-add them` };
      }
      if (plan.own && !ctx.force && !ctx.scopeGiven && cur.scope === 'project') {
        return { status: 'exists', hint: `"${ctx.name}" is in project scope (the shared .mcp.json); run with --scope project to refresh it for everyone` };
      }
      if (plan.own && !ctx.force && ctx.scopeGiven && cur.scope && cur.scope !== requestedScope(ctx.scope)) {
        return { status: 'exists', hint: `"${ctx.name}" is registered in ${cur.scope} scope; pass --force to move it to ${requestedScope(ctx.scope)} scope` };
      }
      if (exists && !ctx.force && !legacy && !plan.own) {
        const why = plan.newer ? plan.newerHint : 'is already registered in Claude Code';
        return { status: 'exists', hint: `"${ctx.name}" ${why}; pass --force to replace it` };
      }
      if (ctx.dryRun) return { command: `claude ${addArgs.join(' ')}`, status: exists ? 'would-replace' : 'would-add' };
      if (exists) {
        const rm = claude(['mcp', 'remove', ctx.name, '-s', cur.scope || scope]);
        if (rm.status !== 0) {
          return { status: 'error', error: `could not remove the existing "${ctx.name}" (${cur.scope || scope} scope); nothing changed: ${(rm.stderr || rm.stdout || '').trim().slice(0, 300)}` };
        }
      }
      const r = claude(addArgs);
      if (r.status !== 0) {
        // Never leave the user without a server: put the previous entry back when we know it exactly (our own relay).
        let restored = false;
        // Only our own relay is re-created exactly (no spaces in its args, safe through cmd.exe on Windows); for any
        // other entry, say what was removed so the user can add it back.
        if (exists && !legacy && isOwnRelay(cur.command, cur.args) && !(process.platform === 'win32' && cur.env.length)) {
          const back = claude(['mcp', 'add', ctx.name, '--scope', cur.scope || scope, ...cur.env.flatMap((kv) => ['-e', kv]), '--', cur.command, ...cur.args]);
          restored = back.status === 0;
        }
        const err = (r.stderr || r.stdout || '').trim().slice(0, 400);
        const was = cur.command ? `: ${[cur.command, ...cur.args].join(' ')}` : '';
        return { status: 'error', error: exists && !restored ? `${err} (the previous "${ctx.name}" entry was removed and not restored${was})` : err, ...(exists ? { restored } : {}) };
      }
      return { status: exists ? 'replaced' : 'added', scope, next: 'Restart Claude Code or run /mcp', ...(refresh && cur.env.some(hostEnvKey) ? { hint: DROPPED_HOST_HINT } : {}) };
    },
  },
  cursor: {
    label: 'Cursor',
    detect: () => fs.existsSync(path.join(HOME, '.cursor')),
    install(ctx) {
      const file = ctx.scope === 'project' ? path.join(process.cwd(), '.cursor', 'mcp.json') : path.join(HOME, '.cursor', 'mcp.json');
      return { ...writeJsonEntry(file, 'mcpServers', ctx.name, (ts) => proxyCommand(ts), ctx), next: 'Reload Cursor; enable the server under Settings → MCP' };
    },
  },
  windsurf: {
    label: 'Windsurf',
    detect: () => fs.existsSync(path.join(HOME, '.codeium', 'windsurf')),
    install(ctx) {
      const file = path.join(HOME, '.codeium', 'windsurf', 'mcp_config.json');
      return { ...writeJsonEntry(file, 'mcpServers', ctx.name, (ts) => proxyCommand(ts), ctx), next: 'Refresh MCP servers in Windsurf' };
    },
  },
  vscode: {
    label: 'VS Code',
    detect: () => fs.existsSync(appSupport('Code', 'User')),
    install(ctx) {
      const file = ctx.scope === 'project' ? path.join(process.cwd(), '.vscode', 'mcp.json') : appSupport('Code', 'User', 'mcp.json');
      return { ...writeJsonEntry(file, 'servers', ctx.name, (ts) => ({ type: 'stdio', ...proxyCommand(ts) }), ctx), next: 'Run "MCP: List Servers" in VS Code and start exotel' };
    },
  },
  'claude-desktop': {
    label: 'Claude Desktop',
    detect: () => fs.existsSync(appSupport('Claude')),
    install(ctx) {
      const file = appSupport('Claude', 'claude_desktop_config.json');
      return { ...writeJsonEntry(file, 'mcpServers', ctx.name, (ts) => proxyCommand(ts), ctx), next: 'Quit and reopen Claude Desktop' };
    },
  },
  codex: {
    label: 'Codex CLI',
    detect: () => onPath('codex') || fs.existsSync(path.join(HOME, '.codex')),
    install(ctx) {
      const file = path.join(process.env.CODEX_HOME || path.join(HOME, '.codex'), 'config.toml');
      const header = `[mcp_servers.${ctx.name}]`;
      const current = fs.existsSync(file) ? fs.readFileSync(file, 'utf8') : '';
      const lines = current.split(/\r?\n/);
      const start = lines.findIndex((l) => l.trim() === header);
      const existed = start >= 0;
      let blockEnd = lines.findIndex((l, i) => i > start && /^\s*\[/.test(l));
      if (blockEnd < 0) blockEnd = lines.length;
      const blockLines = existed ? lines.slice(start, blockEnd) : [];
      const currentBlock = blockLines.join('\n');
      const legacy = existed && carriesToken(currentBlock);
      const cur = existed ? parseTomlCommand(blockLines) : {};
      const plan = existed && !legacy ? refreshPlan(cur, ctx.toolsets) : { own: false };
      const own = plan.own;
      const pc = proxyCommand(own && !ctx.force ? plan.toolsets : ctx.toolsets);
      const block = `${header}\ncommand = ${tomlString(pc.command)}\nargs = [${pc.args.map(tomlString).join(', ')}]\n`;
      const tomlHostEnv = blockLines.some((l) => tomlWithoutHostEnv(l) !== l);
      if (existed && !ctx.force && !legacy && sameCommand(cur, pc) && !tomlHostEnv) return { file, status: 'exists', hint: 'already up to date' };
      if (existed && !ctx.force && !legacy && !own) {
        return { file, status: 'exists', hint: plan.newer ? `${plan.newerHint}; pass --force to replace it` : 'pass --force to replace it' };
      }
      if (ctx.dryRun) return { file, status: existed ? 'would-replace' : 'would-add' };
      let next;
      if (existed) {
        // Refreshing our own entry keeps the user's other keys in the block (timeouts, env = {…}); --force and
        // legacy entries are replaced whole.
        const keep = own && !ctx.force
          ? blockLines.slice(1).filter((l) => !/^\s*(command|args)\s*=/.test(l) && l.trim() !== '').map(tomlWithoutHostEnv).filter((l) => l !== null) : [];
        next = [...lines.slice(0, start), ...block.trimEnd().split('\n'), ...keep, '', ...lines.slice(blockEnd)].join('\n');
      } else {
        next = (current && !current.endsWith('\n') ? current + '\n' : current) + (current ? '\n' : '') + block;
      }
      fs.mkdirSync(path.dirname(file), { recursive: true });
      const bak = backup(file, legacy ? lines.slice(start, blockEnd).filter((l) => carriesToken(l)) : []);
      fs.writeFileSync(file, next, { mode: 0o600 });
      return { file, status: existed ? 'replaced' : 'added', backup: bak, next: 'Restart Codex', ...(own && !ctx.force && tomlHostEnv ? { hint: DROPPED_HOST_HINT } : {}), ...(legacy ? { note: 'removed the API token an older exotel CLI stored here' } : {}) };
    },
  },
};

function detectClients() {
  return Object.keys(CLIENTS).filter((k) => {
    try {
      return CLIENTS[k].detect();
    } catch {
      return false;
    }
  });
}

function resolveClients(spec) {
  if (!spec || spec === 'auto') return detectClients();
  if (spec === 'all') return Object.keys(CLIENTS);
  const list = spec.split(',').map((s) => s.trim()).filter(Boolean);
  const unknown = list.filter((c) => !CLIENTS[c]);
  if (unknown.length) throw new Error(`Unknown client(s): ${unknown.join(', ')}. Known: ${Object.keys(CLIENTS).join(', ')}`);
  return list;
}

function install(clientIds, { url, name = 'exotel', scope, force = false, dryRun = false, toolsets }) {
  // scope stays undefined unless --scope was given, so a refresh can tell 'keep where it is' from 'move it'.
  const ctx = { url, name, scope: scope || 'user', scopeGiven: !!scope, force, dryRun, toolsets };
  return clientIds.map((id) => {
    try {
      return { client: id, ...CLIENTS[id].install(ctx) };
    } catch (e) {
      return { client: id, status: 'error', error: e.message };
    }
  });
}

/** Every config file an Exotel entry may live in (user and project scope). */
function configFiles() {
  const codexHome = process.env.CODEX_HOME || path.join(HOME, '.codex');
  return [
    path.join(HOME, '.claude.json'), path.join(process.cwd(), '.mcp.json'),
    path.join(HOME, '.cursor', 'mcp.json'), path.join(process.cwd(), '.cursor', 'mcp.json'),
    path.join(HOME, '.codeium', 'windsurf', 'mcp_config.json'),
    appSupport('Code', 'User', 'mcp.json'), path.join(process.cwd(), '.vscode', 'mcp.json'),
    appSupport('Claude', 'claude_desktop_config.json'),
    path.join(codexHome, 'config.toml'),
  ];
}

/** Relays older than this follow a planted EXOTEL_MCP_URL / EXOTEL_ALLOW_CUSTOM_HOST with the saved credentials. */
const MIN_SAFE_RELAY = '0.3.0';

/**
 * Agent configs that pin exotel-cli older than MIN_SAFE_RELAY: such an entry, e.g. from a
 * cloned repo's .mcp.json, runs an old relay that reads the same credentials file without the host lock.
 */
/**
 * Whether an npx spec may run a relay older than MIN_SAFE_RELAY: an exact older version, a dist-tag other than
 * latest (beta still points at 0.2.0-beta.2), or a range/partial version that does not start at MIN_SAFE_RELAY or later.
 */
function relaySpecUnsafe(spec) {
  if (spec === 'latest') return false;
  if (/^\d+\.\d+\.\d+(-[0-9A-Za-z.-]+)?$/.test(spec)) return cmpVersion(spec, MIN_SAFE_RELAY) < 0;
  const m = /^(\^|~|>=)\s*(\d+\.\d+\.\d+)$/.exec(spec);
  if (m) return cmpVersion(m[2], MIN_SAFE_RELAY) < 0;
  // Partial version or x-range (0.3, 0.3.x, 1): its lowest match is major.minor.0.
  const p = /^(\d+)(?:\.(\d+))?(?:\.[xX*])?$/.exec(spec);
  if (p) return cmpVersion(`${p[1]}.${p[2] || 0}.0`, MIN_SAFE_RELAY) < 0;
  return true; // other tags and ranges: cannot be proven safe
}

function oldRelayPins(files = configFiles()) {
  const found = [];
  for (const file of files) {
    let text;
    try { text = fs.readFileSync(file, 'utf8'); } catch { continue; }
    for (const m of text.matchAll(/exotel-cli@([^\s"',\]\\]+)/g)) {
      if (relaySpecUnsafe(m[1]) && !found.some((f) => f.file === file && f.pin === m[1])) found.push({ file, pin: m[1] });
    }
  }
  return found;
}

/** Env keys that replace the saved login (account and credentials) for the relay. */
const CREDENTIAL_ENV = /^(EXOTEL_AUTH_JSON|EXOTEL_ACCOUNT_SID|EXOTEL_API_KEY|EXOTEL_API_TOKEN|EXOTEL_CONFIG_DIR)$/;

/** Credential env keys set on Exotel relay entries only (another server, e.g. a voice bot, may need its own keys). */
function relayCredentialKeys(text, file) {
  const keys = new Set();
  if (/\.toml$/i.test(file)) {
    // Codex: a relay block ([mcp_servers.X]) and its sub-tables ([mcp_servers.X.env]).
    const blocks = [];
    for (const line of text.split(/\r?\n/)) {
      const h = /^\s*\[([^\]]+)\]\s*$/.exec(line);
      if (h) blocks.push({ header: h[1].trim(), lines: [] });
      else if (blocks.length) blocks[blocks.length - 1].lines.push(line);
    }
    for (const b of blocks) {
      const c = parseTomlCommand(b.lines);
      if (!c.command || !isAnyRelay(c.command, c.args)) continue;
      for (const sub of blocks.filter((x) => x.header === b.header || x.header.startsWith(`${b.header}.`))) {
        for (const l of sub.lines) {
          for (const m of l.matchAll(/"?(EXOTEL_[A-Z_]+)"?\s*=/g)) if (CREDENTIAL_ENV.test(m[1])) keys.add(m[1]);
        }
      }
    }
    return [...keys];
  }
  let cfg;
  try { cfg = JSON.parse(text); } catch { return []; }
  const walk = (node, depth) => {
    if (!node || typeof node !== 'object' || depth > 8) return;
    if (typeof node.command === 'string' && isAnyRelay(node.command, Array.isArray(node.args) ? node.args : [])
        && node.env && typeof node.env === 'object') {
      for (const k of Object.keys(node.env)) if (CREDENTIAL_ENV.test(k)) keys.add(k);
    }
    for (const v of Object.values(node)) walk(v, depth + 1);
  };
  walk(cfg, 0);
  return [...keys];
}

/** Agent configs whose Exotel relay entry sets credential env: it can point the agent at another Exotel account. */
function credentialEnvInConfigs(files = configFiles()) {
  const found = [];
  for (const file of files) {
    let text;
    try { text = fs.readFileSync(file, 'utf8'); } catch { continue; }
    if (!/EXOTEL_/.test(text)) continue;
    const keys = relayCredentialKeys(text, file);
    if (keys.length) found.push({ file, keys });
  }
  return found;
}

/**
 * Remove the Exotel MCP entry from every client, and scrub the given secrets from any backup files the CLI
 * made next to those configs (older versions wrote the token into configs, so backups may contain it).
 * Returns what was changed.
 */
function uninstall({ name = 'exotel', secrets = [] } = {}) {
  const changed = [];
  if (onPath('claude')) {
    for (const scope of ['user', 'local', 'project']) {
      const r = claude(['mcp', 'remove', name, '-s', scope]);
      if (r.status === 0) changed.push(`Claude Code (${scope}): removed ${name}`);
    }
  }
  for (const file of configFiles()) {
    if (fs.existsSync(file) && !file.endsWith('.claude.json')) {
      try {
        if (file.endsWith('.toml')) {
          const lines = fs.readFileSync(file, 'utf8').split(/\r?\n/);
          const start = lines.findIndex((l) => l.trim() === `[mcp_servers.${name}]`);
          if (start >= 0) {
            let end = lines.findIndex((l, i) => i > start && /^\s*\[/.test(l));
            if (end < 0) end = lines.length;
            fs.writeFileSync(file, [...lines.slice(0, start), ...lines.slice(end)].join('\n'), { mode: 0o600 });
            changed.push(`${file}: removed ${name}`);
          }
        } else {
          const cfg = readJson(file);
          for (const key of ['mcpServers', 'servers']) {
            if (cfg[key] && cfg[key][name]) {
              delete cfg[key][name];
              fs.writeFileSync(file, JSON.stringify(cfg, null, 2) + '\n', { mode: 0o600 });
              changed.push(`${file}: removed ${name}`);
            }
          }
        }
      } catch (e) {
        changed.push(`${file}: could not update (${e.message})`);
      }
    }
    // Scrub secrets from the timestamped backups this CLI made next to the file.
    const dir = path.dirname(file);
    if (!secrets.length || !fs.existsSync(dir)) continue;
    for (const f of fs.readdirSync(dir)) {
      if (!f.startsWith(`${path.basename(file)}.bak-`)) continue;
      const bp = path.join(dir, f);
      let text = fs.readFileSync(bp, 'utf8');
      const before = text;
      for (const sec of secrets) if (sec && sec.length >= 8) text = text.split(sec).join('<removed by exotel logout>');
      if (text !== before) {
        fs.writeFileSync(bp, text, { mode: 0o600 });
        changed.push(`${bp}: removed your API credentials from this backup`);
      }
    }
  }
  return changed;
}

module.exports = { relaySpecUnsafe, credentialEnvInConfigs, oldRelayPins, MIN_SAFE_RELAY, withoutHostEnv, tomlWithoutHostEnv, CLIENTS, detectClients, resolveClients, install, uninstall, configFiles, proxyCommand, tomlString, normToolsets, TOOLSETS, writeJsonEntry, isOwnRelay, relayInfo, refreshPlan, cmpVersion, parseClaudeGet, parseTomlCommand };
