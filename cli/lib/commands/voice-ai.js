'use strict';
// Put a voice bot on a call: Connect Voice AI (standard), App Bazaar Voicebot applet flow, or Legs + ExoML.
const creds = require('../credentials');
const rest = require('../rest');
const exoml = require('../exoml');
const applet = require('../applet');
const { CliError, EXIT, out, info, confirm } = require('../io');
const { requireAuth: auth, need, opt, envelope, xmlAttr: xa, xmlText: xt, run } = require('../core');

// ------------------------------------------------------------------ Connect Voice AI (the standard way to put a bot on a call)

const VOICE_AI_USAGE = `Put a voice bot on a phone call. Three ways, all over WSS:

  1. Connect Voice AI (standard, outbound, no flow):
     exotel voice-ai connect --to <E.164> --stream-url wss://your-bot/path?sample-rate=8000
  2. App Bazaar flow with a Voicebot applet (inbound + outbound; needed for ElevenLabs and Bolna):
     exotel voice-ai setup --stream-url wss://… | --platform elevenlabs|bolna     prints the WSS URL and the exact steps
     exotel voice-ai connect --to <E.164> --app-id <app_id of the flow YOU created>
  3. Legs API + ExoML <StartStream> (no flow; needs an LP-enabled API key/token + LP number from Exotel support):
     exotel voice-ai connect --via legs --exophone <LP number> --to <E.164> --stream-url wss://… --events https://…
       --events https://<your public endpoint>   (required by the Legs API; it only has to answer 2xx;
       starter: exotel events scaffold, without BOT_WSS it only acknowledges). The CLI follows the leg and sends
       <StartStream> on leg_answered; --no-follow if your endpoint sends it itself (the scaffold with BOT_WSS set). Exotel VoiceBot: --bot-id <id> instead of --stream-url.
      --listen <port> to let the CLI answer at your endpoint (StartStream within ~0.5 s of the answer);
      --ws-proxy <bot port> serves the bot's WebSocket through the same port, so one tunnel covers both.
      The local receiver is never open: EXOTEL_EVENTS_USER/PASS (Basic), or else a secret token the CLI adds to the
      --events URL as https://<public>/<token>/…; --no-auth turns it off. With --ws-proxy, --stream-url must use the
      --events host, and it carries the token in every mode except --no-auth (StartStream sends no Basic auth).)
     Inbound, no flow: exotel voice-ai inbound --number <LP DID> --stream-url wss://… --events https://<public>/events --listen <port> [--ws-proxy <bot port>]

Your bot directly (standard):
  exotel voice-ai connect --to <E.164> --stream-url wss://your-bot/path?sample-rate=8000

Through a flow (App Bazaar flow with a Voicebot applet holding your wss URL, plus any other applets):
  exotel voice-ai connect --to <E.164> --app-id <app_id>

Options (both):  --caller-id <ExoPhone>  --record  --time-limit <sec ≤14400>  --custom-field <text>
                 --status-callback <https url>  --status-events answered,terminal,ringing  --wait
Direct only:     --recording-channels single|dual  --stream-name <label>
Flow only:       --timeout <ring seconds>  --call-type trans  --flow-url <full flow URL instead of --app-id>

Inbound calls: assign the ExoPhone to the flow (exotel numbers update --exophone-sid … --voice-url <flow url>).`;

function timeLimit(flags) {
  if (flags['time-limit'] === undefined) return undefined;
  const n = Number(need(flags, 'time-limit', /^\d{1,5}$/, 'seconds'));
  if (n < 1 || n > 14400) throw new CliError('--time-limit must be 1–14400 seconds', EXIT.USAGE);
  return String(n);
}

const PLATFORM_WSS = {
  elevenlabs: { url: (inRegion) => (inRegion ? 'wss://api.in.residency.elevenlabs.io/v1/convai/conversation/exotel' : 'wss://api.elevenlabs.io/v1/convai/conversation/exotel'),
    connect: (inRegion) => (inRegion ? 'https://api.in.residency.elevenlabs.io/v1/convai/exotel/connect-applet' : 'https://api.elevenlabs.io/v1/convai/exotel/connect-applet'),
    after: 'exotel integrate elevenlabs setup --agent <agent_id> --number <ExoPhone> --app-id <app_id>   (registers the number with ElevenLabs)' },
  bolna: { url: () => 'https://api.bolna.ai/exotel_callback   (outbound app; Bolna returns the wss URL per call)',
    inbound: 'https://api.bolna.ai/inbound_call', connect: () => 'https://api.bolna.ai/exotel_connect_transfer',
    after: 'Bolna dashboard → Settings → Integrations → Exotel: enter the outbound and inbound app ids (see exotel integrate bolna setup)' },
};

