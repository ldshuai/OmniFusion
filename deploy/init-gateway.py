"""Run once after compose build, before publishing the Gateway to the LAN."""
from pathlib import Path
import secrets,subprocess,os
os.chdir(Path(__file__).resolve().parent)
p=Path('.env')
def env():return dict(l.split('=',1) for l in p.read_text(encoding='utf8').splitlines() if l and not l.startswith('#') and '=' in l)
if env().get('OMNI_AI_GATEWAY_AUTH_TOKEN'):raise SystemExit('Already configured. No changes.')
if not env().get('DF_ADMIN_PASSWORD'):
 with p.open('a',encoding='utf8') as f:f.write('\nDF_ADMIN_PASSWORD='+secrets.token_urlsafe(30)+'Aa1!\n')
res=subprocess.run(['docker','compose','--profile','ai','run','--rm','--no-deps','-T','deerflow-gateway','python','/opt/initialize.py'],input=env()['DF_ADMIN_PASSWORD']+'\n',stdout=subprocess.PIPE,encoding='utf8',errors='replace',check=True)
token=next(l.partition('=')[2] for l in res.stdout.splitlines() if l.startswith('OMNI_TOKEN='))
if not token:raise SystemExit('Failed to create gateway token')
from uuid import UUID
owner=str(UUID(next(l.split('=',1)[1] for l in res.stdout.splitlines() if l.startswith('OMNI_OWNER='))))
lines=p.read_text(encoding='utf8').splitlines()
lines=[l for l in lines if not l.startswith('DF_OWNER_USER_ID=')]+['DF_OWNER_USER_ID='+owner]
assert lines.count('OMNI_AI_GATEWAY_AUTH_TOKEN=')==1
p.write_text('\n'.join(('OMNI_AI_GATEWAY_AUTH_TOKEN='+token if l=='OMNI_AI_GATEWAY_AUTH_TOKEN=' else l) for l in lines)+'\n',encoding='utf8')
print('Gateway initialized. Local settings saved.')
