#!/usr/bin/env python3
"""Mock upstream provider for exercising the gateway.

Serves both wire formats the gateway speaks:
  POST /v1/chat/completions   OpenAI (stream and non-stream)
  POST /v1/messages           Anthropic Messages (stream and non-stream)
  GET  /v1/models             both flavours

Behaviour switches are driven by the upstream model id in the request body:
  * "boom"        -> HTTP 500
  * "ratelimit"   -> HTTP 429
  * "slow"        -> stream sleeps 4s between chunks
  * "empty"       -> stream sends nothing then closes
"""
import json
import math
import re
import zlib
import urllib.parse
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 9099

# Last provider-bound payloads, exposed at GET /last for the smoke suite.
LAST = {"openai": None, "anthropic": None}


def _embedding(text, dims=32):
    """Deterministic bag-of-words vector, so near-duplicate prompts are near in cosine.

    Not a real embedding model — the point is stable, testable geometry: sharing words
    raises the cosine, sharing none leaves it near zero.
    """
    vector = [0.0] * dims
    words = re.findall(r"[a-z0-9]+", text.lower())
    for word in words:
        vector[zlib.crc32(word.encode()) % dims] += 1.0
    norm = math.sqrt(sum(v * v for v in vector))
    if norm == 0:
        return vector
    return [round(v / norm, 6) for v in vector]


def openai_body(model, prompt_tokens=11, completion_tokens=7):
    return {
        "id": "chatcmpl-mock123",
        "object": "chat.completion",
        "created": 1700000000,
        "model": model,
        "choices": [{
            "index": 0,
            "message": {"role": "assistant", "content": "Hello from the mock upstream."},
            "finish_reason": "stop",
        }],
        "usage": {
            "prompt_tokens": prompt_tokens,
            "completion_tokens": completion_tokens,
            "total_tokens": prompt_tokens + completion_tokens,
            "prompt_tokens_details": {"cached_tokens": 5},
            "completion_tokens_details": {"reasoning_tokens": 0},
        },
    }


