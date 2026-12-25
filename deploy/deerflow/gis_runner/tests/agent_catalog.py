"""Exercise the real Gateway import, native skill and deferred tool indexes offline."""
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
from uuid import uuid4

import prepare

def initialize():
    result = subprocess.run([sys.executable, "/opt/initialize.py"], check=True,
                            input=secrets.token_urlsafe(32)+"Aa1!\n", stdout=subprocess.PIPE, text=True)
    return next(line.split("=",1)[1] for line in result.stdout.splitlines() if line.startswith("OMNI_OWNER="))

owner = initialize()
os.environ["OMNI_AGENT_OWNER"] = owner
user = prepare.HOME / "users" / owner
assert (user / ".omni-gis-skills-v1").exists()
prepare.prepare()
from deerflow.config.agents_config import load_agent_config
for name in prepare.GIS_AGENTS:
    config = load_agent_config(name, user_id=owner)
    assert config.memory_enabled == (name == "data-governance")
    assert set(prepare.GIS_SKILLS).issubset(config.skills)
    assert config.tool_groups == ["file:read"] and config.mcp_plugins == ["omni_platform"]
print("governance imports passed")

from unittest.mock import patch
import yaml
import deerflow.tools
from app.gateway.services import build_run_config
from deerflow.agents.lead_agent import agent
from deerflow.skills.catalog import SkillCatalog
from deerflow.tools.mcp_metadata import tag_mcp_tool
from langchain_core.tools import StructuredTool

# Replace only the offline MCP transport with the actual registered Core tool schemas.
catalog = []
for definition in json.loads(Path("/opt/mcp-tools.json").read_text()):
    if definition["name"] not in prepare.GIS_TOOLS | {"file_list", "etl_list_operators"}:
        continue
    tool = StructuredTool.from_function(lambda **kwargs: None, name="omni_platform_"+definition["name"],
                                        description=definition["description"], args_schema=definition["inputSchema"])
    catalog.append(tag_mcp_tool(tool, server_name="omni_platform", transport="http"))
base_tools = deerflow.tools.get_available_tools

def local_tools(*args, **kwargs):
    kwargs["include_mcp"] = False
    return base_tools(*args, **kwargs) + catalog

deerflow.tools.get_available_tools = local_tools
prepare.apply_gis_scope()
prepare.apply_gis_scope()
prepare.apply_thread_tool_promotion_patch()
other = user / "agents" / "other"
other.mkdir()
(other / "config.yaml").write_text(yaml.safe_dump({"name":"other","tool_groups":["file:read"]}))

def build(name, grants, resume=False, **flags):
    context = dict(user_id=owner, model_name="omnifusion",
                   secrets={"omni_tool_token":"fixture","omni_request_id":str(uuid4()),
                            "omni_gis_scope":",".join(grants),"omni_gis_resume":str(resume).lower()}, **flags)
    with patch.object(agent, "_complete_assembly", wraps=agent._complete_assembly) as capture:
        config = build_run_config("omni-test", {"context":context}, None, assistant_id=name)
        agent.assemble_lead_agent(config)
        result = capture.call_args.kwargs
    tools = {tool.name:tool for tool in result["tools"]}
    assert not {"bash","write_file","str_replace"} & tools.keys()
    expected = set() if name not in prepare.GIS_AGENTS or flags else grants
    found = {name.removeprefix("omni_platform_") for name in result["deferred_names"] if "sandbox_" in name}
    assert found == set(expected), (name, found, expected)
    search = tools["tool_search"]
    for logical in prepare.GIS_TOOLS | {"file_list","etl_list_operators"}:
        target = "omni_platform_"+logical
        matches = search.func(query="select:"+target, tool_call_id="test").update["promoted"]["names"]
        assert (target in matches) == (logical in expected or (not resume and logical not in prepare.GIS_TOOLS))
    skills = SkillCatalog(tuple(result["enabled_skills"]))
    assert (skills.names & set(prepare.GIS_SKILLS)) == (set(prepare.GIS_SKILLS) if expected else set())
    assert "omni-file" in skills.names
    return skills

for name in prepare.GIS_AGENTS:
    skills = build(name, prepare.GIS_TOOLS)
    for query, expected in [
        ("PostGIS 空间缓冲分析写回新表", "omni-gis-vector"),
        ("请转换道路目录，输出 GPKG", "omni-gis-vector"),
        ("重采样分类栅格，保留原有类别", "omni-gis-raster"),
        ("生成带中文图例的专题图，输出 PNG", "omni-gis-qgis-map"),
        ("缺失 CRS 的数据探查", "omni-gis-vector"),
    ]:
        match = skills.search(query)[0]
        assert match.name == expected, (query,match.name)
        print(name, query, match.name)
    assert not any(s.name in prepare.GIS_SKILLS for s in skills.search("你好"))
    assert skills.search("omni-etl")[0].name == "omni-etl"
    assert skills.search("omni-file")[0].name == "omni-file"
    print(name, "ordinary greeting and governance lookup passed")
    build(name, set())
    build(name, {"sandbox_job_status","sandbox_publish_outputs"}, resume=True)
    build(name, {"sandbox_job_status"}, resume=True)
    build(name, prepare.GIS_TOOLS, is_subagent=True)
build("other", prepare.GIS_TOOLS)
print("Gateway skill and tool isolation passed")
