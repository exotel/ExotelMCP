'use strict';
// Real-time call events (docs.exotel.com/voice-apis/implementing-your-https-event-endpoint-for-real-time-call-events):
// Exotel POSTs JSON to your HTTPS endpoint, waits ~1 s for any 2xx, retries up to 3 attempts on 408/429/5xx/timeouts.
// Basic Auth (configured by Exotel support) or a secret path token; see authFromEnv. Source IPs below.
const http = require('http');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const EXOTEL_SOURCE_IPS = ['35.154.174.161', '13.233.217.51', '98.130.5.99'];

/** Constant-time string comparison: both sides are hashed first, so neither the content nor the length leaks. */
function sameSecret(a, b) {
  const h = (x) => crypto.createHash('sha256').update(String(x), 'utf8').digest();
  return crypto.timingSafeEqual(h(a), h(b));
}

function checkBasic(header, user, pass) {
  if (!user) return true;
  if (!header || !header.startsWith('Basic ')) return false;
  return sameSecret(Buffer.from(header.slice(6), 'base64').toString('utf8'), `${user}:${pass}`);
}

const TOKEN_RE = /^[A-Za-z0-9_-]{16,128}$/;
const TOKEN_FILE = 'events-token';

/**
 * How the local receiver authenticates, without side effects: 'basic' (EXOTEL_EVENTS_USER + EXOTEL_EVENTS_PASS),
 * 'none' (--no-auth) or 'token' (the default: a secret first path segment, https://<tunnel>/<token>/…).
 */
function authMode(flags = {}, env = process.env) {
  const { CliError, EXIT } = require('./io');
  const user = env.EXOTEL_EVENTS_USER;
  const pass = env.EXOTEL_EVENTS_PASS;
  if (Boolean(user) !== Boolean(pass)) throw new CliError('Basic auth needs both EXOTEL_EVENTS_USER and EXOTEL_EVENTS_PASS. Set both, or neither.', EXIT.USAGE);
  if (flags['no-auth']) return 'none';
  return user ? 'basic' : 'token';
}

/**
 * Auth for the event receiver (`events listen`, `voice-ai … --listen`, `voice-ai inbound`). The port sits behind a
 * public tunnel, so it is never open by default:
 *   - EXOTEL_EVENTS_USER / EXOTEL_EVENTS_PASS: Basic auth (Exotel support sends it on your event endpoint);
 *   - otherwise a secret path token: EXOTEL_EVENTS_TOKEN, or one generated once and kept in the config directory
 *     (mode 0600), so the URL given to Exotel support stays valid across runs. Only requests whose path starts with
 *     /<token> are accepted (POSTs and WebSocket upgrades alike); the prefix is removed before the upgrade reaches
 *     the local bot. The scaffold servers' /exotel/events/<token> path is accepted too, so one attached URL works
 *     with both;
 *   - --no-auth: anyone who finds the tunnel URL can post fake events and open the bot's WebSocket.
 */
function authFromEnv(flags = {}, env = process.env) {
  const { info } = require('./io');
  const mode = authMode(flags, env);
  if (mode === 'basic') return { basicUser: env.EXOTEL_EVENTS_USER, basicPass: env.EXOTEL_EVENTS_PASS };
  if (mode === 'none') {
    info('Warning: --no-auth: the event receiver accepts any POST and WebSocket upgrade. Anyone with your tunnel URL could send fake events or reach your bot.');
    return { noAuth: true };
  }
  return { token: eventsToken(env) };
}

/** EXOTEL_EVENTS_TOKEN, or the saved token (created on first use, printed once). */
function eventsToken(env = process.env) {
  const { CliError, EXIT, warn } = require('./io');
  if (env.EXOTEL_EVENTS_TOKEN) {
    if (!TOKEN_RE.test(env.EXOTEL_EVENTS_TOKEN)) throw new CliError('EXOTEL_EVENTS_TOKEN must be 16-128 characters of A-Z a-z 0-9 _ -', EXIT.USAGE);
    return env.EXOTEL_EVENTS_TOKEN;
  }
  const creds = require('./credentials');
  const file = path.join(creds.configDir(), TOKEN_FILE);
  try {
    const t = fs.readFileSync(file, 'utf8').trim();
    if (TOKEN_RE.test(t)) {
      creds.tighten(file);
      return t;
    }
  } catch { /* not created yet */ }
  const t = crypto.randomBytes(24).toString('base64url');
  fs.mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 });
  fs.writeFileSync(file, `${t}\n`, { mode: 0o600 });
  fs.chmodSync(file, 0o600);
  warn(`Generated a secret for the event receiver: ${t}\n  Saved in ${file} (reused on every run; delete the file to rotate it, or set EXOTEL_EVENTS_TOKEN).`);
  return t;
}