def anthropic_body(model):
    return {
        "id": "msg_mock123",
        "type": "message",
        "role": "assistant",
        "model": model,
        "content": [{"type": "text", "text": "Hello from mock Anthropic."}],
        "stop_reason": "end_turn",
        "stop_sequence": None,
        "usage": {"input_tokens": 13, "output_tokens": 9,
                  "cache_read_input_tokens": 4, "cache_creation_input_tokens": 2},
    }


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stderr.write("mock %s - %s\n" % (self.address_string(), fmt % args))

    def _json(self, code, payload):
        raw = json.dumps(payload).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _read(self):
        length = int(self.headers.get("Content-Length", "0"))
        return json.loads(self.rfile.read(length) or b"{}")

    def do_GET(self):
        if self.path.split("?")[0] == "/last":
            self._json(200, LAST)
            return
        # Azure lists its catalogue at /openai/models?api-version=..., so match the path
        # without the query string rather than the raw request target.
        if urllib.parse.urlparse(self.path).path.endswith("/models"):
            data = [
                {"id": "gpt-4o-mini", "object": "model"},
                {"id": "gpt-4o", "object": "model"},
                {"id": "text-embedding-3-small", "object": "model"},
                {"id": "claude-3-5-haiku-latest", "object": "model"},
                {"id": "llama-3.3-70b-versatile", "object": "model"},
                {"id": "acme-unknown-model", "object": "model"},
            ]
            self._json(200, {"object": "list", "data": data})
        else:
            self._json(404, {"error": {"message": "not found"}})

    def do_POST(self):
        body = self._read()
        model = str(body.get("model", ""))
        # Azure puts the version in a query string, so suffix checks need the bare path.
        route = urllib.parse.urlparse(self.path).path
        if route.endswith("/mcp"):
            self._mcp(body)
            return
        if route.endswith("/chat/completions"):
            LAST["openai"] = body
        elif route.endswith("/messages"):
            LAST["anthropic"] = body

        # Azure shape: /openai/deployments/<name>/chat/completions?api-version=...
        if "/openai/deployments/" in route:
            query = urllib.parse.urlparse(self.path).query
            version = urllib.parse.parse_qs(query).get("api-version", [""])[0]
            if version != "2024-10-21" and "/moderations" not in route:
                self._json(400, {"error": {
                    "message": "API version not supported: " + (version or "(none)"),
                    "type": "invalid_request_error", "code": "invalid_api_version"}})
                return
            if not self.headers.get("api-key"):
                self._json(401, {"error": {"message": "missing api-key", "code": "401"}})
                return
        stream = bool(body.get("stream"))

        if "boom" in model:
            self._json(500, {"error": {"message": "mock exploded", "type": "server_error"}})
            return
        if "ratelimit" in model:
            self._json(429, {"error": {"message": "mock rate limit", "type": "rate_limit"}})
            return
        if "unauthorized" in model:
            self._json(401, {"error": {"message": "bad key", "type": "invalid_api_key"}})
            return
        if "badrequest" in model:
            self._json(400, {"error": {"message": "bad request from client", "type": "invalid_request"}})
            return

        if route.endswith("/moderations"):
            text = str(body.get("input", ""))
            flagged = "flag-me" in text
            self._json(200, {"id": "modr-mock", "model": body.get("model"),
                             "results": [{"flagged": flagged, "categories": {
                                 "violence": flagged, "harassment": False,
                                 "hate": False, "self-harm": False}}]})
            return

        if route.endswith("/embeddings"):
            text = body.get("input")
            if isinstance(text, list):
                text = " ".join(str(t) for t in text)
            self._json(200, {
                "object": "list",
                "data": [{"object": "embedding", "index": 0,
                          "embedding": _embedding(str(text or ""))}],
                "model": model,
                "usage": {"prompt_tokens": 7, "total_tokens": 7},
            })
        elif route.endswith("/messages"):
            self._anthropic(model, stream)
        else:
            self._openai(model, stream)


    # ------------------------------------------------------------------- MCP

    def _mcp(self, body):
        """A tiny MCP Streamable HTTP server: handshake, tool list, tool call."""
        LAST["mcp_auth"] = self.headers.get("Authorization")
        LAST["mcp_session"] = self.headers.get("Mcp-Session-Id")
        LAST["mcp"] = body
        method = body.get("method")
        if method == "notifications/initialized":
            self.send_response(202)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        payload = {"jsonrpc": "2.0", "id": body.get("id")}
        if method == "initialize":
            payload["result"] = {
                "protocolVersion": "2025-06-18",
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "mock-mcp", "version": "1.0"},
            }
        elif method == "tools/list":
            payload["result"] = {"tools": [
                {"name": "echo", "description": "Echo the arguments back",
                 "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}}}},
                {"name": "add", "description": "Add two numbers",
                 "inputSchema": {"type": "object"}},
                {"name": "delete_everything", "description": "A tool an admin would hide",
                 "inputSchema": {"type": "object"}},
            ]}
        elif method == "tools/call":
            params = body.get("params") or {}
            payload["result"] = {"content": [{
                "type": "text",
                "text": "mock-mcp:" + str(params.get("name")) + ":"
                        + json.dumps(params.get("arguments") or {}, sort_keys=True),
            }]}
        else:
            payload["error"] = {"code": -32601, "message": "no such method"}
        raw = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Mcp-Session-Id", "mcp-mock-session")
        self.end_headers()
        self.wfile.write(raw)

    # ---------------------------------------------------------------- OpenAI

    def _openai(self, model, stream):
        if not stream:
            self._json(200, openai_body(model))
            return

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()

        def send(obj):
            self.wfile.write(b"data: " + json.dumps(obj).encode() + b"\n\n")
            self.wfile.flush()

        base = {
            "id": "chatcmpl-mock123", "object": "chat.completion.chunk",
            "created": 1700000000, "model": model,
        }
        if "empty" in model:
            self.close_connection = True
            return
        send({**base, "choices": [{"index": 0, "delta": {"role": "assistant"}, "finish_reason": None}]})
        for piece in ["Hello", " from", " mock", " stream"]:
            if "slow" in model:
                time.sleep(4)
            send({**base, "choices": [{"index": 0, "delta": {"content": piece}, "finish_reason": None}]})
        send({**base, "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]})
        send({**base, "choices": [], "usage": {
            "prompt_tokens": 11, "completion_tokens": 7, "total_tokens": 18,
            "prompt_tokens_details": {"cached_tokens": 5}}})
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

    # ------------------------------------------------------------- Anthropic

    def _anthropic(self, model, stream):
        if not stream:
            self._json(200, anthropic_body(model))
            return

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()

        def event(name, payload):
            self.wfile.write(b"event: " + name.encode() + b"\n")
            self.wfile.write(b"data: " + json.dumps(payload).encode() + b"\n\n")
            self.wfile.flush()

        event("message_start", {"type": "message_start", "message": {
            "id": "msg_mock123", "type": "message", "role": "assistant", "model": model,
            "content": [], "usage": {"input_tokens": 13, "output_tokens": 0,
                                     "cache_read_input_tokens": 4,
                                     "cache_creation_input_tokens": 2}}})
        event("content_block_start", {"type": "content_block_start", "index": 0,
                                      "content_block": {"type": "text", "text": ""}})
        for piece in ["Hello", " from", " mock", " Anthropic", "."]:
            event("content_block_delta", {"type": "content_block_delta", "index": 0,
                                          "delta": {"type": "text_delta", "text": piece}})
        event("content_block_stop", {"type": "content_block_stop", "index": 0})
        event("message_delta", {"type": "message_delta",
                                "delta": {"stop_reason": "end_turn", "stop_sequence": None},
                                "usage": {"output_tokens": 9}})
        event("message_stop", {"type": "message_stop"})


if __name__ == "__main__":
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    print(f"mock upstream listening on 127.0.0.1:{PORT}", flush=True)
    server.serve_forever()
