#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""院内主数据写回端点的<b>本地承接替身</b>（仅测试数据层，不是最终对接面）。

存在的唯一理由：让真实产品代码里那条出站 HTTP 客户端
（``MasterDataWriteBackClient``，协议 PUT /api/dict/metric-mapping/{id}、
POST /api/dict/metric/{code}/versions、POST /api/dict/field-semantics）
在本轮没有院内生产环境时**真的发出去**，并把收到的请求行与报文原样落盘，
供截图证据与复现核对。

它不是最终 integration surface：正式对接位仍由环境变量
``DICT_WRITE_BASE_URL`` / ``DICT_WRITE_TOKEN`` 指向院内主数据服务，
本仓库<b>未实连任何院内生产系统</b>。

用法：
    python tools/writeback_sink.py --port 18081 --log out/writeback-sink.log
"""

from __future__ import annotations

import argparse
import json
import os
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LOG_LOCK = threading.Lock()
LOG_PATH = "out/writeback-sink.log"


class SinkHandler(BaseHTTPRequestHandler):
    """把每一次写回请求按行追加到日志，并统一回 200 {"accepted": true}。"""

    protocol_version = "HTTP/1.1"

    def _record(self, body: bytes) -> None:
        header_token = self.headers.get("Authorization", "")
        line = {
            "method": self.command,
            "path": self.path,
            "content_type": self.headers.get("Content-Type", ""),
            "authorization": header_token,
            "body": body.decode("utf-8", "replace") if body else "",
        }
        with LOG_LOCK:
            os.makedirs(os.path.dirname(LOG_PATH) or ".", exist_ok=True)
            with open(LOG_PATH, "a", encoding="utf-8") as fh:
                fh.write(json.dumps(line, ensure_ascii=False) + "\n")

    def _respond(self, body: bytes) -> None:
        payload = json.dumps({"accepted": True}, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_PUT(self):  # noqa: N802 - BaseHTTPRequestHandler 约定
        self._respond(self._read_body())

    def do_POST(self):  # noqa: N802
        self._respond(self._read_body())

    def _read_body(self) -> bytes:
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else b""
        self._record(body)
        return body

    def log_message(self, fmt, *args):  # 静音默认 stderr 访问日志
        return


def main() -> None:
    global LOG_PATH
    parser = argparse.ArgumentParser(description="院内主数据写回本地承接替身")
    parser.add_argument("--port", type=int, default=18081)
    parser.add_argument("--log", default=LOG_PATH)
    args = parser.parse_args()
    LOG_PATH = args.log
    server = ThreadingHTTPServer(("127.0.0.1", args.port), SinkHandler)
    print(f"writeback sink listening on http://127.0.0.1:{args.port}/masterdata -> {LOG_PATH}",
          flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()