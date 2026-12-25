"""Upgrade an existing installation while the original Gateway is running."""
import os
import secrets
import subprocess
from pathlib import Path
from uuid import UUID

os.chdir(Path(__file__).resolve().parent)
p = Path(".env")
lines = p.read_text(encoding="utf8").splitlines()
values = dict(line.split("=", 1) for line in lines if "=" in line and not line.startswith("#"))
updates = {}
if not values.get("GIS_RUNNER_TOKEN"):
    updates["GIS_RUNNER_TOKEN"] = secrets.token_hex(32)
if not values.get("DEER_FLOW_HOST_BASE_DIR"):
    updates["DEER_FLOW_HOST_BASE_DIR"] = "/opt/omnifusion/runtime/deerflow-home"
if not values.get("OMNI_AI_DISCOVERY_TOKEN"):
    updates["OMNI_AI_DISCOVERY_TOKEN"] = secrets.token_hex(32)
if values.get("OMNI_AI_GATEWAY_AUTH_TOKEN"):
    script = """
import httpx, sys
with httpx.Client(base_url='http://127.0.0.1:8001/api/v1/auth/',trust_env=False) as c:
    c.post('login/local', data=dict(username='admin@omnifusion.example.com',password=sys.stdin.readline().strip())).raise_for_status()
    profile = c.get('me').raise_for_status().json()
    path = '/api/agents/data-governance'
    url = 'http://127.0.0.1:8001'+path
    current = c.get(url).raise_for_status().json()
    if current.get('tool_groups') == []:
        c.put(url, json={'tool_groups':['file:read']},headers={'X-CSRF-Token':c.cookies['csrf_token']}).raise_for_status()
    print(profile['id'])
"""
    result = subprocess.run(
        ["docker","compose","--profile","ai","exec","-T","deerflow-gateway","python","-c",script],
        env={**os.environ, **updates}, input=values["DF_ADMIN_PASSWORD"]+"\n",
        text=True, stdout=subprocess.PIPE, check=True)
    owner = str(UUID(result.stdout.strip()))
    if values.get("DF_OWNER_USER_ID") != owner:
        updates["DF_OWNER_USER_ID"] = owner
if updates:
    kept = [line for line in lines if line.partition("=")[0] not in updates]
    temp = p.with_suffix(".env.upgrade")
    with temp.open("x", encoding="utf8", newline="\n") as out:
        out.write("\n".join(kept + [k+"="+v for k,v in updates.items()])+"\n")
    temp.replace(p)
print("Updated fields", sorted(updates))
