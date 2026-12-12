#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把目录里的文件按 ``text/plain; charset=utf-8`` 原样吐回去的小工具。

只为一件事存在：``scripts/capture_screenshots.sh`` 要把
``/ledger/export.csv`` 的**真实导出字节**拍成截图。浏览器对 ``.csv`` 一律走下载
而不是渲染，直接 ``file://`` 打开会挂住不返回画面；本工具按字节原样返回，
截图里的每一个字都是导出件本身的内容，不做任何加工。

    python tools/text_file_server.py --port 18099 --dir out
"""

from __future__ import annotations

import argparse
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SERVE_DIR = "."


class TextHandler(BaseHTTPRequestHandler):
    """只服务白名单内的普通文件，一律以 text/plain; charset=utf-8 返回。"""

    protocol_version = "HTTP/1.1"

    def do_GET(self):  # noqa: N802 - BaseHTTPRequestHandler 约定
        name = self.path.split("?", 1)[0].lstrip("/")
        if not name or "/" in name or "\\" in name or name.startswith("."):
            self.send_error(404)
            return
        path = os.path.join(SERVE_DIR, name)
        if not os.path.isfile(path):
            self.send_error(404)
            return
        with open(path, "rb") as fh:
            body = fh.read()
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        return


def main() -> None:
    global SERVE_DIR
    parser = argparse.ArgumentParser(description="按字节原样吐文本文件的小服务")
    parser.add_argument("--port", type=int, default=18099)
    parser.add_argument("--dir", default=".")
    args = parser.parse_args()
    SERVE_DIR = os.path.abspath(args.dir)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), TextHandler)
    print(f"text file server on http://127.0.0.1:{args.port}/ -> {SERVE_DIR}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()