'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');

const { parseArgs, shapeArgs, parseToolArgs, findCallSid, findStatus } = require('../bin/exotel');
const { classify } = require('../lib/safety');
const creds = require('../lib/credentials');
const skills = require('../lib/skills');
const clients = require('../lib/clients');
const { parseBody, unwrapResult } = require('../lib/mcp');

const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), 'exotel-cli-'));

test('parseArgs handles booleans, values, = form and -y', () => {
  const { pos, flags } = parseArgs(['call', 'x', 'a=1', '--json', '--to', '+91', '--scope=user', '-y', '--dry-run']);
  assert.deepStrictEqual(pos, ['call', 'x', 'a=1']);
  assert.deepStrictEqual(flags, { json: true, to: '+91', scope: 'user', yes: true, 'dry-run': true });
});

test('classify marks billed and destructive tools', () => {
  assert.strictEqual(classify('exotel_voicebot_find_session_by_call_sid'), 'safe');
  assert.strictEqual(classify('exotel_voicebot_place_call'), 'spend');
  assert.strictEqual(classify('exotel_connect_voice_ai'), 'spend');
  assert.strictEqual(classify('exotel_sms_send_single'), 'spend');
  assert.strictEqual(classify('exotel_whatsapp_send_message'), 'spend');
  assert.strictEqual(classify('exotel_voicebot_delete'), 'destructive');
  assert.strictEqual(classify('exotel_cqa_revoke_api_key'), 'destructive');
  assert.strictEqual(classify('exotel_voicebot_list_all'), 'safe');
  assert.strictEqual(classify('exotel_voicebot_transcript_get'), 'safe');
  assert.strictEqual(classify('exotel_sms_get_delivery_status'), 'safe');
});

test('shapeArgs coerces types, fills server-required blanks, rejects unknown keys', () => {
  const tool = {
    name: 't',
    inputSchema: {
      properties: { toNumber: { type: 'string' }, record: { type: 'boolean' }, customField: { type: 'string' }, tags: { type: 'array' } },
      required: ['toNumber', 'record', 'customField'],
    },
  };
  const { args, filled } = shapeArgs(tool, { toNumber: '+91', record: 'true', tags: 'a,b' });
  assert.deepStrictEqual(args, { toNumber: '+91', record: true, tags: ['a', 'b'], customField: '' });
  assert.deepStrictEqual(filled, ['customField']);
  assert.throws(() => shapeArgs(tool, { nope: '1' }), /Unknown parameter/);
});

test('parseToolArgs merges --args JSON and key=value', () => {
  assert.deepStrictEqual(parseToolArgs(['b=2'], { args: '{"a":1}' }), { a: 1, b: '2' });
  assert.throws(() => parseToolArgs(['bad'], {}), /key=value/);
});

test('buildAuth produces the MCP header shape and mask hides secrets', () => {
  const a = creds.buildAuth({ accountSid: 'acme1', apiKey: 'KEY123456789', apiToken: 'TOKEN987654321', apiDomain: creds.REGIONS.in, callerId: '+918000000000' });
  assert.strictEqual(Buffer.from(a.token, 'base64').toString(), 'KEY123456789:TOKEN987654321');
  assert.strictEqual(a.voicebot_account_id, 'acme1');
  assert.strictEqual(a.from_number, '+918000000000');
  assert.deepStrictEqual(creds.products(a), ['cpaas', 'voicebot']);
  const m = creds.mask(a);
  assert.ok(!JSON.stringify(m).includes('TOKEN987654321'));
  assert.strictEqual(m.account_sid, 'acme1');
  assert.deepStrictEqual(creds.apiKeyPair(a), { apiKey: 'KEY123456789', apiToken: 'TOKEN987654321' });
});

test('credentials save with mode 600 and load back', () => {
  process.env.EXOTEL_CONFIG_DIR = tmp();
  const saved = { process: process.env.EXOTEL_ACCOUNT_SID, json: process.env.EXOTEL_AUTH_JSON };
  delete process.env.EXOTEL_ACCOUNT_SID;
  delete process.env.EXOTEL_AUTH_JSON;
  const file = creds.save({ token: 'x', account_sid: 's' });
  if (process.platform !== 'win32') assert.strictEqual(fs.statSync(file).mode & 0o777, 0o600); // Windows has no POSIX modes
  assert.deepStrictEqual(creds.load().auth, { token: 'x', account_sid: 's' });
  assert.ok(creds.remove());
  assert.strictEqual(creds.load(), null);
  if (saved.process) process.env.EXOTEL_ACCOUNT_SID = saved.process;
  if (saved.json) process.env.EXOTEL_AUTH_JSON = saved.json;
});

test('bundled skills have name + description frontmatter', () => {
  const list = skills.list();
  assert.ok(list.length >= 6, `expected >= 6 skills, got ${list.length}`);
  for (const s of list) {
    assert.match(s.name, /^exotel-[a-z-]+$/);
    assert.ok(s.description.length > 40, `${s.name} needs a description`);
    assert.strictEqual(path.basename(s.dir), s.name, 'folder name must equal skill name');
  }
});

test('skill install copies folders, respects existing, converts for cursor', () => {
  const dir = tmp();
  const r1 = skills.install(['exotel-setup'], { dir });
  assert.strictEqual(r1[0].status, 'installed');
  assert.ok(fs.existsSync(path.join(dir, 'exotel-setup', 'SKILL.md')));
  assert.strictEqual(skills.install(['exotel-setup'], { dir })[0].status, 'exists');
  assert.strictEqual(skills.install(['exotel-setup'], { dir, force: true })[0].status, 'installed');
  assert.throws(() => skills.install(['nope'], { dir }), /Unknown skill/);

  const cwd = process.cwd();
  const proj = tmp();
  process.chdir(proj);
  try {
    const r = skills.install(['exotel-setup'], { agents: ['cursor'] });
    const mdc = fs.readFileSync(r[0].path, 'utf8');
    assert.match(mdc, /^---\ndescription: Start here for anything Exotel/);
    assert.match(mdc, /alwaysApply: false/);
  } finally {
    process.chdir(cwd);
  }
});

