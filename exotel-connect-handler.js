// Exotel Connect applet Dynamic URL handler. Exotel GETs this URL with call details; reply within 5 s.
// Test: exotel applet test connect http://localhost:3000/connect --param digits=1
const http = require('http');
// Security: put a secret in the URL you give Exotel, e.g. https://your-host/handler?key=<APPLET_KEY>,
// and start this with APPLET_KEY set. Without it anyone could drive your call routing.
const APPLET_KEY = process.env.APPLET_KEY || '';
if (!APPLET_KEY && process.env.ALLOW_UNAUTHENTICATED !== '1') { console.error('Set APPLET_KEY (and add ?key=<APPLET_KEY> to the URL in App Bazaar).'); process.exit(1); }
const crypto = require('crypto');
const same = (a, b) => { const x = Buffer.from(String(a)); const y = Buffer.from(String(b)); return x.length === y.length && crypto.timingSafeEqual(x, y); };
/** Parsed query, or null after replying 400/401. Never throws on junk input. */
function guard(req, res) {
  let q;
  try { q = new URL(req.url, 'http://x').searchParams; } catch { res.writeHead(400); res.end(); return null; }
  if (APPLET_KEY && !same(q.get('key') || '', APPLET_KEY)) { res.writeHead(401); res.end(); return null; }
  return q;
}
const AGENTS = { '1': ['+919800000001'], '2': ['+919800000002', '+919800000003'] }; // IVR choice -> agents
http.createServer((req, res) => {
  try {
  const q = guard(req, res);
  if (!q) return;
  // q: CallSid, From, To, Direction, digits, CustomField, …
  const numbers = AGENTS[q.get('digits')] || AGENTS['1'];
  const body = {
    destination: { numbers },                                     // or { trunk: '<trunk_sid>' } for a SIP trunk
    // custom_params: 'X-Customer=' + encodeURIComponent(q.get('From') || ''),  // SIP headers, trunk destinations only
    record: true,
    recording_channels: 'dual',
    max_ringing_duration: 30,
    start_call_playback: { playback_to: 'callee', type: 'text', value: 'Incoming customer call' },
  };
  res.writeHead(200, { 'Content-Type': 'application/json' });     // exact content type, or Exotel uses the fallback URL
  res.end(req.method === 'HEAD' ? undefined : JSON.stringify(body));
  } catch (e) {
    console.error('handler error:', e.message);
    if (!res.headersSent) { res.writeHead(500); res.end(); }
  }
}).listen(process.env.PORT || 3000);
