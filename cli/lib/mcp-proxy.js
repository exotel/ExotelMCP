'use strict';
// `exotel mcp proxy`: a local stdio MCP server that relays to the hosted Exotel MCP server, adding your
// credentials from ~/.config/exotel/credentials.json (or EXOTEL_* environment variables) on each request.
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

async function run(flags = {}) {
  const creds = require('./credentials');
  if (!creds.load()) {
    process.stderr.write(`exotel mcp proxy: ${NOT_LOGGED_IN}\n`);
    process.exit(4);
  }
  // --toolsets voicebot,memory (or EXOTEL_MCP_TOOLSETS): the agent sees only those tool groups, so it picks faster.
  const ts = require('./clients').normToolsets(flags.toolsets || process.env.EXOTEL_MCP_TOOLSETS);
  const base = require('./mcp').serverUrl();
  const currentClient = makeClientSource(creds, McpClient, ts ? { url: `${base}${base.includes('?') ? '&' : '?'}toolsets=${ts}` } : {});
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

module.exports = { run, makeClientSource };