/**
 * Auth for a receiver that also serves the bot's WebSocket (--ws-proxy): like authFromEnv, and in Basic mode the path
 * token too, since Exotel's StartStream cannot send Basic credentials on the stream URL.
 */
function authForWsProxy(flags = {}, env = process.env) {
  const a = authFromEnv(flags, env);
  return a.basicUser ? { ...a, token: eventsToken(env) } : a;
}

/**
 * The bot URL for StartStream when the WebSocket goes through the receiver (--ws-proxy): it must use the --events
 * host (else the stream would bypass the tunnel), and it carries the path token unless auth is off. Throws otherwise.
 */
function proxiedStreamUrl(streamUrl, eventsUrl, token) {
  const { CliError, EXIT } = require('./io');
  if (!sameHost(streamUrl, eventsUrl)) {
    let host = '<events host>';
    try { host = new URL(eventsUrl).host; } catch { /* shown as a placeholder */ }
    throw new CliError(`--ws-proxy serves your bot's WebSocket through the --events tunnel, so --stream-url must use the same host as --events (wss://${host}/<bot path>). `
      + 'Use that host in --stream-url, or drop --ws-proxy if your bot has its own public wss:// URL.', EXIT.USAGE);
  }
  return token ? withToken(streamUrl, token) : streamUrl;
}

/** https://host/events → https://host/<token>/events (the token is the first path segment). */
function withToken(url, token) {
  const u = new URL(url);
  // Already carries the token (the URL as attached by support, or the scaffold's /exotel/events/<token>): leave it.
  if (u.pathname.split('/')[1] === token || u.pathname === `/exotel/events/${token}`) return url;
  const user = u.username ? `${u.username}${u.password ? `:${u.password}` : ''}@` : '';
  return `${u.protocol}//${user}${u.host}/${token}${u.pathname}${u.search}${u.hash}`;
}

/** Whether two URLs reach the same public host (so the bot's WebSocket goes through the receiver's tunnel). */
function sameHost(a, b) {
  try {
    return new URL(a).host.toLowerCase() === new URL(b).host.toLowerCase();
  } catch {
    return false;
  }
}

