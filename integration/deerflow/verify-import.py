from pathlib import Path
import json
p=Path(__file__).resolve().parent
def load(name):return json.loads((p/name).read_text(encoding='utf8'))
a=load('agents/data-governance.deerflow-agent.json')['agent']
m=load('mcp-extensions.example.json')['mcpServers']
assert a['name']=='data-governance' and a['memory_enabled'] and (a.get('knowledge_scope') is None or a['knowledge_scope'].get('mode')=='disabled')
assert a['mcp_plugins']==list(m)==['omni_platform']
server=m['omni_platform']
assert server['url'].endswith('/mcp/governance') and not server['enabled']
assert server['headers_from_context']['on_missing']=='deny'
assert server['headers_from_context']['headers']=={'X-AI-Service-Token':'omni_tool_token','X-AI-Request-Id':'omni_request_id'}
assert a['tool_groups']==['file:read']
files=list((p/'agents/skills').glob('*/SKILL.md'))
assert len(files)==len(a['skills']) and {f.parent.name for f in files}==set(a['skills'])
for f in files:assert 'name: '+f.parent.name in f.read_text(encoding='utf8')
print('Static assets OK:',len(files),'skills. Live import not tested.')
