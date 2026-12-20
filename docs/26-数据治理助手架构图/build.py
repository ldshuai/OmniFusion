from pathlib import Path
import json,html,math
base=Path(__file__).resolve().parent
data=json.loads((base/'diagrams.json').read_text(encoding='utf8'))
esc=html.escape
def txt(x,y,t,size=20,color='#132e49',weight=500,anchor='middle'):
 return f'<text x="{x}" y="{y}" font-size="{size}" font-weight="{weight}" fill="{color}" text-anchor="{anchor}">{esc(t)}</text>'
def rect(x,y,w,h,c,b='none',r=10):return f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{r}" fill="{c}" stroke="{b}"/>'
def line(x,y,a,b,dotted=False):
 return f'<path d="M{x} {y} L{a} {b}" fill="none" stroke="#577692" stroke-width="2" '+('stroke-dasharray="5 6"/>' if dotted else 'marker-end="url(#arr)"/>')
def graph(i,title,sub,nodes,extra):
 key=f'S{i:02}'
 chunks=[f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1240 760" width="1240" height="760" font-family="Microsoft YaHei, Noto Sans CJK SC, sans-serif" role="img" aria-label="{title}"><title>{title}</title><defs><marker id="arr" markerWidth="8" markerHeight="8" refX="7" refY="3" orient="auto" markerUnits="strokeWidth"><path d="M0 0 L7 3 L0 6Z" fill="#577692"/></marker></defs>',rect(0,0,1240,760,'#f5f8fc',r=0),rect(0,0,1240,9,'#00796c',r=0),txt(54,56,'OMNIFUSION     /     '+key,17,'#08776c',700,'start'),txt(52,107,title,35,'#132e49',700,'start'),txt(1185,101,sub,20,'#425e79',500,'end')]
 add=chunks.append
 if '>' in extra:
  steps=extra.split(';');cols=[118+j*251 for j in range(5)]
  for x,h in zip(cols,nodes.split(',')):
   add(rect(x-96,143,192,47,'#163c59'));add(txt(x,174,h,19,'white',700));add(line(x,191,x,699,True))
  for j,s in enumerate(steps):
   pair,label=s.split(' ',1);u,v=map(int,pair.split('>'));x,a=cols[u],cols[v]
   y=238+j*445/(len(steps)-1)
   if u==v:
    add(line(x,y,x+107,y));add(line(x+107,y+7,x,y+7));a=x+107
   else:add(line(x,y,a,y))
   pos=(x+a)/2;w=17*len(label)+53
   add(rect(pos-w/2,y-29,w,25,'#f5f8fc'))
   add(txt(pos,y-10,str(j+1).zfill(2)+'  '+label,16,'#234d6b',600))
  add(txt(55,731,'顺序按本场景展示，实际调用以运行回执为准。',17,'#45637e',400,'start'))
 else:
  xy=[(55,187),(468,187),(881,187),(881,444),(468,444),(55,444)]
  edges=[(0,1),(1,2),(2,3),(3,4),(4,5)]
  if i==2:edges=[(0,1),(1,2),(2,3),(3,2),(4,3),(2,5)]
  if i==6:edges=[(0,1),(1,2),(1,3),(1,4),(1,5)]
  if i==7:
   edges=[(0,3),(1,3),(2,3),(3,4),(3,5)]
   xy[3],xy[4]=xy[4],xy[3]
  if i==9:edges+=[(5,0),(4,1)]
  if i==12:edges=[(0,1),(1,2),(2,3),(2,4),(4,5),(5,1)]
  for u,v in edges:
   x,y=xy[u];a,b=xy[v];dx=a-x;dy=b-y
   if i==2 and u==2 and v==5:
    add('<path d="M940 328 V388 H219 V444" fill="none" stroke="#577692" stroke-width="2" marker-end="url(#arr)"/>');continue
   if dy and dx:
    add(line(x+152+(89 if dx>0 else -89),y+(141 if dy>0 else 0),a+152+(-89 if dx>0 else 89),b+(0 if dy>0 else 141)))
   elif dy:
    off=188 if i==2 and dy<0 else 152
    add(line(x+off,y+(141 if dy>0 else 0),a+off,b+(0 if dy>0 else 141)))
   else:add(line(x+(304 if dx>0 else 0),y+71,a+(0 if dx>0 else 304),b+71))
  for j,(row,(x,y)) in enumerate(zip(nodes.split(';'),xy)):
   h,t=row.split(',');color=['#215883','#00786a','#65539b'][j//2]
   add(rect(x,y,304,141,'#fff','#cbdbe7',15));add(rect(x+20,y+18,46,6,color,r=3))
   add(txt(x+20,y+67,h,23,color,700,'start'));add(txt(x+20,y+108,t,17,'#395470',500,'start'))
  add(rect(55,652,1130,66,'#e1f0ee'));add(txt(78,693,extra,18,'#155853',600,'start'))
 add('</svg>');return ''.join(chunks)
nav=[];pages=[]
for i,row in enumerate(data,1):
 key=f'S{i:02}';svg=graph(i,*row);(base/(key+'.svg')).write_text(svg,encoding='utf8')
 nav.append(f'<a href="#{key}">{key}　{row[0]}</a>');pages.append(f'<article id="{key}">{svg}<a href="{key}.svg">查看独立 SVG</a> · <a href="#top">回目录</a></article>')
(base/'index.html').write_text("""<!doctype html><html lang="zh"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>OmniFusion · 治理助手架构图</title><style>body{background:#edf2f6;font:16px/1.6 "Microsoft YaHei",sans-serif;color:#153552;max-width:1200px;margin:auto;padding:24px}nav{display:grid;grid-template-columns:repeat(auto-fit,minmax(260px,1fr));gap:9px}a{color:#006957;text-decoration:none;padding:6px}a:hover{text-decoration:underline}article{background:white;padding:12px;border-radius:14px;margin:28px 0;break-inside:avoid}svg{width:100%;height:auto} @media print{nav,h1,article a{display:none}article{break-after:page}}</style><body id="top"><h1>OmniFusion · 数据治理助手</h1><nav>"""+''.join(nav)+'</nav>'+''.join(pages)+'</body></html>',encoding='utf8')