/** req.url without its first path segment when that segment is the token, else null. */
function stripToken(req, token) {
  // The `exotel events scaffold` servers use /exotel/events/<token>: accept a URL attached for them as well.
  const s = /^\/exotel\/events\/([^/?#]*)([?#].*)?$/s.exec(req.url || '');
  if (s && sameSecret(s[1], token)) return `/${s[2] || ''}`;
  const m = /^\/([^/?#]*)(.*)$/s.exec(req.url || '');
  if (!m || !sameSecret(m[1], token)) return null;
  return m[2].startsWith('/') ? m[2] : `/${m[2]}`;
}

/**
 * The request URL to hand on when the request is allowed (token prefix removed), or null. With Basic auth, event
 * POSTs need Basic; a WebSocket upgrade ({@code upgrade}) may instead carry the path token, because Exotel's
 * StartStream connects to the bot's wss:// URL without the Basic credentials.
 */
function authorize(req, { basicUser, basicPass, token }, upgrade = false) {
  if (basicUser) {
    if (checkBasic(req.headers.authorization, basicUser, basicPass)) return req.url;
    return upgrade && token ? stripToken(req, token) : null;
  }
  if (token) return stripToken(req, token);
  return req.url;
}

/**
 * A refused request is otherwise invisible, and Exotel does not retry a 401: say so on stderr (even with --json),
 * at most once a minute, without the secret itself.
 */
const last401 = { post: 0, upgrade: 0 }; // separate limits: a POST notice must not hide a stream refusal
function note401({ basicUser, token }, now = Date.now(), upgrade = false) {
  const kind = upgrade ? 'upgrade' : 'post';
  if (now - last401[kind] < 60000) return false;
  last401[kind] = now;
  const tokenFile = (() => { try { return path.join(require('./credentials').configDir(), TOKEN_FILE); } catch { return TOKEN_FILE; } })();
  if (upgrade) {
    require('./io').warn('exotel events: refused a WebSocket (stream) connection without the secret path (401; the caller hears silence). '
      + `The stream URL must be wss://<your tunnel>/<token>/<bot path> with the token from EXOTEL_EVENTS_TOKEN or ${tokenFile}.`);
    return true;
  }
  require('./io').warn(basicUser
    ? 'exotel events: refused an event without the Basic credentials (401; Exotel does not retry it). Configure the same user/password for this event URL with Exotel.'
    : `exotel events: refused a request without the secret path (401; Exotel does not retry it). The URL must be https://<your tunnel>/<token>/… with the token from EXOTEL_EVENTS_TOKEN or ${tokenFile}. `
      + 'Event URLs set up with exotel-cli 0.2.0 (including inbound DIDs attached by Exotel support) need the token added: ask support to re-attach the new URL, and run with --no-auth only until then.');
  return true;
}

/** Local receiver: acks immediately (200), then prints/forwards the event. Refuses to start with no auth unless noAuth. */
function listen({ port = 8080, host = '127.0.0.1', basicUser, basicPass, token, noAuth, onEvent, logFile, wsProxyPort }) {
  if (!basicUser && !token && !noAuth) {
    throw new Error('event receiver: set Basic auth (basicUser/basicPass) or a path token, or pass noAuth: true explicitly');
  }
  const auth = { basicUser, basicPass, token };
  const seen = new Set(); // event_sid de-duplication; bounded below
  const server = http.createServer((req, res) => {
    if (req.method !== 'POST') {
      res.writeHead(405, { Allow: 'POST' });
      return res.end();
    }
    if (authorize(req, auth) === null) {
      note401(auth);
      res.writeHead(401);
      return res.end();
    }
    let body = '';
    req.setEncoding('utf8');
    req.on('data', (c) => {
      body += c;
      if (body.length > 1e6) req.destroy();
    });
    req.on('end', () => {
      // Ack first: Exotel waits only ~1 s.
      res.writeHead(200);
      res.end();
      let event;
      try {
        event = JSON.parse(body);
      } catch {
        event = null;
      }
      // Anything that isn't a JSON object (junk, null, an array) is acknowledged and ignored, never crashes.
      if (!event || typeof event !== 'object' || Array.isArray(event)) event = { unparsed: String(body).slice(0, 200) };
      const sid = req.headers['x-exotel-event-sid'] || event.event_sid;
      const duplicate = sid && seen.has(sid);
      if (sid) {
        seen.add(sid);
        if (seen.size > 10000) seen.delete(seen.values().next().value);
      }
      const record = {
        received_at: new Date().toISOString(),
        request_id: req.headers['x-exotel-request-id'] || null,
        duplicate: !!duplicate,
        event,
      };
      if (logFile) fs.appendFileSync(logFile, JSON.stringify(record) + '\n');
      if (onEvent) Promise.resolve().then(() => onEvent(record)).catch((e) => process.stderr.write(`event handler error: ${e.message}\n`));
    });
  });
  if (wsProxyPort) {
    // One public URL for both: WebSocket upgrades (Exotel's stream) are piped to the local bot on wsProxyPort,
    // after the same auth check as the event POSTs.
    server.on('upgrade', (req, sock, head) => {
      const target = authorize(req, auth, true);
      if (target === null) {
        note401(auth, Date.now(), true);
        sock.on('error', () => {});
        sock.end('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');
        return;
      }
      const up = require('net').connect(wsProxyPort, '127.0.0.1', () => {
        up.write(`${req.method} ${target} HTTP/1.1\r\n${Object.entries(req.headers).map(([k, v]) => `${k}: ${v}`).join('\r\n')}\r\n\r\n`);
        if (head && head.length) up.write(head);
        sock.pipe(up).pipe(sock);
      });
      up.on('error', () => sock.destroy());
      sock.on('error', () => up.destroy());
    });
  }
  return new Promise((resolve) => server.listen(port, host, () => resolve(server)));
}

/** Where to point Exotel at this receiver, for the startup message. */
function authHint(auth, wsProxyPort) {
  if (auth.basicUser) {
    return 'Basic auth is on (EXOTEL_EVENTS_USER / EXOTEL_EVENTS_PASS): Exotel support must send it on your event endpoint.'
      + (wsProxyPort && auth.token ? `\nBot WebSocket through this port: wss://<your tunnel>/${auth.token}/<bot path> (StartStream sends no Basic auth, so the stream uses the path token; the prefix is removed before your bot sees it).` : '');
  }
  if (auth.token) {
    return `Requests must use the secret path: https://<your tunnel>/${auth.token}/… (anything else gets 401).`
      + (wsProxyPort ? `\nBot WebSocket through this port: wss://<your tunnel>/${auth.token}/<bot path> (the prefix is removed before your bot sees it).` : '');
  }
  return 'No auth (--no-auth).';
}

function summarize(record) {
  const e = record.event || {};
  const d = e.data || {};
  const err = e.event_data && e.event_data.error;
  return [
    record.received_at.slice(11, 23),
    (e.event_name || '?').padEnd(22),
    d.leg_sid ? `leg=${d.leg_sid}` : d.bridge_sid ? `bridge=${d.bridge_sid}` : '',
    d.state ? `state=${d.state}` : '',
    d.terminal_status ? `status=${d.terminal_status}` : '',
    d.answered_by ? `answered_by=${d.answered_by}` : '',
    e.action_custom_parameter ? `param=${e.action_custom_parameter}` : '',
    err ? `error=${err.error_code} ${err.message || ''}` : '',
    record.duplicate ? '(retry duplicate)' : '',
  ].filter(Boolean).join('  ');
}

// ------------------------------------------------------------------ scaffolds

const NODE_TEMPLATE = `// Exotel real-time call event endpoint (HTTPS), Node.js 20+, no dependencies.
// Contract: POST application/json, reply 2xx within ~1 s, then act via the ExoML APIs.
// Docs: https://docs.exotel.com/voice-apis/implementing-your-https-event-endpoint-for-real-time-call-events
//
// Run:  EXOTEL_API_KEY=... EXOTEL_API_TOKEN=... EXOTEL_ACCOUNT_SID=... EXOTEL_EVENTS_TOKEN=<long random> node exotel-events.js
// Then give Exotel this event URL (behind HTTPS):  https://<your-host>/exotel/events/<EXOTEL_EVENTS_TOKEN>
// If Exotel support configured Basic auth for your endpoint, set EXOTEL_EVENTS_USER / EXOTEL_EVENTS_PASS instead.
const http = require('http');
const crypto = require('crypto');

const PORT = Number(process.env.PORT || 8080);
const TOKEN = process.env.EXOTEL_EVENTS_TOKEN || '';
const BASIC_USER = process.env.EXOTEL_EVENTS_USER || '';
const BASIC_PASS = process.env.EXOTEL_EVENTS_PASS || '';
const CPAAS = 'https://cpaas-api.in.exotel.com';
const AUTH = 'Basic ' + Buffer.from(\`\${process.env.EXOTEL_API_KEY}:\${process.env.EXOTEL_API_TOKEN}\`).toString('base64');
const MAX_BODY = 256 * 1024;
const seen = new Set(); // event_sid de-duplication (Exotel retries up to 3 times)

if (!TOKEN && !BASIC_USER && process.env.ALLOW_UNAUTHENTICATED !== '1') {
  console.error('Set EXOTEL_EVENTS_TOKEN (secret in the event URL) or EXOTEL_EVENTS_USER/PASS. Anyone could post fake call events otherwise.');
  process.exit(1);
}
if (Boolean(BASIC_USER) !== Boolean(BASIC_PASS)) {
  console.error('Basic auth needs both EXOTEL_EVENTS_USER and EXOTEL_EVENTS_PASS. Set both, or neither.');
  process.exit(1);
}
const missing = ['EXOTEL_API_KEY', 'EXOTEL_API_TOKEN', 'EXOTEL_ACCOUNT_SID'].filter((v) => !process.env[v]);
if (missing.length) {
  console.error(\`Set \${missing.join(', ')}: they are needed to send ExoML actions to the call.\`);
  process.exit(1);
}
// Same rule as the MCP's Connect Voice AI tool: wss:// with no spaces, quotes or angle brackets.
const BOT_WSS = process.env.BOT_WSS || '';
if (BOT_WSS && !/^wss:\\/\\/[^\\s"'<>]+$/.test(BOT_WSS)) {
  console.error('BOT_WSS must be a wss:// URL with no spaces, quotes or < >.');
  process.exit(1);
}
const xmlAttr = (s) => s.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/'/g, '&apos;').replace(/</g, '&lt;').replace(/>/g, '&gt;');

const same = (a, b) => { const x = Buffer.from(String(a)); const y = Buffer.from(String(b)); return x.length === y.length && crypto.timingSafeEqual(x, y); };
function authorized(req) {
  if (TOKEN) return same(req.url.split('?')[0], \`/exotel/events/\${TOKEN}\`);
  if (BASIC_USER) return same(req.headers.authorization || '', 'Basic ' + Buffer.from(\`\${BASIC_USER}:\${BASIC_PASS}\`).toString('base64'));
  return true; // ALLOW_UNAUTHENTICATED=1: local testing only
}

// Send ExoML to a live leg, e.g. legAction(legSid, '<Flow><Say>Hello</Say></Flow>')
async function legAction(legSid, exoml, param = '') {
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(String(legSid))) return;
  const url = \`\${CPAAS}/v2/accounts/\${process.env.EXOTEL_ACCOUNT_SID}/legs/\${legSid}/actions\`;
  const res = await fetch(url, {
    method: 'POST',
    headers: { Authorization: AUTH, 'Content-Type': 'application/json' },
    body: JSON.stringify({ exoml, action_custom_param: param }),
    signal: AbortSignal.timeout(10000),
  });
  if (!res.ok) console.error('action failed', res.status);
}

async function handle(event) {
  const leg = event.data && event.data.leg_sid;
  switch (event.event_name) {
    case 'leg_incoming':
      // Inbound call on a DID that Exotel support attached to this endpoint: answer it.
      await legAction(leg, '<Flow><Answer/></Flow>', 'answer');
      break;
    case 'leg_answered':
      // Hand the call to your bot at once (no greeting: the bot speaks first). Act only after leg_answered: actions sent while ringing are lost.
      // No BOT_WSS: only acknowledge. Whatever placed the call (exotel voice-ai call, exotel_legs_call_bot) starts the bot itself.
      if (BOT_WSS) await legAction(leg, \`<Flow><StartStream streamType="bidirectional" streamUrl="\${xmlAttr(BOT_WSS)}"/></Flow>\`, 'stream');
      break;
    case 'leg_terminated':
    case 'leg_failed_to_create':
      console.log('call ended', leg, event.data && event.data.terminal_status);
      break;
    default:
      break;
  }
}

http.createServer((req, res) => {
  if (req.method !== 'POST') { res.writeHead(405); return res.end(); }
  if (!authorized(req)) { res.writeHead(401); return res.end(); }
  let body = '';
  let size = 0;
  req.on('data', (c) => {
    size += c.length;
    if (size > MAX_BODY) { res.writeHead(413); res.end(); req.destroy(); return; }
    body += c;
  });
  req.on('error', () => {});
  req.on('end', () => {
    if (res.writableEnded) return;
    res.writeHead(200); res.end();            // 1) ack immediately
    let event;
    try { event = JSON.parse(body); } catch { return; }
    if (!event || typeof event !== 'object' || Array.isArray(event) || typeof event.event_name !== 'string') return;
    if (event.event_sid) {
      if (seen.has(event.event_sid)) return;  // retry of an event already handled
      seen.add(event.event_sid);
      if (seen.size > 10000) seen.delete(seen.values().next().value);
    }
    // Log the event type and leg only: event data contains callers' phone numbers.
    console.log(event.event_name, event.data && event.data.leg_sid);
    handle(event).catch((e) => console.error('handler error:', e.message)); // 2) decide  3) act via ExoML APIs
  });
}).listen(PORT, () => console.log(\`Exotel events on :\${PORT}\`));
`;

const PY_TEMPLATE = `"""Exotel real-time call event endpoint (HTTPS), Python 3.9+, standard library only.
Contract: POST application/json, reply 2xx within ~1 s, then act via the ExoML APIs.
Docs: https://docs.exotel.com/voice-apis/implementing-your-https-event-endpoint-for-real-time-call-events

Run:  EXOTEL_API_KEY=... EXOTEL_API_TOKEN=... EXOTEL_ACCOUNT_SID=... EXOTEL_EVENTS_TOKEN=<long random> python3 exotel_events.py
Then give Exotel this event URL (behind HTTPS):  https://<your-host>/exotel/events/<EXOTEL_EVENTS_TOKEN>
If Exotel support configured Basic auth for your endpoint, set EXOTEL_EVENTS_USER / EXOTEL_EVENTS_PASS instead.
"""
import base64, hmac, json, os, re, sys, threading, urllib.request
from xml.sax.saxutils import escape as xml_escape
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("PORT", "8080"))
TOKEN = os.environ.get("EXOTEL_EVENTS_TOKEN", "")
BASIC_USER = os.environ.get("EXOTEL_EVENTS_USER", "")
BASIC_PASS = os.environ.get("EXOTEL_EVENTS_PASS", "")
CPAAS = "https://cpaas-api.in.exotel.com"
AUTH = "Basic " + base64.b64encode(f"{os.environ.get('EXOTEL_API_KEY')}:{os.environ.get('EXOTEL_API_TOKEN')}".encode()).decode()
MAX_BODY = 256 * 1024
seen = {}  # event_sid -> None, oldest first (dicts keep insertion order)
lock = threading.Lock()

if not TOKEN and not BASIC_USER and os.environ.get("ALLOW_UNAUTHENTICATED") != "1":
    sys.exit("Set EXOTEL_EVENTS_TOKEN (secret in the event URL) or EXOTEL_EVENTS_USER/PASS. Anyone could post fake call events otherwise.")
if bool(BASIC_USER) != bool(BASIC_PASS):
    sys.exit("Basic auth needs both EXOTEL_EVENTS_USER and EXOTEL_EVENTS_PASS. Set both, or neither.")
missing = [v for v in ("EXOTEL_API_KEY", "EXOTEL_API_TOKEN", "EXOTEL_ACCOUNT_SID") if not os.environ.get(v)]
if missing:
    sys.exit("Set " + ", ".join(missing) + ": they are needed to send ExoML actions to the call.")
# Same rule as the MCP's Connect Voice AI tool: wss:// with no spaces, quotes or angle brackets.
BOT_WSS = os.environ.get("BOT_WSS", "")
if BOT_WSS and not re.fullmatch(r"wss://[^\\s\\"'<>]+", BOT_WSS):
    sys.exit("BOT_WSS must be a wss:// URL with no spaces, quotes or < >.")


def same(a, b):
    # Compare bytes: compare_digest raises TypeError on non-ASCII str, which a client controls in the path and headers.
    return hmac.compare_digest(str(a).encode("utf-8", "surrogateescape"), str(b).encode("utf-8", "surrogateescape"))


def authorized(handler):
    if TOKEN:
        return same(handler.path.split("?")[0], f"/exotel/events/{TOKEN}")
    if BASIC_USER:
        want = "Basic " + base64.b64encode(f"{BASIC_USER}:{BASIC_PASS}".encode()).decode()
        return same(handler.headers.get("Authorization", ""), want)
    return True  # ALLOW_UNAUTHENTICATED=1: local testing only


def leg_action(leg_sid, exoml, param=""):
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", str(leg_sid or "")):
        return
    url = f"{CPAAS}/v2/accounts/{os.environ['EXOTEL_ACCOUNT_SID']}/legs/{leg_sid}/actions"
    req = urllib.request.Request(url, data=json.dumps({"exoml": exoml, "action_custom_param": param}).encode(),
                                 headers={"Authorization": AUTH, "Content-Type": "application/json"}, method="POST")
    try:
        urllib.request.urlopen(req, timeout=10).read()
    except Exception as e:
        print("action failed:", e)


def handle(event):
    data = event.get("data") if isinstance(event.get("data"), dict) else {}
    leg, name = data.get("leg_sid"), event.get("event_name")
    if name == "leg_incoming":  # inbound call on a DID attached to this endpoint: answer it
        leg_action(leg, "<Flow><Answer/></Flow>", "answer")
    elif name == "leg_answered":  # act only after answer; actions sent while ringing are lost
        if BOT_WSS:  # hand the call to your bot at once (no greeting: the bot speaks first)
            url = xml_escape(BOT_WSS, {'"': "&quot;", "'": "&apos;"})
            leg_action(leg, f'<Flow><StartStream streamType="bidirectional" streamUrl="{url}"/></Flow>', "stream")
        # No BOT_WSS: only acknowledge. Whatever placed the call (exotel voice-ai call, exotel_legs_call_bot) starts the bot itself.
    elif name in ("leg_terminated", "leg_failed_to_create"):
        print("call ended", leg, data.get("terminal_status"))


class Handler(BaseHTTPRequestHandler):
    timeout = 10  # seconds per socket read: a client that stops sending cannot hold the server

    def reply(self, code):
        self.send_response(code); self.send_header("Content-Length", "0"); self.end_headers()

    def read_body(self):
        """The request body: Content-Length or chunked. None when it is larger than MAX_BODY; ValueError when malformed."""
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            out = b""
            while True:
                size = int(self.rfile.readline(64).split(b";")[0].strip(), 16)
                if size == 0:
                    while self.rfile.readline(1024).strip():  # trailers, then the blank line
                        pass
                    return out
                if len(out) + size > MAX_BODY:
                    return None
                out += self.rfile.read(size)
                self.rfile.readline(8)  # CRLF after each chunk
        length = int(self.headers.get("Content-Length", "0"))
        if length < 0:
            raise ValueError("negative Content-Length")
        return None if length > MAX_BODY else self.rfile.read(length)

    def do_POST(self):
        if not authorized(self):
            return self.reply(401)
        try:
            body = self.read_body()
        except ValueError:
            return self.reply(400)
        if body is None:
            return self.reply(413)
        self.reply(200)                                      # 1) ack immediately
        try:
            event = json.loads(body)
        except ValueError:
            return
        if not isinstance(event, dict) or not isinstance(event.get("event_name"), str):
            return
        sid = event.get("event_sid")
        with lock:
            if sid and sid in seen:                          # retry of an event already handled
                return
            if sid:
                seen[sid] = None
                if len(seen) > 10000:
                    del seen[next(iter(seen))]  # drop the oldest, never the one just added
        # Log the event type and leg only: event data contains callers' phone numbers.
        print(event["event_name"], (event.get("data") or {}).get("leg_sid") if isinstance(event.get("data"), dict) else None)
        threading.Thread(target=handle, args=(event,), daemon=True).start()  # 2) decide 3) act

    def do_GET(self):
        self.reply(405)

    def log_message(self, *args):
        pass


ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
`;

const TEMPLATES = {
  node: { file: 'exotel-events.js', content: NODE_TEMPLATE },
  python: { file: 'exotel_events.py', content: PY_TEMPLATE },
};

function scaffold(lang, dir, { force = false } = {}) {
  const t = TEMPLATES[lang];
  if (!t) throw new Error(`Unknown language "${lang}". Use: ${Object.keys(TEMPLATES).join(', ')}`);
  const file = path.resolve(dir || '.', t.file);
  if (fs.existsSync(file) && !force) return { file, status: 'exists' };
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, t.content);
  return { file, status: 'created' };
}

module.exports = { note401, authFromEnv, authForWsProxy, proxiedStreamUrl, authMode, authHint, eventsToken, withToken, sameHost, authorize, listen, summarize, scaffold, TEMPLATES, EXOTEL_SOURCE_IPS, checkBasic };
