from __future__ import annotations

import json
import time
from typing import Any, Dict, List, Optional

import httpx


def _json_schema_type(py_or_ont_type: str) -> str:
    t = (py_or_ont_type or "string").lower()
    if t in ("int", "integer", "long", "bigint"):
        return "integer"
    if t in ("float", "double", "number", "decimal"):
        return "number"
    if t in ("bool", "boolean"):
        return "boolean"
    if t.startswith("list") or t == "array":
        return "array"
    if t.startswith("dict") or t in ("json", "object"):
        return "object"
    return "string"


class McpRegistry:
    """
    2.5 动态本体 MCP 接口工具自动注册与执行网关。
    自动同步本体语义层（对象类型、关系类型）、标准化动作类型（mcp_enabled=true）与已发布 Python 函数，
    对外暴露完全符合 MCP 2024-11-05 JSON-RPC 2.0 规范的工具描述与执行分发，并全量写入 mcp_call_log 审计日志。
    """

    def __init__(self, core_url: str, internal_token: str):
        self.core_url = core_url.rstrip("/")
        self.internal_token = internal_token
        self._tools: Dict[str, Dict[str, Any]] = {}
        self._last_refreshed: float = 0.0

    def _headers(self) -> Dict[str, str]:
        return {"X-Internal-Token": self.internal_token}

    def refresh(self) -> Dict[str, Any]:
        with httpx.Client(timeout=15.0, headers=self._headers()) as client:
            resp = client.get(f"{self.core_url}/internal/osdk/meta/_all")
            resp.raise_for_status()
            all_meta = resp.json().get("data") or []

        tools: Dict[str, Dict[str, Any]] = {}
        for meta in all_meta:
            ont = meta.get("ontology") or {}
            ont_code = ont.get("code", "default")
            ont_name = ont.get("name", ont_code)

            # 1. 对象类型 -> 查询列表 & 主键详情工具
            for ot in meta.get("objectTypes") or []:
                api = ot["api_name"]
                disp = ot.get("display_name", api)
                q_name = f"ont_{ont_code}_query_{api}"
                tools[q_name] = {
                    "name": q_name,
                    "description": f"[{ont_name}] 检索对象类型「{disp}({api})」的实例列表，支持关键词与分页",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "keyword": {"type": "string", "description": "全文关键词过滤（可选）"},
                            "limit": {"type": "integer", "description": "返回最大条数，默认20", "default": 20},
                            "offset": {"type": "integer", "description": "分页偏移量，默认0", "default": 0},
                        },
                        "required": [],
                    },
                    "_meta": {"ontology_code": ont_code, "tool_kind": "ONTOLOGY", "op": "QUERY_OBJECT", "api": api},
                }

                g_name = f"ont_{ont_code}_get_{api}"
                tools[g_name] = {
                    "name": g_name,
                    "description": f"[{ont_name}] 按主键精准获取「{disp}({api})」单个对象详情",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "pk": {"type": "string", "description": f"对象主键值 ({ot.get('pk_property', 'pk')})"},
                        },
                        "required": ["pk"],
                    },
                    "_meta": {"ontology_code": ont_code, "tool_kind": "ONTOLOGY", "op": "GET_OBJECT", "api": api},
                }

            # 2. 关系类型 -> 关系列表查询工具
            for lt in meta.get("linkTypes") or []:
                lapi = lt["api_name"]
                ldisp = lt.get("display_name", lapi)
                l_name = f"ont_{ont_code}_links_{lapi}"
                tools[l_name] = {
                    "name": l_name,
                    "description": f"[{ont_name}] 查询关系类型「{ldisp}({lapi})」({lt.get('source_api_name')} -> {lt.get('target_api_name')}) 的关联实例",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "limit": {"type": "integer", "description": "返回最大条数，默认20", "default": 20},
                            "offset": {"type": "integer", "description": "偏移量，默认0", "default": 0},
                        },
                        "required": [],
                    },
                    "_meta": {"ontology_code": ont_code, "tool_kind": "LINK", "op": "QUERY_LINK", "api": lapi},
                }

            # 3. 动作类型 (mcp_enabled=True) -> 自动注册为 MCP 工具
            for act in meta.get("actions") or []:
                if not act.get("mcp_enabled", True):
                    continue
                acode = act["code"]
                t_name = f"act_{ont_code}_{acode}"
                props: Dict[str, Any] = {}
                required: List[str] = []
                for p in act.get("params") or []:
                    pname = p.get("name")
                    if not pname:
                        continue
                    props[pname] = {
                        "type": _json_schema_type(p.get("type", "string")),
                        "description": p.get("description") or pname,
                    }
                    if p.get("required"):
                        required.append(pname)
                tools[t_name] = {
                    "name": t_name,
                    "description": f"[{ont_name}] 执行本体动作「{act.get('name', acode)}」: {act.get('description') or ''}",
                    "inputSchema": {"type": "object", "properties": props, "required": required},
                    "_meta": {"ontology_code": ont_code, "tool_kind": "ACTION", "op": "EXEC_ACTION", "code": acode},
                }

            # 4. 已发布且启用 MCP 的本体函数 -> 自动注册为 MCP 工具
            for fn in meta.get("functions") or []:
                if not fn.get("published") or not fn.get("mcp_enabled", True):
                    continue
                fcode = fn["code"]
                t_name = f"fn_{ont_code}_{fcode}"
                props = {}
                required = []
                for p in fn.get("params") or []:
                    pname = p.get("name")
                    if not pname:
                        continue
                    prop_def: Dict[str, Any] = {
                        "type": _json_schema_type(p.get("type", "string")),
                        "description": p.get("description") or pname,
                    }
                    if p.get("default") is not None:
                        prop_def["default"] = p["default"]
                    props[pname] = prop_def
                    if p.get("required"):
                        required.append(pname)
                tools[t_name] = {
                    "name": t_name,
                    "description": f"[{ont_name}] 调用本体函数「{fn.get('name', fcode)}」-> {fn.get('return_type', 'Any')}: {fn.get('description') or ''}",
                    "inputSchema": {"type": "object", "properties": props, "required": required},
                    "_meta": {"ontology_code": ont_code, "tool_kind": "FUNCTION", "op": "EXEC_FUNCTION", "code": fcode},
                }

        self._tools = tools
        self._last_refreshed = time.time()
        return {"refreshed": True, "toolCount": len(tools)}

    def ensure_loaded(self) -> None:
        if not self._tools or (time.time() - self._last_refreshed > 30):
            self.refresh()

    def list_tools(self, ontology_code: Optional[str] = None, include_meta: bool = False) -> List[Dict[str, Any]]:
        self.ensure_loaded()
        out = []
        for t in self._tools.values():
            if ontology_code and t["_meta"]["ontology_code"] != ontology_code:
                continue
            item = {
                "name": t["name"],
                "description": t["description"],
                "inputSchema": t["inputSchema"],
            }
            if include_meta:
                item["ontologyCode"] = t["_meta"]["ontology_code"]
                item["toolKind"] = t["_meta"]["tool_kind"]
            out.append(item)
        return out

    def call_tool(self, name: str, arguments: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        self.ensure_loaded()
        args = arguments or {}
        tool = self._tools.get(name)
        if not tool:
            # 尝试刷新一次以兼容刚发布的动作/函数
            self.refresh()
            tool = self._tools.get(name)
        if not tool:
            raise ValueError(f"未找到 MCP 工具: {name}")

        meta = tool["_meta"]
        ont_code = meta["ontology_code"]
        kind = meta["tool_kind"]
        op = meta["op"]
        t0 = time.perf_counter()
        status = "SUCCESS"
        result_data: Any = None
        err_msg = ""

        try:
            with httpx.Client(timeout=20.0, headers=self._headers()) as client:
                if op == "QUERY_OBJECT":
                    spec = {
                        "keyword": args.get("keyword", ""),
                        "limit": int(args.get("limit", 20)),
                        "offset": int(args.get("offset", 0)),
                    }
                    r = client.post(f"{self.core_url}/internal/osdk/{ont_code}/objects/{meta['api']}/query", json=spec)
                elif op == "GET_OBJECT":
                    pk = args.get("pk")
                    if not pk:
                        raise ValueError("缺少必填参数 pk")
                    r = client.get(f"{self.core_url}/internal/osdk/{ont_code}/objects/{meta['api']}/{pk}")
                elif op == "QUERY_LINK":
                    limit = int(args.get("limit", 20))
                    offset = int(args.get("offset", 0))
                    r = client.get(f"{self.core_url}/internal/osdk/{ont_code}/links/{meta['api']}?limit={limit}&offset={offset}")
                elif op == "EXEC_ACTION":
                    r = client.post(f"{self.core_url}/internal/osdk/{ont_code}/actions/{meta['code']}", json=args)
                elif op == "EXEC_FUNCTION":
                    r = client.post(f"{self.core_url}/internal/osdk/{ont_code}/functions/{meta['code']}", json=args)
                else:
                    raise ValueError(f"不支持的工具操作: {op}")

                if r.status_code >= 400:
                    raise ValueError(r.text)
                body = r.json()
                if body.get("code", 0) not in (0, 200):
                    raise ValueError(body.get("message", "执行失败"))
                result_data = body.get("data")
        except Exception as e:
            status = "ERROR"
            err_msg = str(e)
            result_data = {"error": err_msg}
        finally:
            latency_ms = int((time.perf_counter() - t0) * 1000)
            self._write_audit_log(ont_code, name, kind, args, status, result_data if status == "SUCCESS" else err_msg, latency_ms)

        text_payload = json.dumps(result_data, ensure_ascii=False, default=str)
        return {
            "content": [{"type": "text", "text": text_payload}],
            "isError": status != "SUCCESS",
            "structuredContent": result_data,
        }

    def _write_audit_log(self, ont_code: str, tool_name: str, tool_kind: str,
                         args: Dict[str, Any], status: str, result: Any, latency_ms: int) -> None:
        try:
            payload = {
                "ontology_code": ont_code,
                "tool_name": tool_name,
                "tool_kind": tool_kind,
                "args_summary": json.dumps(args, ensure_ascii=False, default=str)[:1500],
                "status": status,
                "result_summary": (result if isinstance(result, str) else json.dumps(result, ensure_ascii=False, default=str))[:1500],
                "latency_ms": latency_ms,
            }
            with httpx.Client(timeout=5.0, headers=self._headers()) as client:
                client.post(f"{self.core_url}/internal/mcp/log", json=payload)
        except Exception:
            pass

    def handle_jsonrpc(self, req: Dict[str, Any]) -> Dict[str, Any]:
        rpc_id = req.get("id")
        method = req.get("method", "")
        params = req.get("params") or {}

        try:
            if method == "initialize":
                return {
                    "jsonrpc": "2.0",
                    "id": rpc_id,
                    "result": {
                        "protocolVersion": "2024-11-05",
                        "capabilities": {"tools": {"listChanged": True}},
                        "serverInfo": {"name": "omnifusion-ontology-mcp", "version": "3.0.0"},
                    },
                }
            if method in ("notifications/initialized", "ping"):
                return {"jsonrpc": "2.0", "id": rpc_id, "result": {}}
            if method == "tools/list":
                return {"jsonrpc": "2.0", "id": rpc_id, "result": {"tools": self.list_tools(include_meta=False)}}
            if method == "tools/call":
                res = self.call_tool(params.get("name", ""), params.get("arguments") or {})
                return {"jsonrpc": "2.0", "id": rpc_id, "result": res}
            return {
                "jsonrpc": "2.0",
                "id": rpc_id,
                "error": {"code": -32601, "message": f"Method not found: {method}"},
            }
        except Exception as e:
            return {
                "jsonrpc": "2.0",
                "id": rpc_id,
                "error": {"code": -32000, "message": str(e)},
            }
