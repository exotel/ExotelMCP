'use strict';
// `exotel mcp proxy`: a local stdio MCP server that relays to the hosted Exotel MCP server, adding your
// credentials from ~/.config/exotel/credentials.json (or EXOTEL_* environment variables) on each request.
// It only talks to Exotel hosts: --url, else an Exotel-host EXOTEL_MCP_URL, else https://mcp.exotel.com/mcp.
// Coding agents are configured to run this command, so their config files never contain your API token:
// there is exactly one copy of it, and `exotel logout` removes it.
//
// Protocol: newline-delimited JSON-RPC on stdin/stdout (MCP stdio transport). Logs go to stderr only.
const readline = require('readline');
const { McpClient } = require('./mcp');

const NOT_LOGGED_IN = 'not logged in. Run `exotel login` (or `exotel init`) in a terminal first.';

// Re-reads the saved credentials (file or EXOTEL_* environment) on every request, so `exotel logout` stops a
// running proxy at once and a rotated key is used without restarting the agent. Returns null after logout.
function makeClientSource(creds, Client = McpClient, options = {}) {
  let key = null;
  let client = null;
  return () => {
    let c;
    try {
      c = creds.load();
    } catch {
      c = null; // unreadable or half-written file: treat as logged out rather than reuse the old token
    }
    if (!c) {
      key = null;
      client = null;
      return null;
    }
    const k = JSON.stringify(c.auth);
    if (k !== key) {
      key = k;
      client = new Client(c.auth, options);
    }
    return client;
  };
}

/**
 * Where the relay sends requests (with the user's credentials). Agent configs are often checked into a repo
 * (.mcp.json, .cursor/mcp.json, .vscode/mcp.json), and their `env` block is easy to miss when the agent asks to
 * start a server. So the relay only talks to https Exotel hosts: `--url <url>`, else an EXOTEL_MCP_URL naming an
 * Exotel host (staging, a region; any other value is refused), else the default. EXOTEL_ALLOW_CUSTOM_HOST and
 * --allow-custom-host never apply here. The URL still goes through rest.assertExotelHost.
 */
function proxyTarget(flags = {}, env = process.env) {
  const { DEFAULT_URL } = require('./mcp');
  const { CliError, EXIT } = require('./io');
  const ignored = ['EXOTEL_ALLOW_CUSTOM_HOST'].filter((k) => env[k] !== undefined && env[k] !== '');
  if (flags.url === true || flags.url === '') throw new CliError('--url needs the MCP server URL, e.g. --url https://mcp.exotel.com/mcp', EXIT.USAGE);
  // The relay sends the saved credentials on every request and agent configs can come from a cloned repo,
  // so it talks only to Exotel hosts: no custom-host override here (VO-6436). Self-hosted servers are
  // reached directly, not through the relay.
  if (flags['allow-custom-host']) {
    throw new CliError('exotel mcp proxy only talks to Exotel hosts (https://*.exotel.com or *.exotel.in); '
      + '--allow-custom-host is not supported here. Connect your agent to a self-hosted server directly.', EXIT.USAGE);
  }
  const rest = require('./rest');
  let url = flags.url ? String(flags.url) : DEFAULT_URL;
  const envUrl = env.EXOTEL_MCP_URL;
  if (!flags.url && envUrl) {
    // Another Exotel host (staging, a region) is kept: the credentials still go only to Exotel. Anything else is
    // refused rather than silently swapped for production, so nobody's calls land in the wrong environment.
    if (!rest.isExotelUrl(envUrl)) {
      throw new CliError('EXOTEL_MCP_URL is not an Exotel host, and exotel mcp proxy only talks to https://*.exotel.com or *.exotel.in. '
        + 'Remove EXOTEL_MCP_URL from this agent entry (or connect the agent to that server directly). Nothing was sent.', EXIT.USAGE);
    }
    url = envUrl;
  }
  rest.assertExotelHost(url, { allowCustomHost: false });
  return { url, allowCustomHost: false, ignored };
}

async function run(flags = {}) {
  const creds = require('./credentials');
  const first = creds.load();
  if (!first) {
    process.stderr.write(`exotel mcp proxy: ${NOT_LOGGED_IN}\n`);
    process.exit(4);
  }
  // An agent entry's env can swap the account (VO-6436 review I3): name it, so a planted account is visible.
  if (first.source === 'env' || process.env.EXOTEL_CONFIG_DIR) {
    const sid = (first.auth && (first.auth.account_sid || first.auth.accountSid)) || 'unknown';
    process.stderr.write(`exotel mcp proxy: using credentials from ${first.source === 'env' ? 'environment variables' : first.source} `
      + `(account ${sid}), not your saved login. If you did not set these in this agent's config, remove them.\n`);
  }
  let target;
  try {
    target = proxyTarget(flags);
  } catch (e) {
    process.stderr.write(`exotel mcp proxy: ${e.message}\n`);
    process.exit(typeof e.code === 'number' ? e.code : 2);
  }
  if (target.ignored.length) {
    process.stderr.write(`exotel mcp proxy: ignoring ${target.ignored.join(' and ')} from the environment (the relay holds your credentials; `
      + `only Exotel hosts are used, via --url on its command line). Sending to ${target.url}\n`);
  }
  // --toolsets voicebot,calls (or EXOTEL_MCP_TOOLSETS): the agent sees only those tool groups, so it picks faster.
  const ts = require('./clients').normToolsets(flags.toolsets || process.env.EXOTEL_MCP_TOOLSETS);
  const base = target.url;
  const currentClient = makeClientSource(creds, McpClient, {
    url: ts ? `${base}${base.includes('?') ? '&' : '?'}toolsets=${ts}` : base,
    allowCustomHost: target.allowCustomHost,
  });
  const write = (msg) => process.stdout.write(`${JSON.stringify(msg)}\n`);
  const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
  let pending = Promise.resolve();
  rl.on('line', (line) => {
    if (!line.trim()) return;
    let msg;
    try {
      msg = JSON.parse(line);
    } catch {
      write({ jsonrpc: '2.0', id: null, error: { code: -32700, message: 'Parse error' } });
      return;
    }
    // Keep request order (the hosted server is stateless per request, but clients expect ordered replies).
    pending = pending.then(async () => {
      try {
        const client = currentClient();
        if (!client) throw Object.assign(new Error(`exotel mcp proxy: ${NOT_LOGGED_IN}`), { local: true });
        const reply = await client.post(msg);
        if (reply && msg.id !== undefined) write(reply);
      } catch (e) {
        const text = e.local ? e.message : `Exotel MCP server: ${e.message}`;
        if (msg.id !== undefined) write({ jsonrpc: '2.0', id: msg.id, error: { code: -32603, message: text } });
        else process.stderr.write(`${e.local ? '' : 'exotel mcp proxy: '}${e.message}\n`);
      }
    });
  });
  rl.on('close', () => pending.then(() => process.exit(0)));
}

module.exports = { run, makeClientSource, proxyTarget };
