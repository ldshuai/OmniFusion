"""Offline Gateway image contract check for the HTTP MCP client read budget."""
import asyncio
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from threading import Thread
import time

from langchain_mcp_adapters.client import MultiServerMCPClient


class Endpoint(BaseHTTPRequestHandler):
    calls = 0

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if "id" not in request:
            self.send_response(202)
            self.end_headers()
            return
        if request["method"] == "initialize":
            result = dict(protocolVersion=request["params"]["protocolVersion"],
                          capabilities={"tools": {}}, serverInfo={"name": "fixture", "version": "1"})
        elif request["method"] == "tools/list":
            result = {"tools": [{"name": "sandbox_execute", "description": "fixture",
                                 "inputSchema": {"type": "object", "properties": {}}}]}
        elif request["method"] == "tools/call":
            Endpoint.calls += 1
            time.sleep(25)
            result = {"content": [{"type": "text", "text": "pending_resume"}]}
        else:
            self.send_error(400)
            return
        body = json.dumps({"jsonrpc": "2.0", "id": request["id"], "result": result}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


async def run():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Endpoint)
    Thread(target=server.serve_forever, daemon=True).start()
    try:
        client = MultiServerMCPClient({"omni_platform": {"transport": "http",
              "url": f"http://127.0.0.1:{server.server_port}/mcp/governance"}})
        tool, = await client.get_tools()
        start = time.monotonic()
        result = await tool.ainvoke({})
        elapsed = time.monotonic()-start
        assert "pending_resume" in str(result) and elapsed >= 25 and Endpoint.calls == 1
        print("MCP HTTP call count", Endpoint.calls, "seconds", round(elapsed, 2))
    finally:
        server.shutdown()
        server.server_close()


asyncio.run(run())
