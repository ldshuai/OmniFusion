"""Outbound model egress guard middleware for OmniFusion AI Assistant.

Intercepts EVERY model call (initial turn, multi-turn history, tool responses,
tool errors, and retries) via ``wrap_model_call`` / ``awrap_model_call``:
1. Restricts bound tools strictly to the configured OmniFusion business tool allowlist.
2. Verifies the target model base_url matches the configured allowed provider.
3. Scans all outbound messages (including system, human, AI, and tool messages)
   for synthetic secret markers, credentials, connection strings, private keys,
   and raw stack traces. Blocks outbound transmission before calling the provider.
4. Never logs raw message text or matched secrets — only request metadata and reason codes.
"""

from __future__ import annotations

import logging
import os
import re
from collections.abc import Awaitable, Callable
from typing import Any, override

from langchain.agents.middleware import AgentMiddleware
from langchain.agents.middleware.types import ModelCallResult, ModelRequest, ModelResponse
from langchain_core.messages import AIMessage

logger = logging.getLogger(__name__)


class OmniEgressBlockedError(RuntimeError):
    """Raised when an outbound model payload violates OmniFusion egress policy."""

    def __init__(self, reason_code: str) -> None:
        self.reason_code = reason_code
        super().__init__(f"EGRESS_BLOCKED:{reason_code}")


_SECRET_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("SYNTHETIC_SECRET_MARKER", re.compile(r"(?i)(?:OMNI_TEST_SECRET|SYNTHETIC_SECRET|CANARY_SECRET|SECRET_MARKER_[A-Z0-9_-]+)")),
    ("PRIVATE_KEY", re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")),
    ("CONNECTION_STRING", re.compile(r"(?i)\b(?:jdbc:(?:postgresql|mysql|oracle|sqlserver)|postgres(?:ql)?|mysql|mongodb(?:\+srv)?|redis|amqp)://[^\s'\"<>]+")),
    ("BEARER_OR_API_KEY", re.compile(r"(?i)(?:\bBearer\s+[A-Za-z0-9._-]{16,}|\bsk-[A-Za-z0-9]{16,}|\b(?:api[_-]?key|access[_-]?token|secret[_-]?key|password|passwd|db_pass)\s*[:=]\s*['\"]?[^\s'\",;]{6,})")),
    ("INTERNAL_TOKEN_HEADER", re.compile(r"(?i)\b(?:X-AI-Service-Token|X-Internal-Token|OMNI_AI_API_KEY|OMNI_AI_SERVICE_SECRET|DC_INTERNAL_TOKEN|DC_JWT_SECRET|DC_SM4_KEY)\b")),
    ("RAW_STACK_TRACE", re.compile(r"(?:Traceback \(most recent call last\):|\n\s+at\s+(?:com\.datacollect|org\.springframework|java\.sql)\.)")),
)


def _extract_text_fragments(value: Any) -> list[str]:
    if value is None:
        return []
    if isinstance(value, str):
        return [value]
    if isinstance(value, list):
        out: list[str] = []
        for item in value:
            out.extend(_extract_text_fragments(item))
        return out
    if isinstance(value, dict):
        out = []
        for v in value.values():
            out.extend(_extract_text_fragments(v))
        return out
    content = getattr(value, "content", None)
    if content is not None:
        return _extract_text_fragments(content)
    return []


def _scan_text_for_violation(text: str) -> str | None:
    if not text:
        return None
    for code, pattern in _SECRET_PATTERNS:
        if pattern.search(text):
            return code
    return None


class OmniEgressGuardMiddleware(AgentMiddleware):
    """Fail-closed outbound guard on every LLM invocation."""

    def __init__(self, allowed_tools: list[str] | None = None) -> None:
        super().__init__()
        if allowed_tools is not None:
            self._allowed_tools = frozenset(allowed_tools)
        else:
            env_val = os.environ.get("OMNI_AI_ALLOWED_TOOLS", "etl_catalog")
            self._allowed_tools = frozenset(t.strip() for t in env_val.split(",") if t.strip())
        self._allowed_base_url = (os.environ.get("OMNI_AI_BASE_URL") or "").strip().rstrip("/")

    def _check_provider(self, request: ModelRequest) -> None:
        if not self._allowed_base_url:
            return
        model = getattr(request, "model", None)
        if model is None:
            return
        base_url = getattr(model, "openai_api_base", None) or getattr(model, "base_url", None)
        if base_url is not None:
            actual = str(base_url).strip().rstrip("/")
            if actual and actual != self._allowed_base_url:
                logger.warning("OmniEgressGuard blocked disallowed model provider")
                raise OmniEgressBlockedError("DISALLOWED_PROVIDER")

    def _filter_tools(self, request: ModelRequest) -> ModelRequest:
        tools = getattr(request, "tools", None)
        if not tools:
            return request
        filtered = []
        for t in tools:
            name = getattr(t, "name", None) if not isinstance(t, dict) else t.get("name") or (t.get("function") or {}).get("name")
            if name in self._allowed_tools:
                filtered.append(t)
        if len(filtered) != len(tools):
            return request.override(tools=filtered)
        return request

    def _inspect_payload(self, request: ModelRequest) -> None:
        self._check_provider(request)

        system_msg = getattr(request, "system_message", None)
        if system_msg is not None:
            for frag in _extract_text_fragments(system_msg):
                violation = _scan_text_for_violation(frag)
                if violation:
                    logger.warning("OmniEgressGuard blocked outbound system payload (reason=%s)", violation)
                    raise OmniEgressBlockedError(violation)

        for msg in getattr(request, "messages", None) or []:
            for frag in _extract_text_fragments(msg):
                violation = _scan_text_for_violation(frag)
                if violation:
                    logger.warning("OmniEgressGuard blocked outbound message payload (reason=%s, role=%s)", violation, getattr(msg, "type", "unknown"))
                    raise OmniEgressBlockedError(violation)
            tool_calls = getattr(msg, "tool_calls", None)
            if tool_calls:
                for frag in _extract_text_fragments(tool_calls):
                    violation = _scan_text_for_violation(frag)
                    if violation:
                        logger.warning("OmniEgressGuard blocked outbound tool_call payload (reason=%s)", violation)
                        raise OmniEgressBlockedError(violation)

    @override
    def wrap_model_call(
        self,
        request: ModelRequest,
        handler: Callable[[ModelRequest], ModelResponse],
    ) -> ModelCallResult:
        request = self._filter_tools(request)
        try:
            self._inspect_payload(request)
        except OmniEgressBlockedError as blocked:
            return ModelResponse(result=[AIMessage(content=f"EGRESS_BLOCKED:{blocked.reason_code}")])
        return handler(request)

    @override
    async def awrap_model_call(
        self,
        request: ModelRequest,
        handler: Callable[[ModelRequest], Awaitable[ModelResponse]],
    ) -> ModelCallResult:
        request = self._filter_tools(request)
        try:
            self._inspect_payload(request)
        except OmniEgressBlockedError as blocked:
            return ModelResponse(result=[AIMessage(content=f"EGRESS_BLOCKED:{blocked.reason_code}")])
        return await handler(request)