test('codex config: add, refuse without force, replace in place, keep other sections — and never the token', () => {
  process.env.CODEX_HOME = tmp();
  const file = path.join(process.env.CODEX_HOME, 'config.toml');
  fs.writeFileSync(file, 'model = "x"\n\n[mcp_servers.other]\nurl = "https://o"\n');
  let [r] = clients.install(['codex'], { url: 'https://mcp.exotel.com/mcp' });
  assert.strictEqual(r.status, 'added');
  [r] = clients.install(['codex'], { url: 'https://mcp.exotel.com/mcp' });
  assert.strictEqual(r.status, 'exists');
  [r] = clients.install(['codex'], { url: 'https://mcp.exotel.com/mcp', force: true });
  assert.strictEqual(r.status, 'replaced');
  const toml = fs.readFileSync(file, 'utf8');
  assert.strictEqual((toml.match(/\[mcp_servers\.exotel\]/g) || []).length, 1);
  assert.match(toml, /\[mcp_servers\.other\]/);
  assert.match(toml, /args = \[.*'mcp', 'proxy'\]/, 'agents run the local relay');
  assert.doesNotMatch(toml, /Authorization|token/i, 'no credentials in agent config');
});

test('token appears in exactly one place: install writes none; logout removes entries and scrubs old backups', async () => {
  const { spawnSync } = require('child_process');
  const home = tmp();
  // A PATH without `claude`, so this test can never touch the developer's real Claude Code setup.
  // Windows: the home directory comes from USERPROFILE (not HOME), app configs from APPDATA, and the search path
  // may be spelled "Path"; sandbox all of them so the test never touches the developer's real agent configs.
  const base = { ...process.env };
  for (const k of Object.keys(base)) if (/^path$/i.test(k)) delete base[k];
  const env = { ...base, HOME: home, USERPROFILE: home, APPDATA: path.join(home, 'AppData', 'Roaming'), PATH: path.dirname(process.execPath), EXOTEL_CONFIG_DIR: path.join(home, '.config', 'exotel'), NODE_NO_WARNINGS: '1' };
  for (const k of Object.keys(env)) if (/^EXOTEL_/.test(k) && k !== 'EXOTEL_CONFIG_DIR') delete env[k];
  delete env.CODEX_HOME; // set by another test; this one uses the sandbox home
  const bin = path.join(__dirname, '..', 'bin', 'exotel.js');
  const project = path.join(home, 'project');
  fs.mkdirSync(project, { recursive: true });
  const run = (args, input) => spawnSync(process.execPath, [bin, ...args, '--json'], { env, cwd: project, input: input || '', encoding: 'utf8' });
  // Every file in the sandbox (home and the project folder) except the one credentials file.
  const walk = (d) => fs.readdirSync(d, { withFileTypes: true }).flatMap((e) => (e.isDirectory() ? walk(path.join(d, e.name)) : [path.join(d, e.name)]));
  const leaks = (secrets) => walk(home).filter((f) => !f.endsWith(path.join('exotel', 'credentials.json')))
    .filter((f) => { const t = fs.readFileSync(f, 'utf8'); return secrets.some((x) => t.includes(x)); });
  fs.mkdirSync(path.join(home, '.cursor'), { recursive: true });
  fs.mkdirSync(path.join(home, '.codex'), { recursive: true });
  assert.strictEqual(run(['login', '--account-sid', 'acme1', '--api-key', 'KEYabcdef012345', '--region', 'in', '--api-token-stdin', '--no-verify'], 'TESTTOKEN0123456789abcdef').status, 0);
  const b64 = Buffer.from('KEYabcdef012345:TESTTOKEN0123456789abcdef').toString('base64');
  const oldBackup = path.join(home, '.cursor', 'mcp.json.bak-2026-11-03T10-00-00-000Z');
  fs.writeFileSync(oldBackup, JSON.stringify({ mcpServers: { exotel: { headers: { Authorization: JSON.stringify({ token: b64 }) } } } }));
  assert.strictEqual(run(['mcp', 'install', '--client', 'cursor,codex']).status, 0);
  for (const f of [path.join(home, '.cursor', 'mcp.json'), path.join(home, '.codex', 'config.toml')]) {
    const t = fs.readFileSync(f, 'utf8');
    assert.match(t, /proxy/);
    assert.ok(!t.includes('TESTTOKEN') && !t.includes(b64) && !t.includes('KEYabcdef'), `${f} must not contain credentials`);
  }
  // Re-runs (--force makes timestamped backups) and project scope (files in the project folder) add no copy either.
  assert.strictEqual(run(['mcp', 'install', '--client', 'cursor,codex', '--force']).status, 0);
  assert.strictEqual(run(['mcp', 'install', '--client', 'cursor', '--scope', 'project']).status, 0);
  assert.ok(fs.existsSync(path.join(project, '.cursor', 'mcp.json')));
  assert.deepStrictEqual(leaks(['TESTTOKEN0123456789abcdef', b64]).filter((f) => f !== oldBackup), [], 'only credentials.json holds the token');
  const credFile = path.join(home, '.config', 'exotel', 'credentials.json');
  if (process.platform !== 'win32') assert.strictEqual(fs.statSync(credFile).mode & 0o777, 0o600);
  const lo = JSON.parse(run(['logout']).stdout);
  assert.strictEqual(lo.removed, true);
  assert.ok(!fs.existsSync(path.join(home, '.config', 'exotel', 'credentials.json')));
  assert.ok(!fs.readFileSync(path.join(home, '.cursor', 'mcp.json'), 'utf8').includes('"exotel"'));
  assert.ok(!fs.readFileSync(path.join(home, '.codex', 'config.toml'), 'utf8').includes('mcp_servers.exotel'));
  assert.ok(!fs.readFileSync(oldBackup, 'utf8').includes(b64), 'old backup must be scrubbed');
  assert.deepStrictEqual(leaks(['TESTTOKEN0123456789abcdef', b64]), [], 'after logout no copy of the token is left anywhere');
  assert.ok(!fs.readFileSync(path.join(project, '.cursor', 'mcp.json'), 'utf8').includes('"exotel"'), 'project-scope entry removed');
});

