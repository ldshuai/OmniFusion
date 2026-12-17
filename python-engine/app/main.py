import json
import os
import subprocess
import tempfile
from typing import Any, Dict, List, Optional
from fastapi import FastAPI, Header, HTTPException, Request
from fastapi.responses import HTMLResponse, JSONResponse, PlainTextResponse, StreamingResponse
from pydantic import BaseModel

from app.spider.interpreter import SpiderInterpreter
from app.ontology_func.engine import parse_python_function, exec_python_function
from app.osdk.runtime import run_osdk_sandbox
from app.mcp_server.server import McpRegistry
from app.graph_algo.engine import run_graph_algorithm

app = FastAPI(title="多源数据融合与三维态势平台 - Python 计算引擎", version="3.0.0")
INTERNAL_TOKEN = os.getenv("INTERNAL_TOKEN", "dc-internal-secret-2026")
CORE_SERVICE_URL = os.getenv("CORE_SERVICE_URL", "http://core-service:8080")
MINIO_ENDPOINT = os.getenv("MINIO_ENDPOINT", "http://minio:9000")
MINIO_ACCESS_KEY = os.getenv("MINIO_ACCESS_KEY", "dcminio")
MINIO_SECRET_KEY = os.getenv("MINIO_SECRET_KEY", "DcMinio@2026")


def verify_internal_token(x_internal_token: Optional[str]) -> None:
    if x_internal_token != INTERNAL_TOKEN:
        raise HTTPException(status_code=403, detail="Invalid internal token")


class SandboxExecRequest(BaseModel):
    language: str = "python"
    code: str
    input_rows: List[Dict[str, Any]] = []
    timeout_sec: int = 15


class SpiderRunRequest(BaseModel):
    instance_id: Optional[int] = None
    flow_json: Dict[str, Any]
    dry_run: bool = False


@app.get("/health")
def health():
    return {"status": "UP", "service": "python-engine"}


@app.get("/demo-site/news", response_class=HTMLResponse)
def demo_news_page(p: int = 1):
    """内置离线演示采集目标页（HTML），用于无外网环境下验证 CSS/XPath/正则 提取与分页循环"""
    items = [
        (f"数据治理专题报道 #{p}-1", f"第 {p} 页：多源异构数据引接能力全面升级"),
        (f"数据治理专题报道 #{p}-2", f"第 {p} 页：实时流动态表 Schema 自适应落库"),
        (f"数据治理专题报道 #{p}-3", f"第 {p} 页：可视化爬虫支持条件分支与嵌套循环"),
    ]
    cards = "\n".join(
        f'<article class="news-item"><h2 class="news-title">{t}</h2><p class="news-summary">{s}</p></article>'
        for t, s in items
    )
    return f"<html><body><h1>行业资讯 第 {p} 页</h1><section>{cards}</section></body></html>"


@app.get("/demo-site/geonames-modifications.txt", response_class=PlainTextResponse)
def demo_geonames_modifications():
    """内置离线 GeoNames 每日增量变更 TSV 模拟端点（19 列标准格式），用于内网环境下验证 1.3 爬虫增量采集"""
    rows = [
        "1808926\tWest Lake\tWest Lake\t西湖,杭州西湖,Xi Hu,Xihu\t30.2431\t120.1415\tH\tLK\tCN\t\t02\t\t\t\t0\t\t12\tAsia/Shanghai\t2026-12-01",
        "1814906\tChongqing\tChongqing\t重庆,重庆市,Chungking\t29.5630\t106.5516\tP\tPPLA\tCN\t\t33\t\t\t\t32054159\t\t237\tAsia/Shanghai\t2026-12-01",
        "1790645\tXiamen\tXiamen\t厦门,厦门市,Amoy\t24.4798\t118.0894\tP\tPPLA2\tCN\t\t07\t\t\t\t5163970\t\t18\tAsia/Shanghai\t2026-12-01",
    ]
    return "\n".join(rows) + "\n"


@app.get("/demo-site/api/items")
def demo_json_api(p: int = 1):
    """内置演示 JSON 接口，用于验证 JsonPath 提取"""
    return {
        "page": p,
        "data": {
            "items": [
                {"id": p * 10 + 1, "title": f"API资讯-{p}-A", "score": 95},
                {"id": p * 10 + 2, "title": f"API资讯-{p}-B", "score": 88},
            ]
        },
    }


@app.api_route("/demo-site/echo", methods=["GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"])
async def demo_http_echo(request: Request):
    """内置 HTTP 请求回显接口，用于验证多方法、Query、Header、Cookie 会话及 JSON/Raw/Form-Data/UrlEncoded 请求体"""
    from email.parser import BytesParser
    from email.policy import default as email_default_policy
    from urllib.parse import parse_qs

    ct = request.headers.get("content-type", "")
    raw_bytes = await request.body()
    raw_text = raw_bytes.decode("utf-8", errors="replace")
    parsed_json = None
    parsed_form: Dict[str, Any] = {}
    if "application/json" in ct.lower() and raw_text.strip():
        try:
            parsed_json = await request.json()
        except Exception:
            parsed_json = None
    elif "application/x-www-form-urlencoded" in ct.lower() and raw_text.strip():
        qs = parse_qs(raw_text, keep_blank_values=True)
        parsed_form = {k: (v[0] if len(v) == 1 else v) for k, v in qs.items()}
    elif "multipart/form-data" in ct.lower() and raw_bytes:
        try:
            msg = BytesParser(policy=email_default_policy).parsebytes(
                f"Content-Type: {ct}\r\nMIME-Version: 1.0\r\n\r\n".encode("utf-8") + raw_bytes
            )
            if msg.is_multipart():
                for part in msg.iter_parts():
                    name = part.get_param("name", header="content-disposition")
                    if name:
                        parsed_form[str(name)] = part.get_content()
        except Exception:
            parsed_form = {}

    payload = {
        "method": request.method,
        "url": str(request.url),
        "queryParams": dict(request.query_params),
        "headers": dict(request.headers),
        "cookies": dict(request.cookies),
        "contentType": ct,
        "json": parsed_json,
        "form": parsed_form,
        "rawBody": raw_text,
    }
    resp = JSONResponse(content=payload)
    if request.query_params.get("set_cookie") == "1":
        resp.set_cookie(key="demo_sid", value="spider-session-2026", path="/")
    return resp