function voiceAiSetup(flags) {
  const a = creds.load() ? creds.load().auth : {};
  const inRegion = /api\.in\./.test(a.api_domain || 'https://api.in.exotel.com');
  const platform = flags.platform && flags.platform !== true ? String(flags.platform) : '';
  if (platform && !PLATFORM_WSS[platform]) throw new CliError('--platform must be elevenlabs or bolna', EXIT.USAGE);
  let url;
  if (platform) url = PLATFORM_WSS[platform].url(inRegion);
  else url = need(flags, 'stream-url', /^wss:\/\/\S{1,594}$/, 'your bot\'s wss:// URL, or pass --platform elevenlabs|bolna');
  const portal = inRegion ? 'https://my.in.exotel.com' : 'https://my.exotel.com';
  const steps = [
    `Voicebot applet URL to paste:  ${url}`,
    platform === 'bolna' ? `Inbound app Voicebot URL:      ${PLATFORM_WSS.bolna.inbound}` : null,
    '',
    'Create the flow (App Bazaar has no API, so this part is manual, about 2 minutes):',
    '  0. The Voicebot applet must be enabled on your account (Exotel support, once). If you do not see it in App Bazaar, ask support.',
    `  1. Open ${portal} → App Bazaar → Create New App. Name it, e.g. "${platform || 'my-voice-bot'}".`,
    '  2. Drag the "Voicebot" applet onto Call Start. Paste the URL above into its URL field.',
    platform ? null : '     Optional: add ?sample-rate=16000 for better audio; up to 3 custom parameters as ?key=value (256 chars).',
    platform ? `  3. Add a Connect applet after it (needed for transfers): "Configure parameters dynamically", Primary URL ${PLATFORM_WSS[platform].connect(inRegion)}` : '  3. Add a Hangup applet after it (or any other applets you want after the bot).',
    '  4. Save. Copy the app id: the number at the end of the ExoML editor URL (…/exoml/start_voice/<app_id>) or from My Apps.',
    platform === 'bolna' ? '     Repeat 1–4 for the inbound app with the inbound URL.' : null,
    '',
    'Then:',
    `  exotel voice-ai connect --to <your number> --app-id <app_id> --wait          call through the flow`,
    `  exotel voicebot attach --number <ExoPhone> --app-id <app_id>                  inbound: route the number to the flow`,
    platform ? `  ${PLATFORM_WSS[platform].after}` : null,
    '',
    'Never reuse another flow\'s app id: each flow points at one bot URL.',
  ].filter((x) => x !== null);
  return out({ platform: platform || 'own-bot', voicebotUrl: url, steps }, steps.join('\n'));
}

const LEG_SID = /^[A-Za-z0-9_-]{1,64}$/;

/**
 * Sends ExoML to a leg (POST /legs/<leg_sid>/actions), approved by the command's confirmation. The leg SID can come
 * from an event body, which anyone who knows the tunnel URL can post, so only a plain SID is ever put in the URL.
 */
/** Timeline row for a Legs action; a failure keeps Exotel's error code and message. */
const actRow = (action, r) => ({ action, status: r.status, ...(r.ok ? {} : { code: r.code, error: r.message || r.hint }) });

function legActor(a, send = (req) => rest.send(req)) {
  return (leg, xml, tag) => {
    if (!LEG_SID.test(String(leg || ''))) return Promise.resolve({ ok: false, status: 'skipped (not a leg SID)' });
    return send(rest.approve(rest.buildRequest(a, { method: 'POST', host: 'cpaas', path: `/v2/accounts/{sid}/legs/${leg}/actions`, json: { action_custom_param: tag, exoml: xml } })));
  };
}