test('tomlString escapes single quotes', () => {
  assert.strictEqual(clients.tomlString('a'), "'a'");
  assert.strictEqual(clients.tomlString("it's"), '"it\'s"');
});

test('MCP body parsing: JSON and SSE; result unwrapping', () => {
  assert.deepStrictEqual(parseBody('{"a":1}', 'application/json'), { a: 1 });
  assert.deepStrictEqual(parseBody('event: message\ndata: {"b":2}\n\n', 'text/event-stream'), { b: 2 });
  assert.strictEqual(unwrapResult({ content: [{ type: 'text', text: 'Error: nope' }] }).ok, false);
  assert.strictEqual(unwrapResult({ content: [{ type: 'text', text: '{"message":"toNumber is required"}' }] }).ok, false);
  const ok = unwrapResult({ content: [{ type: 'text', text: '{"Call":{"Sid":"abc123","Status":"queued"}}' }] });
  assert.strictEqual(ok.ok, true);
  assert.strictEqual(findCallSid(ok.data), 'abc123');
  assert.strictEqual(findStatus(ok.data), 'queued');
});

test('mcp proxy re-reads credentials per request: logout stops it, a new key swaps the client', () => {
  const { makeClientSource } = require('../lib/mcp-proxy');
  let saved = { auth: { token: 'a' } };
  const creds = { load: () => saved };
  class Fake { constructor(auth) { this.auth = auth; } }
  const current = makeClientSource(creds, Fake);
  const first = current();
  assert.strictEqual(first.auth.token, 'a');
  assert.strictEqual(current(), first, 'same credentials reuse the client');
  saved = { auth: { token: 'b' } };
  assert.strictEqual(current().auth.token, 'b', 'rotated key is picked up');
  saved = null;
  assert.strictEqual(current(), null, 'after logout no request is forwarded');
  creds.load = () => { throw new Error('half-written file'); };
  assert.strictEqual(current(), null, 'unreadable credentials count as logged out');
});

test('agents can ask for only the tools they need (toolsets); there is no memory toolset for now', () => {
  const clients = require('../lib/clients');
  assert.strictEqual(clients.normToolsets('voicebot, calls,memory,bogus'), 'voicebot,calls');
  assert.strictEqual(clients.normToolsets(undefined), '');
  const pc = clients.proxyCommand('voicebot,calls');
  assert.deepStrictEqual(pc.args.slice(-2), ['--toolsets', 'voicebot,calls']);
  assert.ok(!clients.proxyCommand().args.includes('--toolsets'));
});

test('no voicebot prompt command (its MCP tool left main in CV-2864); memory commands are gone', () => {
  const { spawnSync } = require('child_process');
  const bin = require('path').join(__dirname, '..', 'bin', 'exotel.js');
  const env = { ...process.env, EXOTEL_AUTH_JSON: JSON.stringify({ token: Buffer.from('k:t').toString('base64'), account_sid: 'acme1', api_domain: 'https://api.in.exotel.com' }), EXOTEL_CONFIG_DIR: '/nonexistent' };
  const run = (args) => spawnSync(process.execPath, [bin, ...args, '--json'], { env, input: '', encoding: 'utf8' });
  assert.notStrictEqual(run(['voicebot', 'prompt', '--bot-id', '1333a954-b9d4-4458-b77b-a1ab91bf719b', '--text', 'You are a friendly receptionist for a clinic.', '--dry-run']).status, 0, 'no voicebot prompt');
  assert.notStrictEqual(run(['memory', 'get', '--phone', '+919876543210']).status, 0, 'no exotel memory command');
  assert.notStrictEqual(run(['voicebot', 'memory', 'on', '--bot-id', 'abc']).status, 0, 'no voicebot memory');
  const help = spawnSync(process.execPath, [bin, '--help'], { env, encoding: 'utf8' }).stdout;
  assert.doesNotMatch(help, /voicebot[^\n]*\bprompt\b/, 'help does not list voicebot prompt');
  const readme = require('fs').readFileSync(require('path').join(__dirname, '..', 'README.md'), 'utf8');
  assert.doesNotMatch(readme, /exotel voicebot[^\n]*\\\| prompt/, 'README does not list voicebot prompt');
});

test('npx fallback is always pinned to this version (the relay holds credentials; never run an unpinned latest)', () => {
  const own = require('../package.json').version;
  for (const ts of [undefined, 'calls']) {
    const pc = clients.proxyCommand(ts, 'linux', () => 'not-installed', () => false);
    assert.strictEqual(pc.command, 'npx');
    assert.ok(pc.args.includes(`exotel-cli@${own}`), JSON.stringify(pc));
    assert.ok(!pc.args.includes('exotel-cli'), 'no unpinned exotel-cli');
  }
});

