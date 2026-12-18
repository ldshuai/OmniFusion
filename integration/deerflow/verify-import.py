"""Run locally with python3. Only a temporary file store in the existing Gateway is used."""
import json, pathlib, subprocess
base = pathlib.Path(__file__).resolve().parent / "agents"
policy = json.loads((base.parent / "mcp-policy.json").read_text(encoding="utf-8"))
expected = set("context_summary etl_catalog etl_graph etl_fields etl_validate quality_profile quality_rules quality_compare quality_validate catalog_search catalog_metrics catalog_aggregate ops_instance ops_failure_summary ops_baseline ops_diff".split())
assert policy["default"] == "deny" and set(policy["tools"]) == expected
assert policy["profiles"] == {"platform":{"server":"omni_platform","tools":list(policy["tools"])}}
assert len({t["javaTool"] for t in policy["tools"].values()}) == 16
doc = json.loads((base / "data-governance.deerflow-agent.json").read_text())
skills = {p.parent.name:p.read_text() for p in (base/"skills").glob("*/SKILL.md")}
assert set(doc["agent"]["skills"]) == set(skills) == {"omni-etl","omni-quality","omni-ops","omni-query"}
assert doc["agent"]["memory_enabled"] is True
extensions = json.loads((base.parent / "mcp-extensions.example.json").read_text(encoding="utf-8"))
disabled = json.loads((base.parent / "mcp-extensions.a03.json").read_text(encoding="utf-8"))
assert set(extensions["mcpServers"]) == set(disabled["mcpServers"])
for server, item in extensions["mcpServers"].items():
    assert item["capability"]["id"] == server and item["enabled"] is True
    assert disabled["mcpServers"][server] == {**item, "enabled": False}
check = r"""
import asyncio, inspect, json, os, sys, tempfile
from pathlib import Path
with tempfile.TemporaryDirectory(prefix="a03-", dir="/tmp") as tmp:
    os.environ["DEER_FLOW_HOME"] = tmp
    from app.gateway.routers import agents as api
    from deerflow.config.paths import get_paths
    from deerflow.persistence.agents.file import FileAgentStore
    from fastapi import HTTPException, Response
    uid = "a03-import-check"
    if not isinstance(api.get_agent_store(), FileAgentStore) or not get_paths().user_agent_dir(uid,"data-governance").resolve().is_relative_to(Path(tmp)):
        raise RuntimeError("Temporary file store required")
    api.get_effective_user_id = lambda: uid
    create = inspect.unwrap(api.import_agent_package)
    export = inspect.unwrap(api.export_agent_package)
    async def verify():
        from deerflow.skills.parser import parse_skill_file
        from deerflow.skills.types import SkillCategory
        from deerflow.config.extensions_config import ExtensionsConfig
        from deerflow.capabilities.runtime import installation_id, selected_mcp_server_names
        cfg, off, doc, skills = json.load(sys.stdin)
        inactive = ExtensionsConfig.model_validate(off)
        config = ExtensionsConfig.model_validate(cfg)
        assert len(config.mcp_servers) == 1
        for skill_name, text in skills.items():
            a = doc["agent"]
            key = "platform"
            server = "omni_" + key
            assert a["mcp_plugins"] == [server]
            for state in (config, inactive):
                assert installation_id(server, state.mcp_servers[server].model_dump()) == server
            assert not selected_mcp_server_names(a["mcp_plugins"], inactive)
            assert selected_mcp_server_names(a["mcp_plugins"], config) == {server}
            m = config.mcp_servers[server]
            assert m.url == "http://python-service:8000/internal/ai/mcp/" + key
            assert m.type == "http" and m.tool_name_prefix and not m.headers
            assert m.headers_from_context.enabled and m.headers_from_context.on_missing == "deny"
            assert m.headers_from_context.headers == {"X-AI-Service-Token":"omni_tool_token","X-AI-Request-Id":"omni_request_id"}
            assert a["tool_groups"] == [] and a["allowed_subagents"] == []
            f = Path(tmp) / "skills" / skill_name / "SKILL.md"
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(text, encoding="utf-8")
            skill = parse_skill_file(f, SkillCategory.CUSTOM)
            assert skill and skill.name == skill_name
        pkg = api.AgentPackage.model_validate(doc)
        name = pkg.agent.name
        await create(pkg, None)
        copy = await export(name, None, Response())
        assert copy == pkg, [k for k,v in pkg.agent.model_dump().items() if copy.agent.model_dump()[k]!=v]
        try:
            await create(pkg, None)
        except HTTPException as e:
            assert e.status_code == 409
        else:
            raise AssertionError("Expected conflict")
        print(name, "MCP binding / 4 skills / memory flag / import / export / 409 OK")
    asyncio.run(verify())
"""
subprocess.run(["docker","exec","-i","-w","/app/backend","dc-deerflow-gateway",
                ".venv/bin/python","-B","-c",check],input=json.dumps([extensions,disabled,doc,skills]).encode(),check=True)
