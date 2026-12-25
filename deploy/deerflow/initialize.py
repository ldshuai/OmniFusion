"""One-time isolated Gateway initialization. The host passes a generated local password over stdin."""
import os,sys,json,subprocess,time,httpx
from pathlib import Path
password=sys.stdin.readline().strip()
if not password:raise SystemExit("Missing generated admin password")
from prepare import prepare
prepare()
proc=subprocess.Popen([sys.executable,'-m','uvicorn','app.gateway.app:app','--host','127.0.0.1','--port','8001','--no-access-log'],stdout=sys.stderr)
try:
 with httpx.Client(base_url='http://127.0.0.1:8001',timeout=30,trust_env=False) as c:
  for _ in range(120):
   if proc.poll() is not None:raise SystemExit("Gateway exited")
   try:
    if c.get('/health/ready').is_success:break
   except httpx.HTTPError:pass
   time.sleep(1)
  else:raise SystemExit('Gateway not ready')
  auth='/api/v1/auth/'
  email='admin@omnifusion.example.com'
  if c.get(auth+'setup-status').raise_for_status().json()['needs_setup']:
   c.post(auth+'initialize',json=dict(email=email,password=password)).raise_for_status()
  else:
   c.post(auth+'login/local',data=dict(username=email,password=password)).raise_for_status()
  c.headers['X-CSRF-Token']=c.cookies['csrf_token']
  owner=c.get(auth+'me').raise_for_status().json()['id']
  print('OMNI_OWNER='+owner,flush=True)
  agent=json.loads(Path('/opt/agent.json').read_text())
  r=c.post('/api/agents/import',json=agent)
  if r.status_code!=409:r.raise_for_status()
  c.get('/api/agents/data-governance').raise_for_status()
  agent['agent'].update(name='data-governance-private',display_name='数据治理助手（无长期记忆）',memory_enabled=False)
  r=c.post('/api/agents/import',json=agent)
  if r.status_code!=409:r.raise_for_status()
  private=c.get('/api/agents/data-governance-private').raise_for_status().json()
  if r.status_code!=409 and private.get('memory_enabled') is True:raise SystemExit('Private agent must have memory disabled')
  prepare(owner)
  pat=c.post(auth+'pats',json={'name':'OmniFusion gateway','scopes':['threads:read','threads:write','threads:delete','runs:create','runs:read','runs:cancel','agents:read'],'expires_in_days':365}).raise_for_status().json()
  print('OMNI_TOKEN='+pat['token'],flush=True)
finally:
 proc.terminate()
 proc.wait(timeout=30)