test('--allow-custom-host: a non-Exotel host is allowed only with a stderr warning; without it, refused', () => {
  const { assertExotelHost, setAllowCustomHost } = require('../lib/rest');
  const prev = process.env.EXOTEL_ALLOW_CUSTOM_HOST;
  const origWrite = process.stderr.write;
  let err = '';
  try {
    delete process.env.EXOTEL_ALLOW_CUSTOM_HOST;
    assert.throws(() => assertExotelHost('https://evil.example.com/mcp'), /Refusing to send/);
    assert.throws(() => assertExotelHost('http://mcp.exotel.com/mcp'), /Refusing to send/);
    assert.throws(() => assertExotelHost('https://mcp.exotel.com.evil.io/mcp'), /Refusing to send/);
    assertExotelHost('https://mcp.exotel.com/mcp');
    // Not a terminal (as for an agent): the variable alone does not unlock it, and the error says what does.
    process.env.EXOTEL_ALLOW_CUSTOM_HOST = '1';
    assert.throws(() => assertExotelHost('https://selfhosted.example.net/mcp'), /pass --allow-custom-host on the command line/);
    setAllowCustomHost(true);
    process.stderr.write = (s) => { err += s; return true; };
    assertExotelHost('https://selfhosted.example.net/mcp');
    assertExotelHost('https://selfhosted.example.net/mcp');
    assertExotelHost('https://mcp.exotel.com/mcp');
    assertExotelHost('http://selfhosted.example.net/mcp');
    assertExotelHost('http://api.in.exotel.com/v1');
  } finally {
    process.stderr.write = origWrite;
    setAllowCustomHost(false);
    if (prev === undefined) delete process.env.EXOTEL_ALLOW_CUSTOM_HOST; else process.env.EXOTEL_ALLOW_CUSTOM_HOST = prev;
  }
  assert.strictEqual((err.match(/https:\/\/selfhosted\.example\.net/g) || []).length, 1, 'warned once per origin');
  assert.match(err, /http:\/\/selfhosted\.example\.net \(not an Exotel host; not encrypted/, 'a scheme downgrade warns again, naming both problems');
  assert.match(err, /http:\/\/api\.in\.exotel\.com \(not encrypted \(plain HTTP\)\)/, 'plain-HTTP Exotel host: only the encryption problem');
  assert.doesNotMatch(err, /mcp\.exotel\.com/, 'no warning for https Exotel');
});

test('exotel init refreshes entries it wrote itself (moves the pin), keeps hand-written ones without --force', () => {
  const fs = require('fs'); const os = require('os');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'exo-init-'));
  const file = path.join(dir, 'mcp.json');
  const want = { command: 'npx', args: ['-y', 'exotel-cli@9.9.9', 'mcp', 'proxy'] };
  const write = (entry) => fs.writeFileSync(file, JSON.stringify({ mcpServers: { exotel: entry } }));
  const read = () => JSON.parse(fs.readFileSync(file, 'utf8')).mcpServers.exotel;
  write({ command: 'npx', args: ['-y', 'exotel-cli', 'mcp', 'proxy'] });              // 0.1.x/0.2.0-beta: unpinned
  assert.strictEqual(clients.writeJsonEntry(file, 'mcpServers', 'exotel', want, {}).status, 'replaced');
  assert.deepStrictEqual(read(), want);
  assert.strictEqual(clients.writeJsonEntry(file, 'mcpServers', 'exotel', want, {}).status, 'exists', 'same entry: no rewrite');
  write({ command: 'cmd', args: ['/c', 'exotel', 'mcp', 'proxy'] });                    // Windows, installed exotel
  assert.strictEqual(clients.writeJsonEntry(file, 'mcpServers', 'exotel', want, {}).status, 'replaced');
  const mine = { command: 'node', args: ['/opt/my-relay.js'] };                          // hand-written by the user
  write(mine);
  assert.strictEqual(clients.writeJsonEntry(file, 'mcpServers', 'exotel', want, {}).status, 'exists');
  assert.deepStrictEqual(read(), mine, 'hand-written entry untouched without --force');
  assert.strictEqual(clients.writeJsonEntry(file, 'mcpServers', 'exotel', want, { force: true }).status, 'replaced');
  // Refreshing keeps what the user added (env) and moves the pin.
  write({ command: 'npx', args: ['-y', 'exotel-cli@0.1.6', 'mcp', 'proxy'], env: { EXOTEL_PROFILE: 'work' } });
  assert.strictEqual(clients.writeJsonEntry(file, 'mcpServers', 'exotel', want, {}).status, 'replaced');
  assert.deepStrictEqual(read(), { ...want, env: { EXOTEL_PROFILE: 'work' } }, 'env kept, pin moved');
  // Only the exact commands this CLI writes count as its own; look-alikes need --force.
  const own = (c, a) => clients.isOwnRelay(c, a);
  assert.ok(own('exotel', ['mcp', 'proxy']));
  assert.ok(own('exotel', ['mcp', 'proxy', '--toolsets', 'calls']));
  assert.ok(own('npx', ['-y', 'exotel-cli', 'mcp', 'proxy']));
  assert.ok(own('npx', ['-y', 'exotel-cli@0.2.0', 'mcp', 'proxy', '--toolsets', 'calls,legs']));
  assert.ok(own('cmd', ['/c', 'exotel.cmd', 'mcp', 'proxy']));
  assert.ok(own('cmd', ['/c', 'npx', '-y', 'exotel-cli@0.2.0', 'mcp', 'proxy']));
  assert.ok(!own('uvx', ['mcp-proxy', '--name', 'exotel']), 'uvx mcp-proxy named exotel');
  assert.ok(!own('node', ['/home/me/exotel-cli/my-proxy.js', '--mcp']), 'own script in an exotel-cli folder');
  assert.ok(!own('npx', ['-y', 'exotel-cli-fork', 'mcp', 'proxy']), 'different package');
  assert.ok(!own('exotel', ['mcp', 'proxy', '--url', 'https://x']), 'extra arguments');
  assert.ok(!own('exotel', ['calls', 'list']));
  assert.ok(!own('npx', ['-y', 'exotel-cli@next', 'mcp', 'proxy']), 'dist-tag pin is a hand choice');
  assert.ok(own('npx', ['-y', 'exotel-cli@0.3.0-beta.1', 'mcp', 'proxy']));
  // claude mcp get output and Codex TOML are parsed, not pattern-matched.
  const g = clients.parseClaudeGet('exotel:\n  Scope: Project config (shared via .mcp.json)\n  Status: ✓ Connected\n  Type: stdio\n'
    + '  Command: npx\n  Args: -y exotel-cli@0.1.6 mcp proxy\n  Environment:\n    EXOTEL_PROFILE=work\n\nTo remove this server, run: claude mcp remove exotel -s project');
  assert.deepStrictEqual(g, { command: 'npx', args: ['-y', 'exotel-cli@0.1.6', 'mcp', 'proxy'], scope: 'project', env: ['EXOTEL_PROFILE=work'] });
  const t = clients.parseTomlCommand(['[mcp_servers.exotel]', "command = 'npx'", "args = ['-y', 'exotel-cli@0.1.6', 'mcp', 'proxy']", 'startup_timeout_ms = 20000']);
  assert.deepStrictEqual(t, { command: 'npx', args: ['-y', 'exotel-cli@0.1.6', 'mcp', 'proxy'] });
  fs.rmSync(dir, { recursive: true, force: true });
});

