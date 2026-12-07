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
function installedVersion() {
  const r = spawnSync('exotel', ['--version'], { encoding: 'utf8', timeout: 5000, shell: process.platform === 'win32' });
  return r.status === 0 ? String(r.stdout || '').trim() : '';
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
 * An entry this CLI wrote itself: it starts the relay (`exotel mcp proxy`, or `npx … exotel-cli[@x] mcp proxy`).
 * `exotel init` refreshes such an entry without --force, so an upgrade moves the pinned version (and pins 0.1.x
 * entries that ran an unpinned `npx -y exotel-cli`). Entries the user wrote by hand still need --force.
 */
const isOwnRelay = (text) => {
  const t = String(text || '');
  return /\bproxy\b/.test(t) && /\bmcp\b/.test(t) && /exotel-cli|(^|[\s"'[,:])exotel(\.cmd)?(?=$|[\s"',\]])/m.test(t);
};

function writeJsonEntry(file, rootKey, name, entry, { force, dryRun }) {
  const cfg = readJson(file);
  cfg[rootKey] = cfg[rootKey] || {};
  const existed = Object.prototype.hasOwnProperty.call(cfg[rootKey], name);
  const currentText = existed ? JSON.stringify(cfg[rootKey][name]) : '';
  const legacy = existed && carriesToken(currentText);
  if (existed && !force && currentText === JSON.stringify(entry)) return { file, status: 'exists', hint: 'already up to date' };
  if (existed && !force && !legacy && !isOwnRelay(currentText)) return { file, status: 'exists', hint: 'pass --force to replace it' };
  const scrub = legacy ? tokenStrings(cfg[rootKey][name]) : [];
  cfg[rootKey][name] = entry;
  if (dryRun) return { file, status: existed ? 'would-replace' : 'would-add' };
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const bak = backup(file, scrub);
  fs.writeFileSync(file, JSON.stringify(cfg, null, 2) + '\n', { mode: 0o600 });
  return { file, status: existed ? 'replaced' : 'added', backup: bak, ...(legacy ? { note: 'removed the API token an older exotel CLI stored here' } : {}) };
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
      const scope = ctx.scope === 'project' ? 'project' : ctx.scope === 'local' ? 'local' : 'user';
      const got = claude(['mcp', 'get', ctx.name]);
      const exists = got.status === 0;
      const legacy = exists && carriesToken(got.stdout);
      const pc = proxyCommand(ctx.toolsets);
      const addArgs = ['mcp', 'add', ctx.name, '--scope', scope, '--', pc.command, ...pc.args];
      if (ctx.dryRun) return { command: `claude ${addArgs.join(' ')}`, status: exists ? 'would-replace' : 'would-add' };
      if (exists) {
        if (!ctx.force && !legacy && !isOwnRelay(got.stdout)) return { status: 'exists', hint: `"${ctx.name}" is already registered in Claude Code; pass --force to replace it` };
        claude(['mcp', 'remove', ctx.name, '-s', scope]);
      }
      const r = claude(addArgs);
      if (r.status !== 0) return { status: 'error', error: (r.stderr || r.stdout || '').trim().slice(0, 400) };
      return { status: exists ? 'replaced' : 'added', scope, next: 'Restart Claude Code or run /mcp' };
    },
  },
  cursor: {
    label: 'Cursor',
    detect: () => fs.existsSync(path.join(HOME, '.cursor')),
    install(ctx) {
      const file = ctx.scope === 'project' ? path.join(process.cwd(), '.cursor', 'mcp.json') : path.join(HOME, '.cursor', 'mcp.json');
      return { ...writeJsonEntry(file, 'mcpServers', ctx.name, proxyCommand(ctx.toolsets), ctx), next: 'Reload Cursor; enable the server under Settings → MCP' };
    },
  },
  windsurf: {
    label: 'Windsurf',
    detect: () => fs.existsSync(path.join(HOME, '.codeium', 'windsurf')),
    install(ctx) {
      const file = path.join(HOME, '.codeium', 'windsurf', 'mcp_config.json');
      return { ...writeJsonEntry(file, 'mcpServers', ctx.name, proxyCommand(ctx.toolsets), ctx), next: 'Refresh MCP servers in Windsurf' };
    },
  },
  vscode: {
    label: 'VS Code',
    detect: () => fs.existsSync(appSupport('Code', 'User')),
    install(ctx) {
      const file = ctx.scope === 'project' ? path.join(process.cwd(), '.vscode', 'mcp.json') : appSupport('Code', 'User', 'mcp.json');
      return { ...writeJsonEntry(file, 'servers', ctx.name, { type: 'stdio', ...proxyCommand(ctx.toolsets) }, ctx), next: 'Run "MCP: List Servers" in VS Code and start exotel' };
    },
  },
  'claude-desktop': {
    label: 'Claude Desktop',
    detect: () => fs.existsSync(appSupport('Claude')),
    install(ctx) {
      const file = appSupport('Claude', 'claude_desktop_config.json');
      return { ...writeJsonEntry(file, 'mcpServers', ctx.name, proxyCommand(ctx.toolsets), ctx), next: 'Quit and reopen Claude Desktop' };
    },
  },
  codex: {
    label: 'Codex CLI',
    detect: () => onPath('codex') || fs.existsSync(path.join(HOME, '.codex')),
    install(ctx) {
      const file = path.join(process.env.CODEX_HOME || path.join(HOME, '.codex'), 'config.toml');
      const header = `[mcp_servers.${ctx.name}]`;
      const pc = proxyCommand(ctx.toolsets);
      const block = `${header}\ncommand = ${tomlString(pc.command)}\nargs = [${pc.args.map(tomlString).join(', ')}]\n`;
      const current = fs.existsSync(file) ? fs.readFileSync(file, 'utf8') : '';
      const lines = current.split(/\r?\n/);
      const start = lines.findIndex((l) => l.trim() === header);
      const existed = start >= 0;
      let blockEnd = lines.findIndex((l, i) => i > start && /^\s*\[/.test(l));
      if (blockEnd < 0) blockEnd = lines.length;
      const currentBlock = existed ? lines.slice(start, blockEnd).join('\n') : '';
      const legacy = existed && carriesToken(currentBlock);
      if (existed && !ctx.force && currentBlock.trim() === block.trim()) return { file, status: 'exists', hint: 'already up to date' };
      if (existed && !ctx.force && !legacy && !isOwnRelay(currentBlock)) return { file, status: 'exists', hint: 'pass --force to replace it' };
      if (ctx.dryRun) return { file, status: existed ? 'would-replace' : 'would-add' };
      let next;
      if (existed) {
        let end = lines.findIndex((l, i) => i > start && /^\s*\[/.test(l));
        if (end < 0) end = lines.length;
        next = [...lines.slice(0, start), ...block.trimEnd().split('\n'), '', ...lines.slice(end)].join('\n');
      } else {
        next = (current && !current.endsWith('\n') ? current + '\n' : current) + (current ? '\n' : '') + block;
      }
      fs.mkdirSync(path.dirname(file), { recursive: true });
      const bak = backup(file, legacy ? lines.slice(start, blockEnd).filter((l) => carriesToken(l)) : []);
      fs.writeFileSync(file, next, { mode: 0o600 });
      return { file, status: existed ? 'replaced' : 'added', backup: bak, next: 'Restart Codex', ...(legacy ? { note: 'removed the API token an older exotel CLI stored here' } : {}) };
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

function install(clientIds, { url, name = 'exotel', scope = 'user', force = false, dryRun = false, toolsets }) {
  const ctx = { url, name, scope, force, dryRun, toolsets };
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

module.exports = { CLIENTS, detectClients, resolveClients, install, uninstall, configFiles, proxyCommand, tomlString, normToolsets, TOOLSETS, writeJsonEntry, isOwnRelay };
