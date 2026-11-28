"""FurAgent script API (Python 3, stdlib only).

AI-written condition scripts call emit()/after()/every() when a condition becomes true.
The host runtime reads these protocol lines from stdout and turns them into workbench
orders. No network, token, or MCP handshake is needed for in-app scripts.

    from furagent_api import emit, after, every, result

    if build_failed:
        emit(kind="build_failed", detail=log, prompt="diagnose and fix the build")
    after(90, kind="retry", prompt="check whether the service recovered")
    every(300, kind="heartbeat", prompt="inspect service health")

External processes can still use tool/furagent_script_bridge.py over the official MCP
server; this module is the in-app fast path.
"""
import json
import sys
import time

EVENT = "FURAGENT_EVENT:"
ASK = "FURAGENT_ASK:"


def _emit(prefix, kind, title="", detail="", prompt="", fingerprint="",
          due_at_ms=0, priority=0, action="agent", repeat_sec=0):
    payload = {
        "kind": kind,
        "title": title or kind,
        "detail": str(detail),
        "prompt": prompt,
        "fingerprint": fingerprint,
        "due_at": int(due_at_ms),
        "priority": int(priority),
        "action": action,
        "repeat_sec": int(repeat_sec),
    }
    sys.stdout.write(prefix + json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n")
    sys.stdout.flush()
    return payload


def emit(kind, title="", detail="", prompt="", fingerprint="", priority=0, action="agent"):
    """Queue work right now."""
    return _emit(EVENT, kind, title, detail, prompt, fingerprint, 0, priority, action, 0)


def after(seconds, kind, title="", detail="", prompt="", priority=0, action="agent"):
    """Queue work after N seconds (a one-shot delayed trigger)."""
    due = int(time.time() * 1000) + max(0, int(seconds)) * 1000
    return _emit(EVENT, kind, title, detail, prompt, "", due, priority, action, 0)


def every(seconds, kind, title="", detail="", prompt="", priority=0, action="agent"):
    """Queue a repeating trigger: it reschedules itself after each completed run."""
    return _emit(EVENT, kind, title, detail, prompt, "", 0, priority, action,
                 max(1, int(seconds)))


def ask(prompt, title="", priority=0):
    """Queue a work order with an ask prompt (same semantics as MCP furagent_work_ask)."""
    return _emit(ASK, "ask", title or "script ask", "", prompt, "", 0, priority, "agent", 0)


def result(ok=True, value=None, error=""):
    """Keep the existing script return protocol on the last stdout line."""
    payload = {"ok": bool(ok)}
    if value is not None:
        payload["result"] = value
    if error:
        payload["error"] = str(error)
    sys.stdout.write(json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n")
    sys.stdout.flush()
    return payload


# ---------------------------------------------------------------------------
# External API client (REST, non-MCP)
# ---------------------------------------------------------------------------
# The functions above are the in-app fast path. External processes can use the
# FurAgentAPI class below to talk to FurAgent's REST API (default 127.0.0.1:8766)
# with an ordinary Bearer token -- no MCP handshake, no JSON-RPC envelope.
#
#   api = FurAgentAPI(token="<http token>")
#   api.status()
#   reply = api.chat("review the build log")
#   events = api.events(limit=20)
#   api.subscribe("http://127.0.0.1:9000/furagent/event", secret="s3cr3t")

import urllib.request
import urllib.parse
import urllib.error


class FurAgentAPIError(Exception):
    """Raised when the REST API returns a non-2xx response."""
    pass


class FurAgentAPI:
    """Thin REST client for FurAgent's external API."""

    def __init__(self, base_url="http://127.0.0.1:8766", token="", timeout=120):
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.timeout = timeout

    def _request(self, method, path, body=None, params=None):
        url = self.base_url + path
        if params:
            url += "?" + urllib.parse.urlencode(params)
        data = None
        headers = {"Accept": "application/json"}
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as e:
            detail = e.read().decode("utf-8", errors="replace")
            raise FurAgentAPIError("HTTP %s: %s" % (e.code, detail)) from e
        except urllib.error.URLError as e:
            raise FurAgentAPIError("connection failed: %s" % e.reason) from e
        try:
            return json.loads(raw)
        except ValueError:
            return {"raw": raw}

    def ping(self):
        return self._request("GET", "/ping")

    def status(self):
        return self._request("GET", "/api/status")

    def chat(self, message, session_id=None, allow_tools=True, allow_memory=True):
        """Submit a task and wait for the full reply (may take minutes)."""
        body = {"message": message, "allow_tools": allow_tools, "allow_memory": allow_memory}
        if session_id:
            body["session_id"] = session_id
        return self._request("POST", "/api/tasks", body)

    def call_tool(self, name, **args):
        """Invoke any furagent_* tool by name."""
        if not name.startswith("furagent_"):
            raise ValueError("tool name must start with furagent_")
        return self._request("POST", "/api/tools/" + name, args)

    def events(self, limit=30, type=None, session_id=None):
        """Read recent completion events, optionally filtered by type / session."""
        params = {"limit": int(limit)}
        if type:
            params["type"] = type
        if session_id:
            params["session_id"] = session_id
        return self._request("GET", "/api/events", params=params)

    def submit(self, kind, prompt="", detail="", title="", priority=0, fingerprint=""):
        """Inbound event: hand a task to FurAgent's workbench (async)."""
        return self._request("POST", "/api/events", {
            "type": kind, "prompt": prompt, "detail": detail,
            "title": title or kind, "priority": priority, "fingerprint": fingerprint,
        })

    def ask(self, prompt, timeout_ms=60000, title=""):
        """Delegate a task synchronously and wait for the real result."""
        return self._request("POST", "/api/work/ask", {
            "prompt": prompt, "timeout_ms": timeout_ms, "title": title or "external ask",
        })

    def sessions(self):
        """List sessions (id, title, updated_at, message_count)."""
        return self._request("GET", "/api/sessions")

    def session(self, session_id):
        """Read one session including its messages."""
        return self._request("GET", "/api/sessions/" + urllib.parse.quote(session_id, safe=""))

    def tools(self):
        """List all furagent_* tools exposed by the API (name, description, input_schema)."""
        return self._request("GET", "/api/tools")

    def wait_event(self, after_event_id=None, timeout=300, poll=2, event_type=None):
        """Block until a NEW completion event appears. Returns the event dict.

        This is the code-driven alternative to MCP: an external Python process
        can wait for FurAgent to finish a task and then continue its own workflow.
        """
        deadline = time.time() + timeout
        while time.time() < deadline:
            payload = self.events(limit=100)
            items = payload.get("events", []) if isinstance(payload, dict) else []
            for ev in items:
                if after_event_id and ev.get("event_id") == after_event_id:
                    break
                if event_type and ev.get("type") != event_type:
                    continue
                return ev
            time.sleep(max(0.2, poll))
        return None

    def subscribe(self, url, secret="", events=None):
        """Register a webhook endpoint for outbound completion events."""
        body = {"url": url, "secret": secret}
        if events:
            body["events"] = list(events)
        return self._request("POST", "/api/events/subscribe", body)

    def unsubscribe(self, url):
        return self._request("DELETE", "/api/events/unsubscribe", params={"url": url})


def serve_events(port=9000, secret="", on_event=None, host="127.0.0.1"):
    """Run a tiny stdlib webhook receiver for FurAgent completion events.

    Verifies X-FurAgent-Signature (HMAC-SHA256) when secret is set, then calls
    on_event(event_dict). Run this in a Python development environment and point
    FurAgentAPI.subscribe() at it to get push-style completion notification.
    """
    import hmac
    import hashlib
    from http.server import BaseHTTPRequestHandler, HTTPServer

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            if secret:
                sig = self.headers.get("X-FurAgent-Signature", "")
                expected = "sha256=" + hmac.new(
                    secret.encode("utf-8"), raw, hashlib.sha256
                ).hexdigest()
                if not hmac.compare_digest(sig, expected):
                    self.send_response(401)
                    self.end_headers()
                    return
            try:
                event = json.loads(raw.decode("utf-8"))
            except ValueError:
                self.send_response(400)
                self.end_headers()
                return
            if on_event:
                try:
                    on_event(event)
                except Exception as exc:
                    sys.stderr.write("event handler failed: %s\n" % exc)
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"ok":true}')

        def log_message(self, fmt, *args):
            pass

    server = HTTPServer((host, port), Handler)
    server.serve_forever()
    return server