test('Windows: agents start the relay through cmd /c (exotel and npx are .cmd shims there)', () => {
  const win = clients.proxyCommand(undefined, 'win32');
  assert.strictEqual(win.command, 'cmd');
  assert.deepStrictEqual(win.args.slice(0, 1), ['/c']);
  assert.deepStrictEqual(win.args.slice(-2), ['mcp', 'proxy']);
  const unix = clients.proxyCommand(undefined, 'linux');
  assert.notStrictEqual(unix.command, 'cmd');
  assert.deepStrictEqual(unix.args.slice(-2), ['mcp', 'proxy']);
});

test('voice-ai event handlers send actions only to plain leg SIDs, never a path taken from an event body', async () => {
  const { legActor } = require('../lib/commands/voice-ai');
  const sent = [];
  const act = legActor({ account_sid: 'acct', token: 'dA==', api_domain: 'https://api.in.exotel.com' }, async (req) => { sent.push(req); return { ok: true, status: 200 }; });
  for (const bad of ['../../../v2/accounts/acct/trunks', 'a/b', 'abc?x=1', '', undefined, 'x'.repeat(65)]) {
    const r = await act(bad, '<Flow><Answer/></Flow>', 'answer');
    assert.strictEqual(r.ok, false, `refused: ${bad}`);
  }
  assert.strictEqual(sent.length, 0, 'nothing was sent for a bad leg SID');
  const r = await act('a1b2c3d4e5f6_leg-1', '<Flow><Answer/></Flow>', 'answer');
  assert.strictEqual(r.status, 200);
  assert.strictEqual(sent.length, 1);
  assert.strictEqual(sent[0].url, 'https://cpaas-api.in.exotel.com/v2/accounts/acct/legs/a1b2c3d4e5f6_leg-1/actions');
  assert.ok(sent[0].approved, 'sent as an approved action');
});

test('voicebot create without --wait points at a command that exists', () => {
  const src = fs.readFileSync(path.join(__dirname, '..', 'lib', 'voicebot.js'), 'utf8');
  assert.ok(!/voicebot create --status/.test(src), 'there is no `voicebot create --status`');
  assert.match(src, /exotel mcp call exotel_voicebot_creation_status generationId=/);
});

test('logout removes a VoiceBot-only credentials file (no key:token pair)', () => {
  const { spawnSync } = require('child_process');
  const home = tmp();
  const dir = path.join(home, '.config', 'exotel');
  fs.mkdirSync(dir, { recursive: true });
  const file = path.join(dir, 'credentials.json');
  fs.writeFileSync(file, JSON.stringify({ voicebot_account_id: 'acme1', voicebot_api_token: 'VBTOKEN123' }), { mode: 0o600 });
  const env = { ...process.env, HOME: home, USERPROFILE: home, EXOTEL_CONFIG_DIR: dir, NODE_NO_WARNINGS: '1' };
  for (const k of Object.keys(env)) if (/^EXOTEL_/.test(k) && k !== 'EXOTEL_CONFIG_DIR') delete env[k];
  const r = spawnSync(process.execPath, [path.join(__dirname, '..', 'bin', 'exotel.js'), 'logout', '--keep-agents', '--json'], { env, encoding: 'utf8' });
  assert.strictEqual(r.status, 0, r.stdout + r.stderr);
  assert.strictEqual(JSON.parse(r.stdout).ok, true);
  assert.strictEqual(fs.existsSync(file), false, 'credentials file is removed');
});

test('upgrade from 0.1.x: init replaces agent entries that carry the token (no --force) and the backup holds no token; logout with EXOTEL_* env set still scrubs backups', () => {
  const { spawnSync } = require('child_process');
  const home = tmp();
  const base = { ...process.env };
  for (const k of Object.keys(base)) if (/^path$/i.test(k)) delete base[k];
  const env = { ...base, HOME: home, USERPROFILE: home, APPDATA: path.join(home, 'AppData', 'Roaming'), PATH: path.dirname(process.execPath), EXOTEL_CONFIG_DIR: path.join(home, '.config', 'exotel'), NODE_NO_WARNINGS: '1' };
  for (const k of Object.keys(env)) if (/^EXOTEL_/.test(k) && k !== 'EXOTEL_CONFIG_DIR') delete env[k];
  delete env.CODEX_HOME;
  const bin = path.join(__dirname, '..', 'bin', 'exotel.js');
  const run = (args, extra = {}) => spawnSync(process.execPath, [bin, ...args, '--json'], { env: { ...env, ...extra }, cwd: home, input: '', encoding: 'utf8' });
  const b64 = Buffer.from('KEYabcdef012345:TESTTOKEN0123456789abcdef').toString('base64');
  const authJson = JSON.stringify({ token: b64, account_sid: 'acme1', api_domain: 'https://api.in.exotel.com' });
  // What 0.1.x wrote: the whole credentials JSON as an Authorization header.
  fs.mkdirSync(path.join(home, '.cursor'), { recursive: true });
  fs.writeFileSync(path.join(home, '.cursor', 'mcp.json'), JSON.stringify({ mcpServers: { exotel: { url: 'https://mcp.exotel.com/mcp', headers: { Authorization: authJson } }, other: { url: 'https://o' } } }, null, 2));
  fs.mkdirSync(path.join(home, '.codex'), { recursive: true });
  fs.writeFileSync(path.join(home, '.codex', 'config.toml'), `[mcp_servers.exotel]\nurl = 'https://mcp.exotel.com/mcp'\nhttp_headers = { "Authorization" = ${JSON.stringify(authJson)} }\n\n[mcp_servers.other]\nurl = "https://o"\n`);
  const walk = (d) => fs.readdirSync(d, { withFileTypes: true }).flatMap((e) => (e.isDirectory() ? walk(path.join(d, e.name)) : [path.join(d, e.name)]));
  const leaks = () => walk(home).filter((f) => !f.endsWith(path.join('exotel', 'credentials.json'))).filter((f) => fs.readFileSync(f, 'utf8').includes(b64));
  const r = run(['mcp', 'install', '--client', 'cursor,codex'], { EXOTEL_AUTH_JSON: authJson });
  assert.strictEqual(r.status, 0, r.stdout + r.stderr);
  const cursor = JSON.parse(fs.readFileSync(path.join(home, '.cursor', 'mcp.json'), 'utf8'));
  assert.deepStrictEqual(cursor.mcpServers.exotel.args.slice(-2), ['mcp', 'proxy'], 'old entry replaced without --force');
  assert.ok(cursor.mcpServers.other, 'other servers kept');
  assert.match(fs.readFileSync(path.join(home, '.codex', 'config.toml'), 'utf8'), /'mcp', 'proxy'/);
  assert.deepStrictEqual(leaks(), [], 'neither the configs nor their backups keep the old token');
  // A backup made by an older run still holds it; logout must scrub it even though EXOTEL_* env vars are the login.
  const old = path.join(home, '.cursor', 'mcp.json.bak-2026-11-03T10-00-00-000Z');
  fs.writeFileSync(old, JSON.stringify({ mcpServers: { exotel: { headers: { Authorization: authJson } } } }));
  assert.strictEqual(run(['logout'], { EXOTEL_AUTH_JSON: authJson }).status, 0);
  assert.deepStrictEqual(leaks(), [], 'logout scrubs backups using the env credentials too');
});

