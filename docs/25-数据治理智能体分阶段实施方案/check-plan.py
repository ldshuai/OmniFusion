"""从项目工作树只读检查实施手册与导入资料。无需网络和第三方库。"""
import base64
import json
import xml.etree.ElementTree as ET
from pathlib import Path
import re
from urllib.parse import unquote

PLAN = Path(__file__).resolve().parent
ROOT = PLAN.parents[1]
X = ROOT / 'integration/deerflow'


def check(ok, message):
    if not ok:
        raise ValueError(message)


# 每阶段 G/M/B/F/D/T/H 的任务数。任务发生有意变化时同时更新此表。
COUNTS = ("1132222", "1152122", "1131222", "1132222", "1154342", "1121222",
          "1131322", "1133122", "1143122", "1132122", "1132122", "1122222")


def unique_keys(pairs):
    obj = dict(pairs)
    check(len(obj) == len(pairs), 'JSON 出现重复字段')
    return obj


def documents():
    phases = sorted(PLAN.glob('A[0-9][0-9]-*.md'))
    check([p.name[:3] for p in phases] == [f'A{i:02}' for i in range(12)], '阶段缺失或重复')
    files = list(PLAN.glob('*.md'))
    for pattern in ('23-*.md', '24-*.md', '26-*/README.md'):
        matches = list(PLAN.parent.glob(pattern))
        check(len(matches) == 1, pattern)
        files.extend(matches)
    for pattern in ('README.md', '范围矩阵.md', 'A03附*.md', 'A04附*.md', '逐文件实施审查.md'):
        check(len(list(PLAN.glob(pattern))) == 1, f'{pattern} 缺失或重复')
    for code, number in zip(('E01','Q01','D02','O02'), range(7,11)):
        for path in [next(PLAN.parent.glob('24-*.md')), PLAN/'范围矩阵.md', phases[number]]:
            check(code in path.read_text(), f'{path.name} 缺少 {code}')
    gallery = next(PLAN.parent.glob('26-*/README.md')).parent
    for name in 'S1 S2 S3 S4 S5 S6 S7 D1 D2 P1 P2'.split():
        svg = gallery/(name + '.svg')
        ET.parse(svg)
        check(base64.b64encode(svg.read_bytes()).decode() in (gallery/'index.html').read_text(), f'{name} 与离线图册不一致')
    links = 0
    for p in files:
        for body in re.findall(r'```json\n(.*?)\n```', p.read_text(), re.S):
            json.loads(body, object_pairs_hook=unique_keys)
        for url in re.findall(r'\]\(([^)\n]+)\)', p.read_text()):
            if url.startswith(('http:', 'https:', '#', 'mailto:')):
                continue
            path = p.parent / unquote(url.split('#')[0])
            check(path.exists(), f'{p.name} 链接缺失 {url}')
            links += 1
    for name in ('deploy/docker-compose.yml', 'deploy/compose.ai.yml', 'deploy/deerflow/omnifusion_ai/tools.py',
                 'deploy/deerflow/omnifusion_ai/egress_guard.py', 'backend-core/pom.xml',
                 'frontend-web/package.json', 'frontend-web/src/api/ai.ts', 'frontend-web/src/stores/aiAssistant.ts',
                 'shared-spatial/src/main/java', 'python-engine/app/main.py', 'deploy/with-test-services.sh',
                 'integration/deerflow/verify-import.py', 'deploy/deerflow-admin/config.yaml',
                 'deploy/deerflow-admin/extensions_config.json', '../deer-flow-main/backend/app/gateway/auth_middleware.py'):
        check((ROOT / name).exists(), f'本机前置文件缺失 {name}')
    print(f'{len(files)} 份文档，{links} 个本地引用')
    return phases


def handoff(phases):
    entry = (PLAN / 'README.md').read_text()
    pending = None
    count = 0
    for i, path in enumerate(phases):
        s = path.read_text()
        key = path.name[:3]
        check(f']({path.name})' in entry, f'{key} 入口缺失')
        for step, label in [(-1, '上阶段'), (1, '下阶段')]:
            if 0 <= i + step < len(phases):
                check(f'[{label}]({phases[i+step].name})' in s, f'{key} {label}错误')
        status = re.findall(r'\*\*状态：(待实施|实施中|阻塞|已完成)\*\*', s)
        check(len(status) == 1, f'{key} 状态缺失或重复')
        tasks = re.findall(r'^- \[([ xX])\] \*\*(A\d\d-[A-Z]\d+)\*\*', s, re.M)
        ids = {name for _, name in tasks}
        check(len(tasks) == len(ids) == len(re.findall(r'^- \[.\]', s, re.M))
              and all(name.startswith(key + '-') for name in ids), f'{key} 任务编号异常')
        expected = {f'{key}-{group}{n}' for group, total in zip('GMBFDTH', COUNTS[i])
                    for n in range(1, int(total) + 1)}
        check(ids == expected, f'{key} 任务集合变化 {sorted(ids ^ expected)}')
        check(status[0] != '待实施' or not any(t != ' ' for t,_ in tasks), f'{key} 待实施却已勾选')
        check(not pending or (status[0] == '待实施' and all(t == ' ' for t, _ in tasks)),
              f'{key} 跳过前序 {pending}')
        count += len(tasks)
        records = s.split('### 实施记录')[-1]
        labels = ['日期、输入版本、前序一致性与阻塞', 'J / V / D / X 改动与迁移编号',
                  '命令、运行版本与配置引用', '验收编号、预期、实测、脱敏证据', '数据清理、回退点、下一阶段输入']
        rows = [re.findall(r'^\| ' + re.escape(label) + r' \| ([^|\n]*) \|$', records, re.M) for label in labels]
        check(all(len(r) == 1 for r in rows) and '### 实施记录' in s, f'{key} 交接表缺项或重复')
        values = [r[0].strip() for r in rows]
        if status[0] == '阻塞':
            check(values[0] and '待填' not in values[0], f'{key} 未登记阻塞原因')
        if status[0] == '已完成':
            check(all(t != ' ' for t, _ in tasks) and all(v and '待填' not in v for v in values),
                  f'{key} 标记完成但任务或证据未填齐')
            needed = {v for v in ids if '-T' in v}
            check(needed <= set(re.findall(r'A\d\d-T\d+', values[3])), f'{key} 验收记录缺少完整 T 编号')
        elif not pending:
            pending = f'{key} {status[0]}'
    print(f'{len(phases)} 阶段，{count} 项任务')
    return pending