@app.post("/internal/sandbox/exec")
def exec_sandbox(req: SandboxExecRequest, x_internal_token: Optional[str] = Header(default=None)):
    verify_internal_token(x_internal_token)
    if req.language not in ("python", "shell"):
        raise HTTPException(status_code=400, detail=f"Unsupported language: {req.language}")

    with tempfile.TemporaryDirectory() as tmpdir:
        script_path = os.path.join(tmpdir, "script.py" if req.language == "python" else "script.sh")
        with open(script_path, "w", encoding="utf-8") as f:
            f.write(req.code)
        cmd = ["python", script_path] if req.language == "python" else ["sh", script_path]
        try:
            proc = subprocess.run(
                cmd, input=json.dumps(req.input_rows, ensure_ascii=False, allow_nan=False),
                capture_output=True, encoding="utf-8", timeout=min(req.timeout_sec, 60), cwd=tmpdir,
            )
            return {"exit_code": proc.returncode, "stdout": proc.stdout, "stderr": proc.stderr}
        except UnicodeDecodeError:
            raise HTTPException(status_code=422, detail="脚本输出必须使用 UTF-8 编码")
        except subprocess.TimeoutExpired:
            raise HTTPException(status_code=408, detail="Sandbox execution timed out")


@app.post("/internal/spider/run")
async def run_spider(req: SpiderRunRequest, x_internal_token: Optional[str] = Header(default=None)):
    verify_internal_token(x_internal_token)
    interpreter = SpiderInterpreter(
        core_url=CORE_SERVICE_URL,
        internal_token=INTERNAL_TOKEN,
        minio_endpoint=MINIO_ENDPOINT,
        minio_ak=MINIO_ACCESS_KEY,
        minio_sk=MINIO_SECRET_KEY,
    )
    return await interpreter.run(req.flow_json, dry_run=req.dry_run)


class OntFuncParseRequest(BaseModel):
    code: str


class OntFuncExecRequest(BaseModel):
    code: str
    args: Dict[str, Any] = {}


@app.post("/internal/ontology/func/parse")
def parse_ont_func(req: OntFuncParseRequest, x_internal_token: Optional[str] = Header(default=None)):
    verify_internal_token(x_internal_token)
    return parse_python_function(req.code)


@app.post("/internal/ontology/func/exec")
def exec_ont_func(req: OntFuncExecRequest, x_internal_token: Optional[str] = Header(default=None)):
    verify_internal_token(x_internal_token)
    try:
        return exec_python_function(req.code, req.args)
    except Exception as e:
        raise HTTPException(status_code=400, detail=str(e))


# ==================== 2.4 OSDK 内部无参沙箱 ====================
class OsdkSandboxRequest(BaseModel):
    ontology_code: str = "_default"
    code: str


@app.post("/internal/osdk/sandbox")
def osdk_sandbox(req: OsdkSandboxRequest, x_internal_token: Optional[str] = Header(default=None)):
    verify_internal_token(x_internal_token)
    return run_osdk_sandbox(req.ontology_code, req.code)


# ==================== 2.5 MCP 自动工具生成与协议网关 ====================
mcp_registry = McpRegistry(core_url=CORE_SERVICE_URL, internal_token=INTERNAL_TOKEN)


@app.get("/internal/mcp/tools")
def mcp_list_tools(ontology_code: Optional[str] = None, x_internal_token: Optional[str] = Header(default=None)):
    verify_internal_token(x_internal_token)
    tools = mcp_registry.list_tools(ontology_code=ontology_code, include_meta=True)
    return {"tools": tools, "count": len(tools)}


@app.post("/internal/mcp/refresh")
def mcp_refresh_tools(x_internal_token: Optional[str] = Header(default=None)):
    verify_internal_token(x_internal_token)
    return mcp_registry.refresh()


@app.post("/mcp/rpc")
def mcp_jsonrpc_endpoint(body: Dict[str, Any]):
    """外部大模型标准 MCP JSON-RPC 2.0 端点 (initialize / tools/list / tools/call)"""
    return mcp_registry.handle_jsonrpc(body)


@app.get("/mcp/sse")
async def mcp_sse_endpoint():
    """标准 MCP SSE 握手端点"""
    async def event_stream():
        yield "event: endpoint\ndata: /mcp/rpc\n\n"
    return StreamingResponse(event_stream(), media_type="text/event-stream")


# ==================== 2.7 关联分析图算法 (5 大模型) ====================
class GraphAlgoRequest(BaseModel):
    algorithm: str
    nodes: List[Dict[str, Any]] = []
    edges: List[Dict[str, Any]] = []


@app.post("/internal/graph/algorithm")
def graph_algorithm(req: GraphAlgoRequest, x_internal_token: Optional[str] = Header(default=None)):
    verify_internal_token(x_internal_token)
    try:
        return run_graph_algorithm(req.algorithm, req.nodes, req.edges)
    except Exception as e:
        raise HTTPException(status_code=400, detail=str(e))