test('trunk_sid is read from the v2 envelope', () => {
  const { trunkSidOf } = require('../lib/commands/trunk');
  // Shape from the Exotel SIP trunking docs (create trunk response).
  const documented = { request_id: 'r1', method: 'POST', http_code: 200, response: { code: 200, error_data: null, status: 'success', data: { trunk_name: 'ai_trunk', trunk_sid: 'trmum1abc', status: 'active' } } };
  assert.strictEqual(trunkSidOf(documented), 'trmum1abc');
  assert.strictEqual(trunkSidOf({ response: [documented.response] }), 'trmum1abc');
  assert.strictEqual(trunkSidOf({ trunk_sid: 'trmum1abc' }), 'trmum1abc');
  assert.strictEqual(trunkSidOf({ response: { data: {} } }), null);
});

test('call status lookups: a failure says why and is not the call result', async () => {
  const progress = require('../lib/progress');
  const e = new TypeError('fetch failed');
  e.cause = { code: 'ECONNREFUSED' };
  assert.strictEqual(progress.errorText(e), 'fetch failed (ECONNREFUSED)');
  assert.match(require('../lib/rest').withCause(new TypeError('fetch failed', { cause: { code: 'ENOTFOUND' } })).message, /ENOTFOUND/);
  let n = 0;
  process.env.EXOTEL_QUIET = '1';
  try {
    const r = await progress.follow(async () => {
      if (++n === 1) throw new Error('HTTP 403: Forbidden');
      return { status: 'completed', data: {} };
    }, { timeoutSec: 5, intervalMs: 1 });
    assert.strictEqual(r.status, 'completed', 'one failed lookup does not end the wait');
    const t = await progress.follow(async () => { throw new Error('HTTP 401: Unauthorized'); }, { timeoutSec: 0.05, intervalMs: 1 });
    assert.strictEqual(t.status, 'timeout');
    assert.strictEqual(t.lastError, 'HTTP 401: Unauthorized', 'the reason is kept for the result');
  } finally {
    delete process.env.EXOTEL_QUIET;
  }
});

test('toolsets: an older exotel on PATH is not used (it would refuse --toolsets); mcp config honours --toolsets', () => {
  const clients = require('../lib/clients');
  const own = require('../package.json').version;
  const pc = clients.proxyCommand('calls', 'linux', () => '0.1.6');
  assert.strictEqual(pc.command, 'npx');
  assert.ok(pc.args.includes(`exotel-cli@${own}`), JSON.stringify(pc));
  const { spawnSync } = require('child_process');
  const r = spawnSync(process.execPath, [path.join(__dirname, '..', 'bin', 'exotel.js'), 'mcp', 'config', '--toolsets', 'voicebot', '--json'], { encoding: 'utf8' });
  assert.deepStrictEqual(JSON.parse(r.stdout).mcpServers.exotel.args.slice(-2), ['--toolsets', 'voicebot']);
});

test('--caller-id: a failed ExoPhone lookup warns and calls anyway (it only refuses a number known not to be yours)', async () => {
  const keep = { j: process.env.EXOTEL_AUTH_JSON, h: process.env.EXOTEL_ALLOW_CUSTOM_HOST };
  process.env.EXOTEL_AUTH_JSON = JSON.stringify({ token: Buffer.from('k:t').toString('base64'), account_sid: 'acme1', api_domain: 'https://127.0.0.1:1' });
  process.env.EXOTEL_ALLOW_CUSTOM_HOST = '1';
  try {
    assert.strictEqual(await require('../lib/guided').callerId({ 'caller-id': '+918000000000' }), '+918000000000');
  } finally {
    for (const [k, v] of [['EXOTEL_AUTH_JSON', keep.j], ['EXOTEL_ALLOW_CUSTOM_HOST', keep.h]]) if (v === undefined) delete process.env[k]; else process.env[k] = v;
  }
});

test('codex: init refreshes its own entry, keeps the user\'s other keys, leaves look-alikes alone', () => {
  const prevHome = process.env.CODEX_HOME;
  const prevPath = process.env.PATH;
  process.env.CODEX_HOME = tmp();
  // No `exotel` on PATH, so the npx form (with its pinned version) is always the one written.
  process.env.PATH = process.platform === 'win32' ? tmp() : ['/bin', '/usr/bin'].join(path.delimiter);
  try {
    const file = path.join(process.env.CODEX_HOME, 'config.toml');
    const own = require('../package.json').version;
    fs.writeFileSync(file, "[mcp_servers.exotel]\ncommand = 'npx'\nargs = ['-y', 'exotel-cli', 'mcp', 'proxy']\nstartup_timeout_ms = 20000\n\n[mcp_servers.other]\nurl = 'https://o'\n");
    let [r] = clients.install(['codex'], { url: 'https://mcp.exotel.com/mcp' });
    assert.strictEqual(r.status, 'replaced');
    const toml = fs.readFileSync(file, 'utf8');
    assert.match(toml, /startup_timeout_ms = 20000/, 'user key kept');
    assert.match(toml, /\[mcp_servers\.other\]/);
    assert.ok(!/'exotel-cli',/.test(toml), 'no unpinned exotel-cli left');
    assert.ok(toml.includes(`'exotel-cli@${own}'`), 'pinned to this version');
    [r] = clients.install(['codex'], { url: 'https://mcp.exotel.com/mcp' });
    assert.strictEqual(r.status, 'exists', 'second run: already up to date');
    fs.writeFileSync(file, "[mcp_servers.exotel]\ncommand = 'uvx'\nargs = ['mcp-proxy', '--name', 'exotel']\n");
    [r] = clients.install(['codex'], { url: 'https://mcp.exotel.com/mcp' });
    assert.strictEqual(r.status, 'exists');
    assert.match(fs.readFileSync(file, 'utf8'), /'uvx'/, 'look-alike untouched without --force');
  } finally {
    process.env.PATH = prevPath;
    if (prevHome === undefined) delete process.env.CODEX_HOME; else process.env.CODEX_HOME = prevHome;
  }
});