def config():
    def read(name):
        return json.loads((X / name).read_text(), object_pairs_hook=unique_keys)
    policy = read('mcp-policy.json')
    tools = policy['tools']
    server = 'omni_platform'
    check(policy['default'] == 'deny' and policy['profiles'] ==
          {'platform': {'server':server, 'tools': list(tools)}}, '单一工具目录错误')
    off = read('mcp-extensions.a03.json')['mcpServers']
    on = read('mcp-extensions.example.json')['mcpServers']
    check(set(off) == set(on) == {server} and on[server]['capability']['id'] == server, '安装 ID 错误')
    check(off[server]['enabled'] is False and on[server]['enabled'] is True
          and dict(off[server], enabled=True) == on[server]
          and on[server]['url'] == 'http://python-service:8000/internal/ai/mcp/platform'
          and on[server]['headers_from_context']['on_missing'] == 'deny', '安装配置错误')
    check(on[server]['type'] == 'http' and on[server]['tool_name_prefix'] is True
          and not on[server].get('headers') and on[server]['headers_from_context'] ==
          {'enabled':True,'on_missing':'deny','headers':{'X-AI-Service-Token':'omni_tool_token',
          'X-AI-Request-Id':'omni_request_id'}}, '动态请求头与契约不符')
    packages = list((X/'agents').glob('*.deerflow-agent.json'))
    check(len(packages) == 1, '需要唯一平台智能体')
    package = read('agents/data-governance.deerflow-agent.json')
    a = package['agent']
    check(package['format']=='deerflow.custom-agent' and package['version']==1 and a['model']=='omnifusion'
          and a['knowledge_scope']=={'version':1,'mode':'disabled'} and a['soul'].strip(), 'A03 初始导入包不符')
    binding = (X/'assistant-bindings.example.yml').read_text()
    check(a['name'] == 'data-governance' and re.findall(r'(?m)^ +agent_name: (.+)$',binding) == [a['name']], '绑定错误')
    check(a['memory_enabled'] is True and a['mcp_plugins'] == [server]
          and a['tool_groups'] == a['allowed_subagents'] == [], '记忆或工具配置错误')
    check(sorted(a['skills']) == ['omni-etl','omni-ops','omni-quality','omni-query'], '技能集合错误')
    for skill in a['skills']:
        body = (X/'agents/skills'/skill/'SKILL.md').read_text()
        check(body.startswith('---\nname: ' + skill + '\ndescription: ') and '\n---\n' in body, skill)
    doc = next(PLAN.glob('A04附*.md')).read_text()
    seen = set()
    for line in doc.splitlines():
        if not re.match(r'^\| A\d\d \| .*→', line):
            continue
        stage, names, args, mode, _ = [c.strip() for c in line.strip('|').split('|')]
        name, java = names.split(' → ')
        t = tools[name]
        check(name not in seen and (stage, java) == (t['stage'], t['javaTool']), names)
        seen.add(name)
        params = t['required'] + [v + '?' for v in t['optional']]
        check(args == (' '.join(params) or '—') and mode == {'read':'读','validate':'校验','aggregate':'统计'}[t['mode']], name)
    check(seen == set(tools) and len(seen) == len({v['javaTool'] for v in tools.values()}) == 16, '工具表不完整')
    for stage, total in [('A04',3),('A07',3),('A08',4),('A09',3),('A10',3)]:
        check(sum(t['stage']==stage for t in tools.values())==total, stage+' 工具阶段错误')
    print('单智能体，4 份技能，原生记忆已配置，1 个 MCP 安装项，16 个工具')


if __name__ == '__main__':
    try:
        first = handoff(documents())
        config()
    except (ValueError, KeyError, OSError, StopIteration, TypeError, ET.ParseError) as error:
        raise SystemExit(f'检查失败，请先修复 {error}') from error
    print('首个未完成阶段（需人工或智能体核实交接） ' + (first or '无'))
    if first and '阻塞' in first:
        raise SystemExit(2)
