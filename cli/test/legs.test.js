'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');

const { classify } = require('../lib/safety');
const clients = require('../lib/clients');

/** Runs the CLI in a sandbox home, logged in to a Mumbai test account (no network). */
function sandbox(extraEnv = {}) {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'exotel-legs-'));
  const base = { ...process.env };
  for (const k of Object.keys(base)) if (/^path$/i.test(k) || /^EXOTEL_/.test(k)) delete base[k];
  const env = { ...base, HOME: home, USERPROFILE: home, APPDATA: path.join(home, 'AppData', 'Roaming'), PATH: path.dirname(process.execPath),
    EXOTEL_CONFIG_DIR: path.join(home, '.config', 'exotel'), NODE_NO_WARNINGS: '1', ...extraEnv };
  const bin = path.join(__dirname, '..', 'bin', 'exotel.js');
  const run = (args, input) => spawnSync(process.execPath, [bin, ...args, '--json'], { env, input: input || '', encoding: 'utf8' });
  assert.strictEqual(run(['login', '--account-sid', 'acme1', '--api-key', 'KEYabcdef012345', '--region', 'in', '--api-token-stdin', '--no-verify'], 'TESTTOKEN0123456789abcdef').status, 0);
  return run;
}

test('Legs MCP tools that place calls ask first and count as spend', () => {
  for (const t of ['exotel_legs_call_bot', 'exotel_legs_dial', 'exotel_legs_action']) assert.strictEqual(classify(t), 'spend', t);
  assert.strictEqual(classify('exotel_legs_get'), 'safe');
  assert.notStrictEqual(classify('exotel_legs_bridge_create'), 'safe');
  assert.strictEqual(classify('exotel_legs_inbound_guide'), 'safe', 'read-only guide');
});

test('legs is a toolset agents can ask for', () => {
  assert.strictEqual(clients.normToolsets('voicebot, legs, nonsense'), 'voicebot,legs');
});

test('voice-ai --via legs needs no event server: events go to the ack-only endpoint and the CLI follows the leg', () => {
  const run = sandbox();
  const r = run(['voice-ai', 'connect', '--via', 'legs', '--to', '+919999999999', '--exophone', '02048566332', '--stream-url', 'wss://bot.example/ws?a=1&b=2', '--dry-run']);
  assert.strictEqual(r.status, 0, r.stdout + r.stderr);
  const j = JSON.parse(r.stdout);
  assert.strictEqual(j.kind, 'spend');
  assert.strictEqual(j.steps[0].request.body.leg_event_endpoint, 'https://mcp.exotel.com/legs/events');
  assert.match(j.steps[1].request.body.exoml, /streamUrl="wss:\/\/bot\.example\/ws\?a=1&amp;b=2"/);
});

test('voice-ai --via legs sends events to the MCP server the CLI is pointed at (EXOTEL_MCP_URL)', () => {
  const run = sandbox({ EXOTEL_MCP_URL: 'https://mcp-staging.exotel.com/mcp' });
  const r = run(['voice-ai', 'connect', '--via', 'legs', '--to', '+919999999999', '--exophone', '02048566332', '--stream-url', 'wss://bot.example/ws', '--dry-run']);
  assert.strictEqual(r.status, 0, r.stdout + r.stderr);
  assert.strictEqual(JSON.parse(r.stdout).steps[0].request.body.leg_event_endpoint, 'https://mcp-staging.exotel.com/legs/events');
});

test('voice-ai --via legs keeps the user\'s own event endpoint when given', () => {
  const run = sandbox();
  const r = run(['voice-ai', 'connect', '--via', 'legs', '--to', '+919999999999', '--exophone', '02048566332', '--stream-url', 'wss://bot.example/ws', '--events', 'https://me.example/ev', '--dry-run']);
  assert.strictEqual(r.status, 0, r.stdout + r.stderr);
  assert.strictEqual(JSON.parse(r.stdout).steps[0].request.body.leg_event_endpoint, 'https://me.example/ev');
});

test('voice-ai --via legs asks for a bot: --stream-url or --bot-id', () => {
  const run = sandbox();
  const r = run(['voice-ai', 'connect', '--via', 'legs', '--to', '+919999999999', '--exophone', '02048566332', '--dry-run']);
  assert.notStrictEqual(r.status, 0);
  assert.match(r.stdout + r.stderr, /--bot-id/);
});

// ---- followByPolling: rate limit, permanent errors, lost connection (no network: send/sleep are fakes)
const { followByPolling, POLL_MS } = require('../lib/commands/voice-ai');
const fakeAuth = { account_sid: 'acme1', api_key: 'KEYabcdef012345', api_token: 'TESTTOKEN0123456789abcdef', region: 'in' };
const events = (...names) => ({ ok: true, status: 200, data: { response: { data: { external_events: names.map((n, i) => ({ event_info: { event_name: n }, date_created: `2026-11-11T05:04:2${i}Z` })) } } } });
const quietly = async (fn) => { const w = process.stderr.write; process.stderr.write = () => true; const o = process.stdout.write; process.stdout.write = () => true; try { return await fn(); } finally { process.stderr.write = w; process.stdout.write = o; process.exitCode = 0; } };
const follow = (replies) => {
  let i = 0;
  const sleeps = [];
  const send = async () => { const r = replies[Math.min(i++, replies.length - 1)]; if (r instanceof Error) throw r; return r; };
  const act = async () => ({ ok: true, status: 202, data: { response: { data: {} } } });
  return quietly(() => followByPolling(fakeAuth, 'LEG1', { act, streamXml: '<Flow/>', flags: { 'wait-timeout': 5, json: true }, send, sleep: async (ms) => { sleeps.push(ms); }, pollMs: 1 }))
    .then((r) => ({ r, calls: i, sleeps }));
};

test('legs polling: at most ~60 event reads a minute (account limit 100/min)', () => {
  assert.ok(60000 / POLL_MS <= 60, `POLL_MS=${POLL_MS}`);
});

test('legs polling: 403 stops at once with the API error and keeps the leg', async () => {
  const { r, calls } = await follow([{ ok: false, status: 403, data: { response: { error_data: { message: 'Forbidden' } } } }]);
  assert.strictEqual(calls, 1, '403 is not retried');
  assert.strictEqual(r.leg, 'LEG1');
  assert.match(r.error, /403.*Forbidden/);
});

test('legs polling: 429 backs off and keeps following the call', async () => {
  const { r, sleeps } = await follow([{ ok: false, status: 429, data: {} }, events('leg_answered'), events('leg_answered', 'stream_started')]);
  assert.strictEqual(r.botConnected, true, JSON.stringify(r));
  assert.ok(sleeps[0] >= 500, `backoff after 429: ${sleeps}`);
  assert.strictEqual(r.error, undefined);
});

test('legs polling: a lost connection after the dial keeps the leg SID', async () => {
  const { r } = await follow([new Error('socket hang up')]);
  assert.strictEqual(r.leg, 'LEG1');
  assert.match(r.error, /socket hang up/);
});

test('npm test runs every test file', () => {
  const script = require('../package.json').scripts.test;
  for (const f of fs.readdirSync(path.join(__dirname)).filter((n) => n.endsWith('.test.js'))) assert.ok(script.includes(`test/${f}`), `${f} is missing from npm test`);
});