async function voiceAiViaLegs(flags) {
  const a = auth();
  const to = need(flags, 'to', /^\+?\d{6,15}$/, 'E.164');
  const exophone = need(flags, 'exophone', /^\+?\d{6,15}$/, 'your LP number (from Exotel support)');
  const url = flags.bot !== undefined ? await botStreamUrl(a, flags) : need(flags, 'stream-url', /^wss:\/\/\S{1,594}$/, 'bot wss:// URL, or --bot-id <Exotel VoiceBot id>');
  const port = flags.listen !== undefined ? Number(need(flags, 'listen', /^\d{2,5}$/, 'local port behind the --events URL')) : null;
  // The Legs API requires an event endpoint, and it is always the user's own (Exotel hosts none for them). Without
  // --listen the CLI follows the leg through its event history (GET /legs/{sid}/external_events) and starts the bot,
  // unless --no-follow says the user's endpoint does that itself.
  const given = need(flags, 'events', /^https:\/\/\S+$/, 'public HTTPS URL of your event endpoint (required by the Legs API; starter: exotel events scaffold)');
  const poll = !port && !flags['no-follow'];
  const P = '/v2/accounts/{sid}/legs';
  // --listen: the receiver needs auth (see events.authFromEnv). With the default path token the CLI puts the token
  // into the event URL it registers, and into the stream URL when the bot's WebSocket comes through the same tunnel.
  const wsProxyPort = port && flags['ws-proxy'] ? Number(need(flags, 'ws-proxy', /^\d{2,5}$/)) : undefined;
  const ev = require('../events');
  const mode = port ? ev.authMode(flags) : 'none';
  const evAuth = port && !flags['dry-run'] ? (wsProxyPort ? ev.authForWsProxy(flags) : ev.authFromEnv(flags)) : null;
  const tok = mode === 'token' || (mode === 'basic' && wsProxyPort) ? (evAuth ? evAuth.token : '<events-token>') : null;
  const events = mode === 'token' ? ev.withToken(given, tok) : given;
  // Exotel's StartStream sends no Basic auth, so a proxied stream always uses the path token (Basic mode included).
  const botUrl = wsProxyPort ? ev.proxiedStreamUrl(url, given, tok) : url;
  // StartStream straight after the answer, no greeting: the bot speaks first and nothing delays it.
  const streamXml = `<Flow><StartStream streamType="bidirectional" streamUrl="${xa(botUrl)}"/></Flow>`;
  const create = { method: 'POST', host: 'cpaas', path: P, json: { contact_uri: to, exophone, leg_event_endpoint: events, network_type: 'pstn', custom_param: opt(flags, 'custom-field') || 'exotel-cli', timeout: 40,
    ...(flags.dc && flags.dc !== true ? { requested_dc_code: String(flags.dc) } : {}), ...(flags.nso && flags.nso !== true ? { requested_nso_code: String(flags.nso) } : {}) } };
  const plan = [
    { when: 'now', request: rest.preview(rest.buildRequest(a, create)) },
    { when: 'on leg_answered', request: { method: 'POST', url: `…${P}/<leg_sid>/actions`, body: { exoml: streamXml } } },
  ];
  if (flags['dry-run']) return out({ dryRun: true, kind: 'spend', listen: port, steps: plan });
  await confirm('spend', `Call ${to} from ${exophone} (Legs API) and stream it to ${url.replace(/\?.*$/, '?…')}`, flags);

  const data = envelope;
  // Approved by the confirmation above: the call and the actions the CLI sends on its events.
  const act = legActor(a);
  const timeline = [];
  let server = null;
  let finish;
  const finished = new Promise((r) => { finish = r; });
  let legSid = null;
  let listenStream = null; // action_sid of the CLI's StartStream in --listen mode
  if (port) {
    server = await ev.listen({
      port, host: '127.0.0.1', ...evAuth, wsProxyPort,
      onEvent: async (rec) => {
        const e = rec.event || {};
        const d = e.data || {};
        if (legSid && d.leg_sid && d.leg_sid !== legSid && e.event_name !== 'stream_started') return;
        timeline.push({ at: rec.received_at, event: e.event_name, state: d.state, error: e.event_data && e.event_data.error });
        info(`  ${rec.received_at.slice(11, 23)} ${e.event_name}`);
        if (e.event_name === 'leg_answered' && !rec.duplicate) {
          const s = await startStream(act, legSid, streamXml, timeline, (ms) => new Promise((res) => setTimeout(res, ms)));
          listenStream = (s.ok && s.data && s.data.response && s.data.response.data && s.data.response.data.action_sid) || null;
        }
        if (e.event_name === 'stream_stopped' && !rec.duplicate && listenStream && e.action_sid === listenStream
          && !timeline.some((t) => t.event === 'stream_started')
          && !timeline.some((t) => /^(leg_terminated|leg_failed_to_create)$/.test(t.event))) {
          // The bot never came on (unreachable, refused the WebSocket) and the caller is in silence: end the call.
          timeline.push(actRow('Hangup', await act(legSid, '<Flow><Hangup/></Flow>', 'bot-not-connected')));
        }
        if (/^(leg_terminated|leg_failed_to_create)$/.test(e.event_name)) finish();
      },
    });
    require("../io").warn(`Event receiver on :${port} (must be reachable at ${given}). ${ev.authHint(evAuth, wsProxyPort)}`);
  }
  const c = await rest.send(rest.approve(rest.buildRequest(a, create)));
  legSid = (data(c).data || {}).leg_sid;
  if (!c.ok || !legSid) {
    if (server) server.close();
    throw new CliError(`Create leg failed (HTTP ${c.status}${c.code ? `, code ${c.code}` : ''}). ${c.status === 401 ? 'This API key has no Legs (LP) access. Get an LP-enabled API key + token and an LP number from Exotel support (an account can have several keys; only some have Legs).' : (c.hint || c.message || '')}`, EXIT.ERROR, { data: c.data });
  }
  if (poll) return followByPolling(a, legSid, { act, streamXml, flags });
  if (!server) {
    return out({ ok: true, leg: legSid, next: 'Your event endpoint must send these ExoML actions to POST /legs/<leg_sid>/actions', onAnswered: [streamXml] },
      `Leg ${legSid} created. Your event endpoint (${events}) must, on leg_answered, POST to /legs/${legSid}/actions:\n${streamXml}\n(or rerun with --listen <port> to let the CLI do it)`);
  }
  info(`Leg ${legSid} created; waiting for events…`);
  let timer;
  await Promise.race([finished, new Promise((r) => { timer = setTimeout(r, Number(flags['wait-timeout'] || 300) * 1000); })]);
  clearTimeout(timer); // otherwise the process stays alive until the timeout, after the call has ended
  server.close();
  const streamed = timeline.some((t) => t.event === 'stream_started');
  const over = timeline.some((t) => /^(leg_terminated|leg_failed_to_create)$/.test(t.event));
  // The CLI stops listening here; if the leg is still up, say so and how to end it (the CLI cannot tell whether the bot is on).
  out({ ok: streamed, leg: legSid, ended: over, timeline, ...(over ? {} : { next: `exotel leg hangup --leg-sid ${legSid}` }) },
    () => `${streamed ? '✔' : '✘'} Leg ${legSid}\n` + timeline.map((t) => (t.action ? `    → ${t.action} ${t.status}` : `  ${t.at.slice(11, 23)} ${t.event}${t.error ? ` ${JSON.stringify(t.error)}` : ''}`)).join('\n')
      + (over ? '' : `\n  The call may still be live. Check it: exotel leg get --leg-sid ${legSid}   End it: exotel leg hangup --leg-sid ${legSid}`));
  if (!streamed) process.exitCode = EXIT.ERROR;
}

