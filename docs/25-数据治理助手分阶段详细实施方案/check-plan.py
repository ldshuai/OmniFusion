"""Static design checks. No service calls or database access."""
from pathlib import Path
import json,re,runpy,xml.etree.ElementTree as ET
from urllib.parse import unquote
T=Path(__file__).resolve().parent
D=T.parent
G=D/'26-数据治理助手架构图'
I=D.parent/'integration/deerflow'
A=T/'附录'
def read(p):return p.read_text(encoding='utf8')
def check(v,msg):
 if not v:raise ValueError(str(msg))
docs=[D/'23-数据治理助手系统概要设计.md',D/'24-数据治理助手业务页面双向交互设计.md',G/'README.md',I/'README.md',*T.rglob('*.md')]
links=0
for p in docs:
 s=read(p)
 for u in re.findall(r'\]\(([^)\n]+)\)',s):
  if u.startswith(('https://','http://','#')):continue
  target=p.parent/unquote(u.split('#')[0])
  check(target.exists(),(p,u))
  if '#L' in u:
   num=int(u.split('#L')[1])
   check('@' in read(target).splitlines()[num-1],('source line moved',u))
  links+=1
 for v in re.findall(r'```json\n(.*?)\n```',s,re.S):json.loads(v)
 for v in re.findall('^data: (.+)$',s,re.M):json.loads(v)
 for obsolete in ('25-数据治理智能体','23-数据治理平台智能体','python-service:8000/internal/ai/mcp','A06-知识中心','全员共享','@14@'):
  check(obsolete not in s,(p,obsolete))
stages={}
for i in range(16):
 files=list(T.glob(f'{i:02}-*.md'))
 check(len(files)==1,i)
 stages[i]=read(files[0])
 check(f'P{i:02}-T2' in stages[i] and f'P{i:02}-01' in stages[i],i)
tools=json.loads(read(A/'mcp-tools.json'))
try:
 from jsonschema import Draft202012Validator as Validator
except ImportError:Validator=None
for key in ('name','id'):check(len(tools)==len({t[key] for t in tools}),key)
catalog=read(A/'MCP工具完整清单.md')
matrix=read(A/'功能覆盖与验收矩阵.md')
mapping=read(A/'Java方法映射.md')
for t in tools:
 ident=t['id'];name=t['name'];m=t['meta'];sch=t['inputSchema']
 check(re.fullmatch('[a-z][a-z0-9_]{1,63}',name),name)
 check(set(sch['required'])<=set(sch['properties']) and not sch['additionalProperties'],name)
 check(m['permission']=='governance.'+name,name)
 check(name in read(I/'agents/skills'/m['skill']/'SKILL.md'),name)
 for md in (matrix,catalog,mapping,stages[m['stage']]):check(md.count('|'+ident+'|')==1,ident)
 if Validator:
  for key in ['inputSchema','outputSchema']:Validator.check_schema(t[key])
  sample={k:{'boolean':True,'integer':1,'array':[],'object':{},'string':'test'}[sch['properties'][k]['type']] for k in sch['required']}
  Validator(sch).validate(sample)
  check(not Validator(sch).is_valid({**sample,'unexpected':1}),name)
  Validator(t['outputSchema']).validate({'requestId':'r1','status':'ok','data':{}})
examples=read(A/'调用样例与故障注入.md')
named={t['name']:t for t in tools}
tested=0
for block in re.findall(r'```json\n(.*?)\n```',examples,re.S):
 for item in json.loads(block):
  t=named[item['name']]
  if Validator:
   Validator(t['inputSchema']).validate(item['arguments'])
   Validator(t['outputSchema']).validate(item['expected'])
  tested+=1
check(tested>=16,tested)
for file in set(re.findall(r'\(([^)]+Controller.java)#L\d+\)',mapping)):
 p=A/file
 targets=re.findall(r'@(?:Get|Post|Put|Delete|Patch)Mapping[^\n]*\n(?:[ \t]*@[A-Z][^\n]*\n)*\s*public [^\n(]*? (\w+)\(',read(p))
 for method in targets:check(p.stem+'.'+method in mapping,(p.name,method))
for i in range(1,15):
 svg=G/f'S{i:02}.svg'
 ET.parse(svg)
 check(read(svg).strip() in read(G/'index.html'),svg)
 check(any(svg.name in read(p) for p in docs[:2]),svg.name)
runpy.run_path(str(I/'verify-import.py'))
print(f'{len(docs)} documents, {links} links, 16 phases, {len(tools)} tools, 14 figures. Schema validation: {bool(Validator)}')