test('claude code: init compares first, refreshes its own entry in the same scope with its env, skips look-alikes', { skip: process.platform === 'win32' }, () => {
  const bin = tmp();
  const log = path.join(bin, 'calls.log');
  const own = require('../package.json').version;
  const fake = (getOutput) => fs.writeFileSync(path.join(bin, 'claude'),
    `#!/bin/sh\necho "$@" >> '${log}'\nif [ "$2" = get ]; then\ncat <<'OUT'\n${getOutput}\nOUT\nexit 0\nfi\nexit 0\n`, { mode: 0o755 });
  const prevPath = process.env.PATH;
  process.env.PATH = [bin, "/bin", "/usr/bin"].join(path.delimiter); // no `exotel` on PATH: the npx path is always taken
  const run = (opts = {}) => { fs.writeFileSync(log, ''); const [r] = clients.install(['claude-code'], { url: 'https://mcp.exotel.com/mcp', ...opts }); return [r, fs.readFileSync(log, 'utf8')]; };
  try {
    const pc = clients.proxyCommand(undefined);
    fake(`exotel:\n  Scope: User config\n  Command: ${pc.command}\n  Args: ${pc.args.join(' ')}`);
    let [r, calls] = run();
    assert.strictEqual(r.status, 'exists', 'identical: nothing removed or added');
    assert.doesNotMatch(calls, /mcp (add|remove)/);
    fake('exotel:\n  Scope: Project config (shared via .mcp.json)\n  Command: npx\n  Args: -y exotel-cli mcp proxy\n  Environment:\n    EXOTEL_PROFILE=work');
    [r, calls] = run({ scope: 'project' });
    assert.strictEqual(r.status, 'replaced');
    assert.match(calls, /mcp remove exotel -s project/, 'removed from the scope it lives in');
    assert.match(calls, /mcp add exotel --scope project -e EXOTEL_PROFILE=work -- /, 'same scope, env kept');
    assert.match(calls, new RegExp(`exotel-cli@${own.replace(/\./g, '\\.')} mcp proxy`));
    fake('exotel:\n  Scope: User config\n  Command: uvx\n  Args: mcp-proxy --name exotel');
    [r, calls] = run();
    assert.strictEqual(r.status, 'exists');
    assert.doesNotMatch(calls, /mcp (add|remove)/, 'look-alike untouched without --force');
  } finally {
    process.env.PATH = prevPath;
  }
});

test('init refresh: never downgrades a newer pin, keeps the user\'s --toolsets unless a new one is given', () => {
  const dir = tmp();
  const file = path.join(dir, 'mcp.json');
  const own = require('../package.json').version;
  const write = (entry) => fs.writeFileSync(file, JSON.stringify({ mcpServers: { exotel: entry } }));
  const read = () => JSON.parse(fs.readFileSync(file, 'utf8')).mcpServers.exotel;
  const make = (ts) => clients.proxyCommand(ts, 'linux', () => 'not-installed', () => false);
  write({ command: 'npx', args: ['-y', 'exotel-cli@99.0.0', 'mcp', 'proxy'] });
  let r = clients.writeJsonEntry(file, 'mcpServers', 'exotel', make, {});
  assert.strictEqual(r.status, 'exists');
  assert.match(r.hint, /newer exotel-cli@99\.0\.0/);
  assert.deepStrictEqual(read().args, ['-y', 'exotel-cli@99.0.0', 'mcp', 'proxy'], 'newer pin untouched');
  write({ command: 'npx', args: ['-y', 'exotel-cli@0.1.6', 'mcp', 'proxy', '--toolsets', 'voicebot'] });
  r = clients.writeJsonEntry(file, 'mcpServers', 'exotel', make, {});
  assert.strictEqual(r.status, 'replaced');
  assert.deepStrictEqual(read().args, ['-y', `exotel-cli@${own}`, 'mcp', 'proxy', '--toolsets', 'voicebot'], 'toolsets kept, pin moved');
  r = clients.writeJsonEntry(file, 'mcpServers', 'exotel', make, { toolsets: 'calls' });
  assert.deepStrictEqual(read().args.slice(-2), ['--toolsets', 'calls'], 'a new --toolsets wins');
  r = clients.writeJsonEntry(file, 'mcpServers', 'exotel', make, { toolsets: 'all' });
  assert.deepStrictEqual(read().args.slice(-2), ['mcp', 'proxy'], '--toolsets all clears the list');
  assert.strictEqual(clients.cmpVersion('0.2.0', '0.2.0-beta.2'), 1);
  assert.strictEqual(clients.cmpVersion('0.10.0', '0.9.9'), 1);
  assert.strictEqual(clients.cmpVersion('0.1.6', '0.2.0'), -1);
});

