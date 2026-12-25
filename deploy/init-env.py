"""Generate local credentials once. Never print secret values."""
from pathlib import Path
import argparse,secrets,ipaddress
p=Path(__file__).resolve().parent
ap=argparse.ArgumentParser()
ap.add_argument('--ip',required=True,type=ipaddress.IPv4Address)
ip=ap.parse_args().ip
if not ip.is_private or ip.is_loopback or ip.is_unspecified:ap.error('Use a private LAN IPv4 address')
lines=[]
for line in (p/'.env.example').read_text().splitlines():
 k,sep,v=line.partition('=')
 if k=='LAN_IP':v=str(ip)
 elif k=='GIS_RUNNER_TOKEN':v=secrets.token_hex(32)
 elif k=='DF_CREDENTIALS_KEY':v=secrets.token_urlsafe(32)+'='
 elif k=='DC_SM4_KEY':v=secrets.token_hex(16)
 elif sep and not v and k not in ('DF_OWNER_USER_ID','DEEPSEEK_API_KEY','OMNI_AI_GATEWAY_AUTH_TOKEN','GIS_WORK_HOST_ROOT','GIS_READ_ONLY_DATASOURCE_IDS'):v=secrets.token_hex(24)
 lines.append(k+sep+v)
# Compose resolves dockerfile relative to the sibling DeerFlow build context.
lines.append(f"GATEWAY_DOCKERFILE=../{p.parent.name}/deploy/deerflow/Gateway.Dockerfile")
with (p/'.env').open('x',encoding='utf8',newline='\n') as f:f.write('\n'.join(lines)+'\n')
