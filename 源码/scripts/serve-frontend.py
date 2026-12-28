#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
零依赖前端预览服务器（仅用 Python 标准库）：
服务 frontend/dist 打包产物，并把 /api/* 反向代理到后端（默认 127.0.0.1:8080）。

适用场景：
- 汇报/答辩现场已执行过 npm run build（或课设已预置 dist），不想启动 Vite 等待编译；
- 避免 node_modules 软链接到其它目录时 Vite 缓存写入共享目录。

用法：
    cd 源码/frontend && npm run build   # 首次或前端代码改动后执行一次
    python scripts/serve-frontend.py [--port 3000] [--backend http://127.0.0.1:8080]
浏览器访问：http://localhost:3000
"""
import argparse
import http.server
import os
import socketserver
import urllib.error
import urllib.request

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DIST_DIR = os.path.join(BASE_DIR, "frontend", "dist")


class SpaProxyHandler(http.server.SimpleHTTPRequestHandler):
    backend_base = "http://127.0.0.1:8080"

    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=DIST_DIR, **kwargs)

    def end_headers(self):
        self.send_header("Cache-Control", "no-cache")
        super().end_headers()

    def _proxy_api(self):
        url = self.backend_base + self.path
        body_len = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(body_len) if body_len > 0 else None
        headers = {}
        for k in ("Authorization", "Content-Type", "Accept"):
            if self.headers.get(k):
                headers[k] = self.headers[k]
        req = urllib.request.Request(url, data=body, headers=headers, method=self.command)
        try:
            with urllib.request.urlopen(req, timeout=90) as resp:
                payload = resp.read()
                self.send_response(resp.status)
                for k, v in resp.getheaders():
                    if k.lower() in ("transfer-encoding", "connection", "content-length"):
                        continue
                    self.send_header(k, v)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
        except urllib.error.HTTPError as e:
            payload = e.read()
            self.send_response(e.code)
            self.send_header("Content-Type", "application/json;charset=UTF-8")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        except Exception as e:
            payload = ('{"code":502,"message":"前端代理无法连接后端: %s"}' % e).encode("utf-8")
            self.send_response(502)
            self.send_header("Content-Type", "application/json;charset=UTF-8")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    def do_GET(self):
        if self.path.startswith("/api/"):
            self._proxy_api()
            return
        super().do_GET()

    def do_POST(self):
        self._proxy_api()

    def do_PUT(self):
        self._proxy_api()

    def do_DELETE(self):
        self._proxy_api()

    def send_head(self):
        # SPA 前端路由回退到 index.html
        path = self.translate_path(self.path)
        if not os.path.exists(path) and not self.path.startswith("/api/") and "." not in os.path.basename(self.path):
            self.path = "/index.html"
        return super().send_head()


class ThreadingServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, default=3000)
    p.add_argument("--backend", default="http://127.0.0.1:8080")
    args = p.parse_args()
    if not os.path.isdir(DIST_DIR):
        raise SystemExit("未找到 frontend/dist，请先在 源码/frontend 下执行 npm run build")

    SpaProxyHandler.backend_base = args.backend.rstrip("/")
    with ThreadingServer(("0.0.0.0", args.port), SpaProxyHandler) as httpd:
        print("前端预览地址: http://localhost:%d (API 代理到 %s)" % (args.port, SpaProxyHandler.backend_base), flush=True)
        httpd.serve_forever()


if __name__ == "__main__":
    main()
