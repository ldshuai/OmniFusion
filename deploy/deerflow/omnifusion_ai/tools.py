"""Restricted OmniFusion business tools for DeerFlow Gateway.

All tool calls are forwarded exclusively to OmniFusion Java's dedicated
restricted tool endpoint using a short-lived signed service token from
``config.configurable``. No direct DB/MinIO/OSDK/MCP access is permitted.
"""

from __future__ import annotations

import json
import logging
import os
from typing import Any

import httpx
from langchain_core.runnables import RunnableConfig
from langchain_core.tools import tool

logger = logging.getLogger(__name__)

_DEFAULT_CORE_URL = "http://core-service:8080"
_TOOL_TIMEOUT_SECONDS = 15.0


def _invoke_java_tool(
    tool_name: str,
    params: dict[str, Any],
    config: RunnableConfig | None,
) -> str:
    configurable = (config or {}).get("configurable") or {}
    service_token = configurable.get("omni_service_token")
    request_id = str(configurable.get("omni_request_id") or "")
    context_kind = configurable.get("omni_context_kind")
    context_ref = configurable.get("omni_context_ref")

    if not service_token or not isinstance(service_token, str):
        logger.warning("OmniFusion tool call rejected locally: missing service token (requestId=%s, tool=%s)", request_id, tool_name)
        return json.dumps({"ok": False, "errorCode": "AI_UNAUTHORIZED", "message": "缺少有效的服务凭据"}, ensure_ascii=False)

    core_url = os.environ.get("OMNI_CORE_URL", _DEFAULT_CORE_URL).rstrip("/")
    payload: dict[str, Any] = {
        "tool": tool_name,
        "params": params,
    }
    if context_kind or context_ref:
        payload["context"] = {
            "kind": context_kind,
            "ref": context_ref,
        }

    headers = {
        "Content-Type": "application/json",
        "X-AI-Service-Token": service_token,
        "X-AI-Request-Id": request_id,
    }

    try:
        with httpx.Client(timeout=_TOOL_TIMEOUT_SECONDS) as client:
            resp = client.post(f"{core_url}/internal/ai/tools/invoke", json=payload, headers=headers)
        if resp.status_code >= 400:
            error_code = f"HTTP_{resp.status_code}"
            try:
                body = resp.json()
                error_code = str(body.get("errorCode") or body.get("code") or error_code)
            except Exception:
                pass
            logger.warning("OmniFusion tool call failed (requestId=%s, tool=%s, status=%s, errorCode=%s)", request_id, tool_name, resp.status_code, error_code)
            return json.dumps(
                {"ok": False, "errorCode": error_code, "message": "业务工具调用被拒绝或执行失败"},
                ensure_ascii=False,
            )
        body = resp.json()
        data = body.get("data") if isinstance(body, dict) and "data" in body else body
        return json.dumps(data, ensure_ascii=False)
    except httpx.TimeoutException:
        logger.warning("OmniFusion tool call timeout (requestId=%s, tool=%s)", request_id, tool_name)
        return json.dumps({"ok": False, "errorCode": "TOOL_TIMEOUT", "message": "业务工具响应超时"}, ensure_ascii=False)
    except Exception:
        logger.warning("OmniFusion tool call transport error (requestId=%s, tool=%s)", request_id, tool_name)
        return json.dumps({"ok": False, "errorCode": "TOOL_UNAVAILABLE", "message": "业务工具服务暂不可用"}, ensure_ascii=False)


@tool("etl_catalog")
def etl_catalog_tool(category: str = "", config: RunnableConfig = None) -> str:
    """查询 OmniFusion 平台允许 AI 助手使用的离线 ETL 算子目录（只读）。

    Args:
        category: 可选算子分类过滤（例如 IO、TRANSFORM、CLEAN、AGGREGATE）；留空返回全部已授权算子。
    """
    params: dict[str, Any] = {}
    if category and isinstance(category, str) and category.strip():
        params["category"] = category.strip()
    return _invoke_java_tool("etl.catalog", params, config)


@tool("ops_failure_summary")
def ops_failure_summary_tool(
    from_time: str,
    to_time: str,
    task_type: str = "",
    task_id: int | None = None,
    page: int = 1,
    size: int = 20,
    config: RunnableConfig = None,
) -> str:
    """按 Asia/Shanghai 半开时间区间 [from_time, to_time) 汇总平台失败任务实例与失败节点（只读，不截断）。

    Args:
        from_time: 起始时间（含），格式 yyyy-MM-dd HH:mm:ss 或 ISO-8601。
        to_time: 结束时间（不含），格式 yyyy-MM-dd HH:mm:ss 或 ISO-8601。
        task_type: 可选任务类型（ETL / SPIDER / QUALITY）。
        task_id: 可选具体任务 ID。
        page: 页码（从 1 开始）。
        size: 每页条数（1-50）。
    """
    params: dict[str, Any] = {
        "from": from_time,
        "to": to_time,
        "page": page,
        "size": size,
    }
    if task_type and isinstance(task_type, str) and task_type.strip():
        params["taskType"] = task_type.strip()
    if task_id is not None:
        params["taskId"] = task_id
    return _invoke_java_tool("ops.failureSummary", params, config)


@tool("ops_instance")
def ops_instance_tool(instance_id: int, config: RunnableConfig = None) -> str:
    """按任务实例 ID 执行本地脱敏运维诊断，定位首个失败节点、下游未执行节点与排查步骤（只读，禁止重跑）。

    Args:
        instance_id: 任务实例 ID。
    """
    return _invoke_java_tool("ops.instance", {"instanceId": instance_id}, config)
