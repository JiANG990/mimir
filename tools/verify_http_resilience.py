#!/usr/bin/env python3
"""Mimir HTTP 韧性自测（真机或本机对 127.0.0.1:PORT 跑）。

验证：
1. GET /health 200
2. 不带 Mcp-Session-Id 的 POST /mcp tools/list 必须返回 404 + JSON-RPC error（-32001），
   不能是无 body 的响应，也不能让服务失去响应
   （v0.11.1 起按 MCP 规范把 legacy 会话失效改为 HTTP 404 + -32001，客户端据此自动重新 initialize；
   CI 里的 JVM 单测 HttpGatewayResilienceTest 固定覆盖同一组断言，本脚本供真机/本机手动复测）
3. 之后再连 20 次 /health，必须全部 200

用法：
    python3 tools/verify_http_resilience.py --port 18848 --token <token>
    （token 可从 App「令牌」页取；--host 默认 127.0.0.1）
"""
import argparse
import json
import socket
import sys

TIMEOUT = 10


def request(host: str, port: int, method: str, path: str, body: str | None, token: str | None) -> tuple[int, bytes]:
    payload = (body or "").encode()
    headers = [
        f"{method} {path} HTTP/1.1",
        f"Host: {host}:{port}",
        "Connection: close",
    ]
    if body is not None:
        headers.append("Content-Type: application/json")
        headers.append(f"Content-Length: {len(payload)}")
    if token:
        headers.append(f"Authorization: Bearer {token}")
    raw = ("\r\n".join(headers) + "\r\n\r\n").encode() + payload
    with socket.create_connection((host, port), timeout=TIMEOUT) as sock:
        sock.settimeout(TIMEOUT)
        sock.sendall(raw)
        chunks = []
        while True:
            part = sock.recv(65536)
            if not part:
                break
            chunks.append(part)
    data = b"".join(chunks)
    status_line = data.split(b"\r\n", 1)[0].decode(errors="replace")
    status = int(status_line.split(" ")[1]) if len(status_line.split(" ")) > 1 else -1
    body_bytes = data.split(b"\r\n\r\n", 1)[1] if b"\r\n\r\n" in data else b""
    return status, body_bytes


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, required=True)
    ap.add_argument("--token", default=None)
    args = ap.parse_args()

    failures = 0

    status, body = request(args.host, args.port, "GET", "/health", None, args.token)
    print(f"[1] GET /health -> {status} {body[:80]!r}")
    if status != 200:
        failures += 1

    payload = json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}})
    status, body = request(args.host, args.port, "POST", "/mcp", payload, args.token)
    print(f"[2] POST /mcp tools/list (无 session) -> {status} {body[:120]!r}")
    if status != 404:
        print("    期望 HTTP 404（v0.11.1 起按规范返回会话失效，而不是 200/401 或空 body）")
        failures += 1
    else:
        try:
            parsed = json.loads(body or b"{}")
            if parsed.get("error", {}).get("code") != -32001:
                print("    JSON-RPC error code 不是 -32001")
                failures += 1
        except Exception as exc:  # noqa: BLE001
            print(f"    响应不是合法 JSON：{exc}")
            failures += 1

    for i in range(20):
        status, _ = request(args.host, args.port, "GET", "/health", None, args.token)
        if status != 200:
            print(f"[3] 第 {i + 1} 次 /health 失败：{status}")
            failures += 1
            break
    else:
        print("[3] 后续 20 次 /health 全部 200")

    if failures:
        print(f"FAILED（{failures} 项）")
        return 1
    print("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