/** An Exotel VoiceBot's wss:// URL (its dp-endpoint), so ExoML StartStream can put it on a call. */
async function botStreamUrl(a, flags) {
  const id = rest.seg(flags.bot, 'bot-id');
  if (!BOT_ID.test(id)) throw new CliError(`--bot-id must be the bot's full ID (a UUID like 1333a954-b9d4-4458-b77b-a1ab91bf719b). See: exotel voicebot list`, EXIT.USAGE);
  if (flags['dry-run']) return `wss://<stream URL of bot ${id}>`;
  const r = await rest.send(rest.buildRequest(a, { host: 'voicebot', path: `/v1/accounts/{sid}/bots/${id}/dp-endpoint` }));
  const url = (JSON.stringify(r.data || '').match(/wss:\/\/[^"\\]+/) || [])[0];
  if (!r.ok || !url) throw new CliError(`Could not get the stream URL of bot ${flags.bot} (HTTP ${r.status}). Check the bot ID: exotel voicebot list`, EXIT.ERROR);
  return url;
}

const ENDED = /^(leg_terminated|leg_failed_to_create|leg_failed|leg_disconnected|leg_completed)$/;
// Event-history polling: about 60 reads a minute at most, inside Exotel's default 100/min account limit.
const POLL_MS = 1000;
const MAX_BACKOFF_MS = 8000;
const BOT_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
// After StartStream the bot has this long to connect, and the history shows events up to HISTORY_LAG_MS late.
const STREAM_WINDOW_MS = 12000;
const HISTORY_LAG_MS = 5000;

/** StartStream, retried on 429/5xx (the caller is already listening). */
async function startStream(act, legSid, streamXml, timeline, sleep) {
  let s = await act(legSid, streamXml, 'start-stream');
  for (let i = 1; i < 3 && (s.status === 429 || s.status >= 500); i++) {
    timeline.push(actRow('StartStream', s));
    await sleep(250 * 2 ** (i - 1));
    s = await act(legSid, streamXml, 'start-stream');
  }
  timeline.push(actRow('StartStream', s));
  return s;
}

/** Outbound, CLI-driven: watch the leg's event history and act on leg_answered (the history lags the pushed event). */
async function followByPolling(a, legSid, { act, streamXml, flags, send = (req) => rest.send(req), sleep = (ms) => new Promise((res) => setTimeout(res, ms)), pollMs = POLL_MS, windowMs = STREAM_WINDOW_MS, lagMs = HISTORY_LAG_MS }) {
  const P = `/v2/accounts/{sid}/legs/${legSid}/external_events`;
  const seen = new Map();
  const timeline = [];
  // --wait-timeout bounds the wait for the answer; once StartStream is sent the CLI always waits for the stream window
  // plus the history's lag, so a short --wait-timeout never hangs up a bot that is still connecting.
  let deadline = Date.now() + Number(flags['wait-timeout'] || 75) * 1000;
  let confirmBy = Infinity; // a good history read at or after this without stream_started proves the bot is not on
  let giveUpAt = Infinity;  // stop waiting for such a read (reads keep failing): state unknown
  let sent = false;
  let startStreamAt = null;
  let error = null;
  let startStreamError = null;
  let wait = pollMs;
  let lastGoodRead = 0; // when an event-history read last succeeded
  let ourStream = null; // action_sid of our accepted StartStream: stream events carry it
  let ourStreamStopped = false;
  info(`Leg ${legSid} created; following its event history…`);
  try {
  while (Date.now() < deadline && lastGoodRead < confirmBy && Date.now() < giveUpAt) {
    const r = await send(rest.buildRequest(a, { host: 'cpaas', path: P }));
    if (r.status === 429 || r.status >= 500) {
      // Throttled or a passing server error: wait longer each time and keep following the call.
      wait = Math.min(Math.max(wait, 250) * 2, MAX_BACKOFF_MS);
      info(`  (HTTP ${r.status} reading events; retrying in ${Math.round(wait / 1000)} s)`);
      await sleep(wait);
      continue;
    }
    if (!r.ok && r.status !== 404) {
      // 404 is expected for about a second after the dial; 401, 403 and other errors will not fix themselves.
      error = `Reading the call's events failed: HTTP ${r.status} ${apiMessage(r)}`.trim();
      break;
    }
    wait = pollMs;
    if (r.ok) lastGoodRead = Date.now();
    const list = (r.ok && r.data && r.data.response && r.data.response.data && r.data.response.data.external_events) || [];
    for (const e of list) {
      const name = e.event_info && e.event_info.event_name;
      // Only a stream_stopped for OUR StartStream proves our bot is off: the leg can carry other streams (e.g. one your
      // event endpoint started), so match the action_sid Exotel echoes on stream events.
      if (name === 'stream_stopped' && ourStream && e.event_info.action_sid === ourStream) ourStreamStopped = true;
      if (!name || seen.has(name)) continue;
      seen.set(name, e.date_created);
      timeline.push({ at: e.date_created, event: name });
      info(`  ${String(e.date_created).slice(11, 23)} ${name}`);
    }
    if (seen.has('leg_answered') && !sent) {
      sent = true;
      // StartStream first: a Say sent before it delayed the bot by about 2 s on live calls.
      // The caller is already listening: retry throttling and passing server errors, like the polling does.
      const s = await startStream(act, legSid, streamXml, timeline, sleep);
      if (s.ok) {
        ourStream = (s.data && s.data.response && s.data.response.data && s.data.response.data.action_sid) || null;
        const created = s.data && s.data.response && s.data.response.data && s.data.response.data.created_at;
        startStreamAt = created ? Date.parse(String(created).replace(/^(\S+) (\S+) \+0000 UTC$/, '$1T$2Z')) : null;
      } else {
        // Not accepted does not mean the bot is off: your endpoint may have started it already (scaffold with BOT_WSS
        // set; Exotel then refuses a second StartStream), and a 5xx may have been applied. Watch the history either way.
        startStreamError = `StartStream failed: HTTP ${s.status} ${apiMessage(s)}`.trim();
      }
      confirmBy = Date.now() + windowMs + lagMs;
      giveUpAt = confirmBy + windowMs / 2;
      deadline = Math.max(deadline, giveUpAt);
    }
    // stream_stopped without stream_started: Exotel gave up on the bot (unreachable, refused the WebSocket).
    if (seen.has('stream_started') || ourStreamStopped || [...seen.keys()].some((n) => ENDED.test(n))) break;
    await sleep(pollMs);
  }
  } catch (e) {
    // The call was placed: keep the leg SID so it can be checked or hung up.
    error = `Lost contact with the Legs API while following the call (${e.message}); it may still be live`;
  }
  const streamed = seen.has('stream_started');
  const answered = seen.has('leg_answered') ? Date.parse(seen.get('leg_answered')) : null;
  const ended = [...seen.keys()].some((n) => ENDED.test(n));
  let note = null;
  if (startStreamError && streamed) note = 'Your event endpoint had already started the bot, so Exotel refused the CLI\'s StartStream. Pass --no-follow next time.';
  // Absence is proven only by a successful history read after the stream window plus the history's lag.
  // Or by Exotel stopping our own stream (matched by action_sid) with no stream_started: the bot never came on.
  const confirmedAbsent = sent && !streamed && (lastGoodRead >= confirmBy || ourStreamStopped);
  if (sent && !streamed && !ended && !confirmedAbsent && !error)
    error = 'Could not read the call\'s events after the stream window; the bot may be on the call';
  const unknown = !!error;
  if (startStreamError && !streamed) error = unknown ? `${startStreamError}. ${error}` : startStreamError;
  // Answered but a history read after the window shows no bot: end the call rather than leave the caller in silence
  // on a billed call. Never from an unknown state (unreadable history, lost contact).
  let hungUp = false;
  if (answered && !streamed && !ended && confirmedAbsent && !unknown) {
    try {
      const h = await act(legSid, '<Flow><Hangup/></Flow>', 'bot-not-connected');
      hungUp = !!h.ok;
      timeline.push(actRow('Hangup', h));
    } catch (e) {
      timeline.push({ action: 'Hangup', status: `failed (${e.message})` });
    }
  }
  const ms = streamed && answered ? Date.parse(seen.get('stream_started')) - answered : null;
  const toStart = answered && startStreamAt && !Number.isNaN(startStreamAt) ? startStreamAt - answered : null;
  const result = { ok: streamed, leg: legSid, answered: !!answered, botConnected: streamed, answerToStartStreamMs: toStart, answerToBotMs: ms, timeline };
  if (error) result.error = error;
  if (note) result.note = note;
  if (hungUp) result.hungUp = true;
  out(result,
    () => `${streamed ? '✔ Bot connected' : error ? `✘ ${error}` : answered ? '✘ Answered, but the bot did not connect' : '✘ Not answered'} (leg ${legSid}`
      + `${toStart !== null ? `; StartStream ${toStart} ms after answer` : ''}${ms !== null ? `; bot on ${ms} ms after answer` : ''})\n`
      + timeline.map((t) => (t.action ? `    → ${t.action} ${t.status}` : `  ${String(t.at).slice(11, 23)} ${t.event}`)).join('\n')
      + (note ? `\n  ${note}` : '')
      + (hungUp ? '\n  The bot did not connect, so the call was hung up (no dead air). Check the bot URL.'
        : `\n  Follow it: exotel leg get --leg-sid ${legSid}   End it: exotel leg hangup --leg-sid ${legSid}`));
  if (toStart !== null && toStart > 700) info('Note: the event history shows leg_answered 1-5 s late. '
    + 'For StartStream within 700 ms of the answer let the CLI answer at your endpoint: --events https://<public>/ --listen <port>.');
  if (!streamed) process.exitCode = EXIT.ERROR;
  return result;
}

/** The API's own error message, if the reply has one. */
function apiMessage(r) {
  const d = r && r.data;
  const m = d && ((d.response && d.response.error_data && (d.response.error_data.message || d.response.error_data.description)) || d.message);
  return m ? `(${m})` : '';
}

async function voiceAiInbound(flags) {
  // Inbound without a flow: Exotel support attaches the DID to the event endpoint (no public API); the CLI answers
  // each call and streams it to the bot.
  const a = auth();
  const number = need(flags, 'number', /^\+?\d{6,15}$/, 'your LP number (DID) from Exotel support');
  const url = need(flags, 'stream-url', /^wss:\/\/\S{1,594}$/, 'bot wss:// URL');
  const given = need(flags, 'events', /^https:\/\/\S+$/, 'public HTTPS URL of the event endpoint');
  const port = Number(need(flags, 'listen', /^\d{2,5}$/, 'local port behind the --events URL'));
  const wsProxyPort = flags['ws-proxy'] ? Number(need(flags, 'ws-proxy', /^\d{2,5}$/, 'local bot port')) : undefined;
  // The receiver needs auth (events.authFromEnv). With the default path token, the URL support attaches carries the
  // token (it is kept in the config directory, so the URL stays valid across runs).
  const ev = require('../events');
  const mode = ev.authMode(flags);
  const evAuth = flags['dry-run'] ? null : (wsProxyPort ? ev.authForWsProxy(flags) : ev.authFromEnv(flags));
  const tok = mode === 'token' || (mode === 'basic' && wsProxyPort) ? (evAuth ? evAuth.token : '<events-token>') : null;
  const events = mode === 'token' ? ev.withToken(given, tok) : given;
  // Exotel's StartStream sends no Basic auth, so a proxied stream always uses the path token (Basic mode included).
  const botUrl = wsProxyPort ? ev.proxiedStreamUrl(url, given, tok) : url;
  const setup = require('./legs').inboundSteps(number, events);
  if (flags['dry-run']) return out({ dryRun: true, setup, onLegIncoming: '<Flow><Answer/></Flow>', onLegAnswered: `<Flow><StartStream streamType="bidirectional" streamUrl="${xa(botUrl)}"/></Flow>` });
  info(`${setup[0]}\n${setup[1]}\n${setup[2]}`);
  await confirm('live', `While this runs, answer every call that reaches ${events} for ${number} and stream it to ${url}`, flags);
  const act = legActor(a);
  const handled = new Set();
  const server = await ev.listen({
    port, host: '127.0.0.1', ...evAuth, wsProxyPort,
    onEvent: async (rec) => {
      if (rec.duplicate) return;
      const e = rec.event || {};
      const leg = (e.data || {}).leg_sid;
      info(`  ${rec.received_at.slice(11, 23)} ${String(e.event_name).padEnd(20)} leg=${leg} from=${(e.data || {}).contact_uri || ''}`);
      if (e.event_name === 'leg_incoming') info(`    → Answer ${(await act(leg, '<Flow><Answer/></Flow>', 'answer')).status}`);
      if (e.event_name === 'leg_answered' && !handled.has(leg)) {
        handled.add(leg);
        info(`    → StartStream ${(await act(leg, `<Flow><StartStream streamType="bidirectional" streamUrl="${xa(botUrl)}"/></Flow>`, 'start-stream')).status}`);
      }
    },
  });
  require("../io").warn(`Listening on 127.0.0.1:${port} (expose it at ${given}). ${ev.authHint(evAuth, wsProxyPort)}\nOnce support has attached ${number}, call it; Ctrl+C to stop.`);
  await new Promise((resolve) => {
    const stop = () => server.close(resolve);
    process.on('SIGINT', stop);
    process.on('SIGTERM', stop);
    if (flags['wait-timeout']) setTimeout(stop, Number(flags['wait-timeout']) * 1000).unref();
  });
  return out({ ok: true, number, events, callsHandled: handled.size, setup }, `Stopped. Calls handled: ${handled.size}. ${number} stays attached to ${events} until Exotel support changes it.`);
}

async function voiceAi(sub, flags) {
  if (sub === 'setup') return voiceAiSetup(flags);
  if (sub === 'inbound') return voiceAiInbound(flags);
  if (sub === 'connect' && flags.via === 'legs') return voiceAiViaLegs(flags);
  if (sub !== 'connect') throw new CliError(VOICE_AI_USAGE, EXIT.USAGE);
  const a = auth();
  const to = need(flags, 'to', /^\+?\d{6,15}$/, 'E.164, e.g. +919876543210');
  const direct = flags['stream-url'] !== undefined;
  const viaFlow = flags.flow !== undefined || flags['flow-url'] !== undefined;
  if (direct === viaFlow) throw new CliError(`Say what should answer the call: --stream-url wss://… (your own bot) or --app-id <flow id> (an App Bazaar flow).\nOr just run: exotel call   (it asks you step by step)`, EXIT.USAGE);
  const callerId = opt(flags, 'caller-id', /^\+?\d{6,15}$/) || a.caller_id;
  if (!callerId) throw new CliError('Pass --caller-id (an ExoPhone on your account; see `exotel numbers list`).', EXIT.USAGE);

  const form = { From: to, CallerId: callerId };
  let target;
  if (direct) {
    const streamUrl = need(flags, 'stream-url', /^wss:\/\/\S{1,594}$/, 'wss:// URL under 600 characters (ws:// is refused: call audio must be encrypted)');
    const rate = /[?&]sample-rate=([^&]*)/.exec(streamUrl);
    if (rate && !['8000', '16000', '24000'].includes(rate[1])) throw new CliError('sample-rate must be 8000, 16000 or 24000', EXIT.USAGE);
    Object.assign(form, {
      StreamUrl: streamUrl,
      StreamType: 'bidirectional',
      RecordingChannels: opt(flags, 'recording-channels', /^(single|dual)$/, 'single or dual'),
      StreamName: opt(flags, 'stream-name', /^.{1,64}$/),
    });
    target = `your bot at ${streamUrl.replace(/\/\/[^@/]*@/, '//***@')}`;
  } else {
    const flowUrl = opt(flags, 'flow-url', /^https?:\/\/\S+\/exoml\/start_voice\/\d+$/, 'https://my.exotel.com/<sid>/exoml/start_voice/<app_id>')
      || `http://my.exotel.com/${a.account_sid}/exoml/start_voice/${need(flags, 'flow', /^\d{1,10}$/, 'numeric flow (app) id from App Bazaar → My Apps')}`;
    Object.assign(form, {
      Url: flowUrl,
      TimeOut: flags.timeout !== undefined ? need(flags, 'timeout', /^\d{1,4}$/) : undefined,
      CallType: opt(flags, 'call-type', /^trans$/, 'trans'),
    });
    target = `flow ${flowUrl.split('/').pop()}`;
  }
  Object.assign(form, {
    Record: flags.record ? 'true' : 'false',
    TimeLimit: timeLimit(flags),
    CustomField: opt(flags, 'custom-field', /^.{1,256}$/),
    StatusCallback: opt(flags, 'status-callback', /^https:\/\//, 'https URL'),
  });
  if (flags['status-events'] !== undefined) {
    const ev = need(flags, 'status-events', /^(answered|terminal|ringing)(,(answered|terminal|ringing))*$/, 'answered, terminal, ringing');
    if (!form.StatusCallback) throw new CliError('--status-events needs --status-callback', EXIT.USAGE);
    form['StatusCallbackEvents[]'] = ev.split(',');
  } else if (form.StatusCallback) form['StatusCallbackEvents[]'] = ['terminal'];

  if (!flags['dry-run']) require('../progress').info(`Placing a call to ${to} from ${callerId} → ${target}…`);
  const res = await run(flags, {
    kind: 'spend', summary: `Call ${to} from ${callerId} and connect it to ${target}`,
    request: { method: 'POST', path: '/v1/Accounts/{sid}/Calls/connect.json', form }, quiet: flags.wait && !flags['dry-run'] ? 'success' : false,
  });
  if (res.status === 403) info('403: Connect Voice AI may not be enabled on this account. Ask Exotel support to enable it.');
  if (!flags.wait || !res.ok || res.dryRun) {
    const sid = res.ok && res.data && res.data.Call && res.data.Call.Sid;
    if (sid && !flags.wait && !res.dryRun) info(`✔ Exotel accepted the call (CallSid ${sid}). Your phone should ring in a few seconds.\n  Follow it: exotel calls get --call-sid ${sid}   (or add --wait to watch it live)`);
    return res;
  }
  const callSid = res.data && res.data.Call && res.data.Call.Sid;
  if (!callSid) return out({ ok: true, data: res.data });
  require('../progress').info(`✔ Exotel accepted the call (CallSid ${callSid}). Your phone should ring in a few seconds; answer it.`);
  const progress = require('../progress');
  const r = await progress.follow(async () => {
    const x = await rest.send(rest.buildRequest(a, { path: `/v1/Accounts/{sid}/Calls/${encodeURIComponent(callSid)}.json` }));
    if (!x.ok) throw new Error(`HTTP ${x.status}${x.message ? `: ${x.message}` : x.hint ? `: ${x.hint}` : ''}`);
    return { status: x.data && x.data.Call && x.data.Call.Status, data: x.data };
  }, { timeoutSec: Number(flags['wait-timeout'] || 300) });
  const c = (r.data && r.data.Call) || {};
  if (r.status !== 'completed') process.exitCode = EXIT.ERROR;
  const next = progress.nextSteps(r.status, callSid, { voicebot: !!flags.flow });
  if (c.RecordingUrl) next.unshift(`exotel calls recording --call-sid ${callSid}    download the recording`);
  out({ ok: r.status === 'completed', callSid, status: r.status, final: r.data }, () => progress.summary({ status: r.status, callSid, duration: c.Duration, next }));
  return res;
}

module.exports = { voiceAi, VOICE_AI_USAGE, followByPolling, POLL_MS, legActor };