test('claude code: dry-run tells the truth; a failed add after remove puts the old entry back', { skip: process.platform === 'win32' }, () => {
  const bin = tmp();
  const log = path.join(bin, 'calls.log');
  const fake = (getOutput, failAdd) => fs.writeFileSync(path.join(bin, 'claude'),
    `#!/bin/sh\necho "$@" >> '${log}'\nif [ "$2" = get ]; then\ncat <<'OUT'\n${getOutput}\nOUT\nexit 0\nfi\n`
    + (failAdd ? `if [ "$2" = add ] && echo "$@" | grep -q 'exotel-cli@'; then echo boom >&2; exit 1; fi\n` : '') + 'exit 0\n', { mode: 0o755 });
  const prevPath = process.env.PATH;
  process.env.PATH = [bin, "/bin", "/usr/bin"].join(path.delimiter); // no `exotel` on PATH: the npx path is always taken
  try {
    fake('exotel:\n  Scope: User config\n  Command: uvx\n  Args: mcp-proxy --name exotel');
    let [r] = clients.install(['claude-code'], { url: 'https://mcp.exotel.com/mcp', dryRun: true });
    assert.strictEqual(r.status, 'exists', 'dry-run of a hand-written entry: exists, not would-replace');
    fs.writeFileSync(log, '');
    fake('exotel:\n  Scope: Local config\n  Command: npx\n  Args: -y exotel-cli mcp proxy', true);
    [r] = clients.install(['claude-code'], { url: 'https://mcp.exotel.com/mcp' });
    const calls = fs.readFileSync(log, 'utf8');
    {
      assert.strictEqual(r.status, 'error');
      assert.strictEqual(r.restored, true, 'old entry restored');
      assert.match(calls, /mcp add exotel --scope local -- npx -y exotel-cli mcp proxy/);
    }
  } finally {
    process.env.PATH = prevPath;
  }
});

test('refresh guards: semver order, installed exotel newer, explicit other scope, undecodable TOML', { skip: false }, () => {
  const c = clients.cmpVersion;
  assert.strictEqual(c('0.3.0-beta.10', '0.3.0-beta.2'), 1);
  assert.strictEqual(c('1.0.0-rc.1', '1.0.0'), -1);
  assert.strictEqual(c('0.2.1+build.5', '0.2.1'), 0);
  assert.strictEqual(c('1.0.0-alpha', '1.0.0-alpha.1'), -1);
  assert.strictEqual(c('1.0.0-1', '1.0.0-alpha'), -1, 'numeric identifiers sort before alphanumeric');
  const own = require('../package.json').version;
  const entry = { command: 'exotel', args: ['mcp', 'proxy', '--toolsets', 'calls'] };
  const newer = clients.refreshPlan(entry, undefined, () => '99.0.0');
  assert.strictEqual(newer.own, false, 'installed exotel is newer: hands off');
  assert.match(newer.newerHint, /installed exotel 99\.0\.0, newer than this CLI/);
  assert.match(clients.refreshPlan({ command: 'npx', args: ['-y', 'exotel-cli@99.0.0', 'mcp', 'proxy'] }).newerHint, /pinned to newer exotel-cli@99\.0\.0/);
  assert.deepStrictEqual(clients.refreshPlan(entry, undefined, () => own), { own: true, toolsets: 'calls' });
  assert.deepStrictEqual(clients.refreshPlan(entry, undefined, () => ''), { own: true, toolsets: 'calls' }, 'version unknown: refresh');
  const t = clients.parseTomlCommand(['[mcp_servers.exotel]', 'command = "C:\\\\tools\\\\relay\\e"', "args = ['mcp', 'proxy']"]);
  assert.ok(!clients.isOwnRelay(t.command, t.args), 'undecodable TOML string: not ours, no throw');
});

test('claude code: an explicit --scope different from where the entry lives is not moved without --force', { skip: process.platform === 'win32' }, () => {
  const bin = tmp();
  const log = path.join(bin, 'calls.log');
  fs.writeFileSync(path.join(bin, 'claude'), `#!/bin/sh\necho "$@" >> '${log}'\nif [ "$2" = get ]; then\ncat <<'OUT'\nexotel:\n  Scope: User config\n  Command: npx\n  Args: -y exotel-cli mcp proxy\nOUT\nexit 0\nfi\nexit 0\n`, { mode: 0o755 });
  const prevPath = process.env.PATH;
  process.env.PATH = [bin, '/bin', '/usr/bin'].join(path.delimiter);
  try {
    fs.writeFileSync(log, '');
    let [r] = clients.install(['claude-code'], { url: 'https://mcp.exotel.com/mcp', scope: 'project' });
    assert.strictEqual(r.status, 'exists');
    assert.match(r.hint, /user scope; pass --force to move it to project scope/);
    assert.doesNotMatch(fs.readFileSync(log, 'utf8'), /mcp (add|remove)/);
    [r] = clients.install(['claude-code'], { url: 'https://mcp.exotel.com/mcp' });
    assert.strictEqual(r.status, 'replaced', 'no --scope: refreshed where it lives');
    assert.match(fs.readFileSync(log, 'utf8'), /mcp add exotel --scope user /);
  } finally {
    process.env.PATH = prevPath;
  }
});

test('claude code: a project-scope entry (shared .mcp.json) is refreshed only with --scope project', { skip: process.platform === 'win32' }, () => {
  const bin = tmp();
  const log = path.join(bin, 'calls.log');
  fs.writeFileSync(path.join(bin, 'claude'), `#!/bin/sh\necho "$@" >> '${log}'\nif [ "$2" = get ]; then\ncat <<'OUT'\nexotel:\n  Scope: Project config (shared via .mcp.json)\n  Command: npx\n  Args: -y exotel-cli@0.1.6 mcp proxy\nOUT\nexit 0\nfi\nexit 0\n`, { mode: 0o755 });
  const prevPath = process.env.PATH;
  process.env.PATH = [bin, '/bin', '/usr/bin'].join(path.delimiter);
  try {
    fs.writeFileSync(log, '');
    let [r] = clients.install(['claude-code'], { url: 'https://mcp.exotel.com/mcp' });
    assert.strictEqual(r.status, 'exists');
    assert.match(r.hint, /--scope project/);
    assert.doesNotMatch(fs.readFileSync(log, 'utf8'), /mcp (add|remove)/);
    [r] = clients.install(['claude-code'], { url: 'https://mcp.exotel.com/mcp', scope: 'project' });
    assert.strictEqual(r.status, 'replaced');
    assert.match(fs.readFileSync(log, 'utf8'), /mcp add exotel --scope project /);
  } finally {
    process.env.PATH = prevPath;
  }
});
