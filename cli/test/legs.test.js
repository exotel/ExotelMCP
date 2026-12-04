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

test('voice-ai --via legs needs the user\'s own event endpoint (the Legs API requires one; Exotel hosts none)', () => {
  const run = sandbox();
  const r = run(['voice-ai', 'connect', '--via', 'legs', '--to', '+919999999999', '--exophone', '02048566332', '--stream-url', 'wss://bot.example/ws?a=1&b=2', '--dry-run']);
  assert.strictEqual(r.status, 2, r.stdout + r.stderr);
  assert.match(r.stdout + r.stderr, /--events/);
  const ok = run(['voice-ai', 'connect', '--via', 'legs', '--to', '+919999999999', '--exophone', '02048566332', '--stream-url', 'wss://bot.example/ws?a=1&b=2', '--events', 'https://me.example/ev', '--dry-run']);
  assert.strictEqual(ok.status, 0, ok.stdout + ok.stderr);
  const j = JSON.parse(ok.stdout);
  assert.strictEqual(j.kind, 'spend');
  assert.match(j.steps[1].request.body.exoml, /streamUrl="wss:\/\/bot\.example\/ws\?a=1&amp;b=2"/);
  assert.strictEqual(run(['voice-ai', 'connect', '--via', 'legs', '--to', '+919999999999', '--exophone', '02048566332', '--stream-url', 'wss://b.example/ws', '--events', 'https://me.example/ev', '--no-follow', '--dry-run']).status, 0, '--no-follow is a known option');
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

// StartStream replies in turn; every event read returns `history` (a function of whether StartStream has been accepted).
const acts0 = { n: 0 };
const followActs = (actReplies, history, waitTimeout = 5, opts = {}) => {
  acts0.n = 0;
  const acts = [];
  let accepted = false;
  const act = async (leg, xml) => {
    const kind = /Hangup/.test(xml) ? 'Hangup' : 'StartStream';
    const r = kind === 'Hangup' ? { ok: true, status: 202 } : actReplies[Math.min(acts.filter((k) => k === 'StartStream').length, actReplies.length - 1)];
    acts.push(kind);
    if (kind === 'StartStream' && r.ok) accepted = true;
    return { data: { response: { data: {} } }, ...r };
  };
  const send = async () => history(accepted);
  return quietly(() => followByPolling(fakeAuth, 'LEG1', { act, streamXml: '<Flow/>', flags: { 'wait-timeout': waitTimeout, json: true }, send, sleep: async () => {}, pollMs: 1, ...opts }))
    .then((r) => ({ r, acts }));
};

test('legs follow: StartStream is retried on 429/5xx', async () => {
  const { r, acts } = await followActs([{ ok: false, status: 503 }, { ok: false, status: 429 }, { ok: true, status: 202 }],
    (ok) => (ok ? events('leg_answered', 'stream_started') : events('leg_answered')));
  assert.strictEqual(r.botConnected, true, JSON.stringify(r));
  assert.deepStrictEqual(acts, ['StartStream', 'StartStream', 'StartStream']);
});

test('legs follow: a refused StartStream is fine when the endpoint already started the bot (BOT_WSS set)', async () => {
  const { r, acts } = await followActs([{ ok: false, status: 409, data: { response: { error_data: { message: 'stream already active' } } } }],
    () => events('leg_answered', 'stream_started'));
  assert.strictEqual(r.ok, true, JSON.stringify(r));
  assert.strictEqual(r.error, undefined);
  assert.match(r.note, /--no-follow/);
  assert.deepStrictEqual(acts, ['StartStream'], 'no hangup on a working call');
});

test('legs follow: answered but the bot cannot start: the call is hung up (no dead air)', async () => {
  const { r, acts } = await followActs([{ ok: false, status: 400, code: 3001, message: 'bad stream url', data: { response: { error_data: { code: 3001, message: 'bad stream url' } } } }] /* as rest.send returns it */,
    () => events('leg_answered'), 0.3, { windowMs: 50, lagMs: 0 });
  assert.strictEqual(r.ok, false);
  assert.match(r.error, /StartStream failed: HTTP 400/);
  assert.deepStrictEqual(acts, ['StartStream', 'Hangup']);
  assert.strictEqual(r.hungUp, true);
  assert.strictEqual(r.timeline.find((t) => t.action === 'StartStream').code, 3001, "Exotel's error code is kept");
});

test('legs follow: a short --wait-timeout does not hang up a bot that is still connecting', async () => {
  let acceptedAt = 0;
  // stream_started shows up 150 ms after StartStream is accepted, well after the 50 ms --wait-timeout.
  const { r, acts } = await followActs([{ ok: true, status: 202 }],
    (ok) => { if (ok && !acceptedAt) acceptedAt = Date.now(); return ok && Date.now() - acceptedAt > 150 ? events('leg_answered', 'stream_started') : events('leg_answered'); },
    0.05);
  assert.strictEqual(r.botConnected, true, JSON.stringify(r));
  assert.deepStrictEqual(acts, ['StartStream'], 'no hangup on a working call');
});

test('legs follow: StartStream accepted but no stream_started within the stream window: hung up', async () => {
  const { r, acts } = await followActs([{ ok: true, status: 202 }], () => events('leg_answered'), 5, { windowMs: 100, lagMs: 0 });
  assert.deepStrictEqual(acts, ['StartStream', 'Hangup']);
  assert.strictEqual(r.hungUp, true);
});

test('legs follow: history errors through the stream window leave the state unknown: no hangup', async () => {
  const { r, acts } = await followActs([{ ok: true, status: 202 }], (ok) => (ok ? { ok: false, status: 503, data: {} } : events('leg_answered')), 5, { windowMs: 100, lagMs: 0 });
  assert.deepStrictEqual(acts, ['StartStream'], 'no hangup on an unseen call');
  assert.strictEqual(r.hungUp, undefined);
  assert.match(r.error, /may be on the call/);
});

test('legs follow: a refused StartStream with unreadable history does not hang up (the endpoint may have started the bot)', async () => {
  const { r, acts } = await followActs([{ ok: false, status: 409, data: {} }], (ok) => (acts0.n++ > 0 ? { ok: false, status: 503, data: {} } : events('leg_answered')), 5, { windowMs: 50, lagMs: 0 });
  assert.deepStrictEqual(acts, ['StartStream'], 'no hangup on an unseen call');
  assert.match(r.error, /409.*may be on the call/s);
});

test('legs follow: a refused StartStream then lost contact does not hang up', async () => {
  let n = 0;
  const acts = [];
  const act = async (leg, xml) => { acts.push(/Hangup/.test(xml) ? 'Hangup' : 'StartStream'); return /Hangup/.test(xml) ? { ok: true, status: 202 } : { ok: false, status: 409, data: {} }; };
  const send = async () => { if (n++ > 0) throw new Error('ECONNRESET'); return events('leg_answered'); };
  const r = await quietly(() => followByPolling(fakeAuth, 'LEG1', { act, streamXml: '<Flow/>', flags: { 'wait-timeout': 5, json: true }, send, sleep: async () => {}, pollMs: 1, windowMs: 50, lagMs: 0 }));
  assert.deepStrictEqual(acts, ['StartStream']);
  assert.match(r.error, /ECONNRESET/);
});

test('legs follow: stream_started showing up late in the history (inside the lag) is not hung up', async () => {
  let acceptedAt = 0;
  const { r, acts } = await followActs([{ ok: true, status: 202 }],
    (ok) => { if (ok && !acceptedAt) acceptedAt = Date.now(); return ok && Date.now() - acceptedAt > 150 ? events('leg_answered', 'stream_started') : events('leg_answered'); },
    5, { windowMs: 50, lagMs: 200 });
  assert.strictEqual(r.botConnected, true, JSON.stringify(r));
  assert.deepStrictEqual(acts, ['StartStream']);
});

const streamEv = (...items) => ({ ok: true, status: 200, data: { response: { data: { external_events: [{ event_info: { event_name: 'leg_answered' }, date_created: '2026-11-11T05:04:20Z' },
  ...items.map((x) => { const [n, sid] = x.split('@'); return { event_info: { event_name: n, action_sid: sid }, date_created: '2026-11-11T05:04:29Z' }; })] } } } });
const accepted = { ok: true, status: 202, data: { response: { data: { action_sid: 'ACT1' } } } };

test('legs follow: our stream stopping without stream_started hangs up at once (live 3 Dec: leg stayed up in silence)', async () => {
  const t0 = Date.now();
  const { r, acts } = await followActs([accepted], (ok) => (ok ? streamEv('stream_initiated@ACT1', 'stream_stopped@ACT1') : events('leg_answered')));
  assert.deepStrictEqual(acts, ['StartStream', 'Hangup']);
  assert.strictEqual(r.hungUp, true);
  assert.ok(Date.now() - t0 < 2000, 'did not wait for the stream window');
});

test('legs follow: another stream stopping is not proof our bot is off', async () => {
  let at = 0;
  const { r, acts } = await followActs([accepted], (ok) => {
    if (!ok) return events('leg_answered');
    if (!at) at = Date.now();
    return Date.now() - at > 150 ? streamEv('stream_stopped@OTHER', 'stream_started@ACT1') : streamEv('stream_stopped@OTHER');
  }, 5, { windowMs: 1000, lagMs: 0 });
  assert.strictEqual(r.botConnected, true, JSON.stringify(r));
  assert.deepStrictEqual(acts, ['StartStream'], 'no hangup on a stream that is not ours');
});

test('voice-ai --via legs refuses a short --bot-id before anything is sent', () => {
  const run = sandbox();
  const r = run(['voice-ai', 'connect', '--via', 'legs', '--to', '+919999999999', '--exophone', '02048566332', '--bot-id', '1333a954', '--events', 'https://me.example/ev', '--dry-run']);
  assert.strictEqual(r.status, 2, r.stderr + r.stdout);
  assert.match(r.stderr + r.stdout, /full ID/);
});

test('legs follow: a lost connection after the answer does not hang up (the bot may be on the call)', async () => {
  let n = 0;
  const acts = [];
  const act = async (leg, xml) => { acts.push(/Hangup/.test(xml) ? 'Hangup' : 'StartStream'); return { ok: true, status: 202, data: {} }; };
  const send = async () => { if (n++ > 0) throw new Error('socket hang up'); return events('leg_answered'); };
  const r = await quietly(() => followByPolling(fakeAuth, 'LEG1', { act, streamXml: '<Flow/>', flags: { 'wait-timeout': 5, json: true }, send, sleep: async () => {}, pollMs: 1 }));
  assert.deepStrictEqual(acts, ['StartStream']);
  assert.match(r.error, /socket hang up/);
});

test('npm test runs every test file', () => {
  const script = require('../package.json').scripts.test;
  for (const f of fs.readdirSync(path.join(__dirname)).filter((n) => n.endsWith('.test.js'))) assert.ok(script.includes(`test/${f}`), `${f} is missing from npm test`);
});
