#!/usr/bin/env python3
"""save_record() tells the model "saved" only when the connector confirmed it (no phone, no OpenAI key).
Usage: python test_connector.py   (exit code 0 = all pass)"""
import asyncio, http.server, json, os, sys, tempfile, threading

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server  # noqa: E402


def fake_webhook(status):
    class H(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            self.rfile.read(int(self.headers.get("Content-Length", 0)))
            self.send_response(status); self.send_header("Content-Length", "0"); self.end_headers()

        def log_message(self, *a):
            pass
    srv = http.server.HTTPServer(("127.0.0.1", 0), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, f"http://127.0.0.1:{srv.server_address[1]}/hook"


def run(webhook=None, records=None):
    server.WEBHOOK_URL, server.RECORDS_FILE = webhook or "", records or ""
    return asyncio.run(server.save_record("save_booking", {"call_sid": "CAtest"}, {"name": "Ravi"}))


failures = 0
def check(name, cond, detail=""):
    global failures
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else f"  {detail}"))
    failures += 0 if cond else 1


ok_srv, ok_url = fake_webhook(200)
bad_srv, bad_url = fake_webhook(503)
r = run(ok_url)
check("webhook 200 -> saved", r.get("ok") is True and r.get("saved") is True, r)
r = run(bad_url)
check("webhook 503 -> not saved, model told not to confirm", r.get("ok") is False and r.get("saved") is False and "NOT saved" in r.get("note", ""), r)
r = run("http://127.0.0.1:9/unreachable")
check("webhook unreachable -> not saved", r.get("saved") is False, r)
r = run()
check("no connector -> not saved", r.get("saved") is False, r)
with tempfile.TemporaryDirectory() as d:
    r = run(records=os.path.join(d, "records.jsonl"))
    check("RECORDS_FILE written -> saved", r.get("saved") is True, r)
    r = run(bad_url, records=os.path.join(d, "records.jsonl"))
    check("webhook 503 with RECORDS_FILE -> still not saved (connector is the system of record)", r.get("saved") is False, r)
ok_srv.shutdown(); bad_srv.shutdown()
print("ALL PASS" if not failures else f"{failures} FAILED")
sys.exit(1 if failures else 0)
