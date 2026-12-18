// 在本目录运行 node build.mjs。图中所有坐标使用 1440 × 920 的画板。
import {writeFileSync as save} from 'node:fs'
const pages=[],ink='#132e43',mid='#49647a',blue='#205fa8',teal='#00756e',gold='#995006',violet='#6842a2'
let a,meta
const esc=s=>s.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;')
const rect=(x,y,w,h,fill='#fff',r=10,stroke='none',dash='')=>a+=`<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="${r}" fill="${fill}" stroke="${stroke}" stroke-width="1.5" stroke-dasharray="${dash||'none'}"/>`
const txt=(x,y,s,size=20,c=ink,weight=500,anchor='middle')=>a+=`<text x="${x}" y="${y}" text-anchor="${anchor}" fill="${c}" font-size="${size}" font-weight="${weight}">${esc(s)}</text>`
const path=(d,c=mid,dash=false,arrow=true)=>a+=`<path d="${d}" fill="none" stroke="${c}" stroke-width="2" stroke-linejoin="round" ${dash?'stroke-dasharray="7 5"':''} ${arrow?'marker-end="url(#m'+c.slice(1)+')"':''}/>`
function start(id,title,stage,sub){
meta={id,title,stage,sub}
a=`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1440 920" width="1440" height="920" font-family="Noto Sans CJK SC, Microsoft YaHei, sans-serif"><title>${title}</title><defs>`+[mid,blue,teal,gold,violet].map(c=>`<marker id="m${c.slice(1)}" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto"><path fill="${c}" d="M0 0L8 4L0 8Z"/></marker>`).join('')+'</defs>'
rect(0,0,1440,920,'#fff',0);rect(44,32,65,31,ink,6);txt(76,54,id,17,'white',700)
txt(125,55,'OMNIFUSION    /    '+({'S':'时序图','D':'数据流图','P':'进程视图'})[id[0]],18,teal,700,'start')
txt(1396,55,'目标设计     ·     '+stage,18,mid,500,'end')
txt(44,108,title,34,ink,700,'start');txt(44,146,sub,20,mid,400,'start')
}
function end(note){
rect(44,857,1352,45,'#edf5f7',8);txt(63,886,note,18,ink,500,'start')
a+='</svg>';pages.push({...meta,note,svg:a});save(meta.id+'.svg',a)
}
function seq(id,title,stage,sub,actors,events,note){
start(id,title,stage,sub)
const xs=actors.map((_,i)=>147+1146*i/(actors.length-1))
actors.forEach((v,i)=>{
const x=xs[i],c=[ink,blue,teal,violet,gold][i]
rect(x-103,176,206,55,c,9);txt(x,211,v,20,'white',700);path('M'+x+' 231V840','#819bad',true,false)
})
let n=0
events.forEach((e,i)=>{
let y=254+i*568/(events.length-1)
if(typeof e==='string'){rect(44,y-19,1352,34,'#eef3f8',6);txt(62,y+5,e,17,blue,700,'start');return}
let [u,v,label,kind='']=e,x=xs[u],z=xs[v],c=kind==='ok'?gold:kind==='ret'?teal:blue
path('M'+x+' '+(y+10)+'H'+z,c,kind==='ret')
const len=Array.from(label).reduce((k,j)=>k+(j.charCodeAt(0)>255?18:10),0)
const m=(x+z)/2
rect(m-len/2-23,y-16,len+46,24,'#fff',4)
txt(m,y+2,String(++n).padStart(2,'0')+'  '+label,17,c,600)
})
end(note)
}
seq('S1','JSON 导入、配置绑定与个人线程','A01–A03','维护者在 2026 独立登录。业务用户只在 18080 登录，后端复用同一 admin。',['维护者','DeerFlow 管理端','Gateway','OmniFusion Java','业务用户 / Vue'],[
'准备导入   ·   A02 核实共享 admin 与业务用户的会话边界',
[0,1,'登录并选取 JSON'],[1,2,'导入一个智能体'],[2,1,'返回实际智能体名','ret'],[0,3,'配置 agent_name，重启后端'],
'首用或续聊   ·   同一 admin 与智能体，按业务用户和标签页续聊',
[4,3,'个人登录，进入业务页'],[3,2,'以 admin 核对定义'],[2,3,'返回定义状态','ret'],[3,2,'按已核验映射恢复线程'],[2,3,'返回线程归属','ret'],[3,4,'会话凭据与可用助手','ret'],
'保护条件   ·   停用、越权、非受管同名冲突或绑定不匹配时，阻断本次请求',
[3,4,'返回原因与可用操作','ret']
],'切页不切换线程。更换实际智能体时，沿用原生记忆作用域规则，不自动迁移。')
seq('S2','一轮业务提问如何进入模型','A04–A06','从用户点击发送到页面收到候选结果。中间的取证步骤按需发生，允许模型直接回答或追问。',['业务用户','Vue 侧栏','Java 接入与工具','DeerFlow Gateway','外部模型'],[
[0,1,'提问并引用当前选区'],[1,2,'冻结快照，提交问题与版本'],[2,3,'鉴权并绑定线程、快照引用'],
'按需循环   ·   加载共享记忆、近期上下文与适用 Skills，临时注入本轮页面摘要',
[3,4,'出口复核后的载荷'],[4,3,'查询建议或候选回答','ret'],[3,2,'调用受限工具或检索适配'],[2,3,'脱敏事实与来源版本','ret'],[3,4,'按需补充已核验证据'],[4,3,'结论及结构化建议','ret'],
'返回   ·   运行中可连续发送进度，结果须经服务端校验',
[3,2,'真实运行事件与来源','ret'],[2,1,'SSE · 进度、结果、终态','ret'],[1,0,'展示依据与可选动作','ret']
],'用户取消或失权后停止后续调用。流中断不重放写动作，页面版本变化后旧结果只供查看。')
seq('S3','共享自动记忆与跨页草稿','A04 · A05 · A11','同一智能体按授权组合业务能力。切页不断流，原生自动记忆可影响其他用户的独立对话。',['业务用户','Vue 全局侧栏','Java 业务服务','平台智能体','DeerMem'],[
'质量页发问   ·   角色权限由 Java 实时核验，模型可按需跨域取证',
[0,1,'追查失败并拟定整编修改'],[1,2,'提交当前快照'],[2,3,'绑定本人线程和短期授权'],[3,4,'读取共享记忆'],[4,3,'原生注入','ret'],[3,2,'查询质量与上游实例'],[2,3,'授权证据与画布引用','ret'],[3,2,'返回候选图差异'],[2,1,'侧栏预览与草稿引用','ret'],
'打开目标画布   ·   自动带入预览，保留已有编辑与同一段对话',
[0,1,'打开画布'],[1,2,'按目标取回草稿'],[2,1,'核对版本并展示差异','ret'],[0,1,'确认应用到画布','ok'],[1,2,'复核权限和基线','ok'],[2,1,'允许应用至未保存图','ret'],[3,4,'原生异步提取与更新']
],'自动记忆由 DeerFlow 自主决定，与业务确认无关。其他用户不能直接打开本线程，但可能从回答中获知其内容。')
const actors=['业务用户','OmniFusion Vue','Java 业务服务','DeerFlow 助手','本地业务数据']
seq('S4','整编 · 生成每日有效观测流程','A07 · E01','“每个站点每天保留最后一条有效观测。” 用户描述目标，画布展示候选变更。',actors,[
[0,1,'提出业务目标'],[1,2,'提交未保存画布及版本'],[2,3,'传递目标和局部图摘要'],[3,2,'请求字段、标准及算子'],[2,4,'读取授权结构与可用定义'],[4,2,'返回元数据','ret'],[2,3,'脱敏事实与能力限制','ret'],
'示例语义   ·   先排除无效观测，再按站点和业务日选取最新记录；同一时刻用已确认的稳定键',
[3,2,'提出节点与连线变化'],[2,1,'校验候选图，返回差异','ret'],[1,0,'侧栏预览，带入画布','ret'],[0,1,'确认应用到未保存画布','ok'],[1,2,'单独确认后请求预览','ok'],[2,1,'返回预览结果与版本','ret']
],'版本冲突时保留用户编辑。应用候选图可撤销，保存与正式执行均需另行确认。')
seq('S5','质量 · 拟定交付前检查方案','A08 · Q01','“这张表明天要交付，帮我看看能不能用。” 助手根据有效画像与标准提出方案。',actors,[
[0,1,'选择数据表并提问'],[1,2,'提交表与画像引用'],[2,3,'授权摘要与交付目标'],[3,2,'核对字段画像、已有规则'],[2,4,'读取规则与可用范围'],[2,3,'可复用规则及缺项','ret'],[3,2,'结合已发布标准拟定方案'],[2,1,'校验类型、权重及阈值','ret'],[1,0,'预览后带入新方案表单','ret'],
'确认边界   ·   缺项需补全，修改后重算预览。用户明确确认新规则与新方案的范围',
[0,1,'确认保存为新方案','ok'],[1,2,'提交最终内容与基线','ok'],[2,4,'复核后幂等保存','ok'],[4,2,'实际方案 ID','ret'],[2,1,'刷新方案列表','ret']
],'方案已保存不代表数据已通过检查。执行、调度、整改和通知均未获本次确认授权。')
seq('S6','问数 · 按地区统计不重复的站点','A09 · D02','“每个地区到底有多少个站点？” 业务服务执行完整聚合，模型负责解释口径。',actors,[
[0,1,'提问并保留当前筛选'],[1,2,'产品引用、维度与条件'],[2,3,'已授权的产品上下文'],[3,2,'查询指标和允许的维度'],[2,3,'站点键与空值规则','ret'],[3,2,'提交单产品聚合意图'],
'统计边界   ·   重验产品发布状态、角色、应用授权、字段与筛选，在分页之前完成统计',
[2,4,'按地区去重计数'],[4,2,'分组统计结果','ret'],[2,3,'抑制小组后的聚合证据','ret'],[3,2,'解释口径及限制','ret'],[2,1,'同一份数据驱动表和图','ret'],[1,0,'显示数量、单位及来源','ret']
],'验收样例中东区 E1、E1、E2 得 2，西区 W1、W2、W3 得 3。撤销授权后禁止再次查询。')
seq('S7','运维 · 对比昨日成功与今日失败','A10 · O02','“昨天还好好的，今天怎么失败了？” 对比实际运行证据，不用当前画布推测历史版本。',actors,[
[0,1,'选中失败实例追问'],[1,2,'实例引用与业务时区'],[2,3,'当前运行摘要'],[3,2,'请求同任务可比基准'],[2,4,'检索昨日成功实例与快照'],[4,2,'实例、节点及版本证据','ret'],
'有基准   ·   Java 比对配置、输入输出和失败节点；证据缺失时跳到下方分支',
[2,3,'已脱敏的差异和限制','ret'],[3,2,'区分已证事实与原因假设','ret'],[2,1,'返回定位引用与排查建议','ret'],[1,0,'双列显示实例差异','ret'],
'无可比基准   ·   只保留单次诊断，明确无法完成昨日对比',
[2,1,'返回证据缺口和可用信息','ret']
],'无法对应节点时不在新画布中强行定位。模型没有任务重跑权限。')
function node(x,y,w,h,title,sub,c=blue,fill='#fff'){
rect(x,y,w,h,fill,10,c);rect(x+1,y+13,5,h-26,c,2)
txt(x+w/2,y+h/2-5,title,title.length>21?17:21,c,700)
txt(x+w/2,y+h/2+24,sub,16,mid)
}
function line(d,x,y,label,c=mid,dash=false){
path(d,c,dash)
let w=Array.from(label).reduce((n,k)=>n+(k.charCodeAt(0)>255?17:10),14)
rect(x-w/2,y-15,w,24,'#fff',4)
txt(x,y+3,label,16,c,600)
}
function area(x,y,w,h,label,c,fill){
rect(x,y,w,h,fill,14,c,'5 5');txt(x+18,y+30,label,17,c,700,'start')
}
start('D1','业务数据流与外部模型边界','A03–A11','箭头标示传递的数据。内部凭据、完整画布、原始明细和日志只留在平台侧。')
area(40,178,1026,650,'本机   /   已登录用户与授权服务',teal,'#f4fafa')
area(1096,178,304,650,'平台外   /   受限推理',gold,'#fffbf4')
node(72,252,236,96,'用户与业务页面','选区 · 版本 · 未保存编辑')
node(426,252,246,96,'01   接入与校验','Java · 角色及对象权限',teal)
node(793,252,237,96,'02   快照与工具','限时引用 · 执行时重验',teal)
node(793,506,237,96,'03   业务事实','源库 · 实例 · PostgreSQL',teal)
node(426,506,246,96,'04   智能体运行','注入摘要 · 工具选择',violet)
node(72,506,236,96,'05   运行上下文','独立线程 · 全员自动记忆',violet)
node(426,709,246,85,'06   出口复核','脱敏 · 预算 · 允许范围',gold)
node(1122,511,252,96,'外部 LLM','推理与结构化建议',gold)
line('M308 270H426',367,252,'问题与快照',blue)
line('M426 329H308',367,355,'SSE 结果',teal)
line('M672 300H793',732,282,'快照绑定',teal)
line('M489 348V506',489,397,'目标与本轮摘要',blue)
line('M613 506V348',613,454,'建议与证据',violet)
line('M672 531H735V332H793',735,414,'工具参数',violet)
line('M865 348V506',865,395,'授权查询',teal)
line('M973 506V348',973,463,'本地结果',teal)
line('M810 348V372H772V575H672',731,603,'脱敏事实',teal)
line('M308 531H426',367,513,'记忆与历史',violet)
line('M426 577H308',367,604,'会话状态',violet)
line('M550 602V709',550,657,'本轮上下文',gold)
line('M672 750H1248V607',912,730,'筛选后问题、授权摘要与聚合证据',gold)
line('M1122 558H1082V666H630V602',853,649,'候选回答 / 工具请求',violet,true)
txt(1248,300,'禁止传出',20,gold,700)
;['业务凭据与连接配置','原始日志与异常行','完整脚本与原始文档','未经筛查的历史消息'].forEach((s,i)=>txt(1248,340+i*31,s,17,mid))
txt(193,710,'确认后的业务写入',18,blue,700);txt(193,744,'由原页面走 Java 业务接口',17,mid);txt(193,773,'与模型调用分离',17,mid)
end('Java 在每次取数、应用或写入时校验权限。LLM 的工具请求和页面建议不能作为业务授权。')
start('D2','知识发布、检索与引用撤回','A06 · A11','原文由本机保存。仅授权的已发布摘要可进入模型，用户打开来源时再次鉴权。')
area(44,181,1352,177,'管理入口   /   维护者独立登录',violet,'#f8f6fc')
node(78,234,300,93,'DeerFlow 知识中心','导入 · 分类 · 编辑摘要',violet)
node(551,234,316,93,'知识管理与平台扩展','管理权限 · 空间 · 发布版本',violet)
node(1040,234,316,93,'管理 Provider → Java','草稿 / 发布 / 撤回',teal)
line('M378 280H551',465,260,'原文与候选摘要',violet)
line('M867 280H1040',954,260,'发布或撤回',violet)
node(1040,467,316,94,'本机 PostgreSQL','文档、版本、片段与角色索引',teal,'#eef9f7')
line('M1198 327V467',1198,405,'原文与可外发摘要分开保存',teal)
node(551,467,316,94,'检索 Provider → Java','角色 ∩ 空间 ∩ 本轮 ∩ 已发布',teal)
node(78,467,300,94,'当前自定义智能体','knowledge_search',blue)
line('M378 484H551',464,463,'问题与范围',blue)
line('M551 544H378',464,572,'命中与来源',teal)
line('M867 484H1040',954,463,'授权后关键词检索',teal)
line('M1040 544H867',954,572,'获准片段',teal)
node(78,705,300,96,'模型出口','仅发已批准的脱敏摘要',gold)
node(551,705,316,96,'OmniFusion 侧栏','文档、章节与版本',blue)
node(1040,705,316,96,'Java 来源查看接口','按本人权限重新读取原文',teal)
line('M203 561V705',203,636,'参考摘要',gold)
line('M322 561V607H707V705',522,633,'经 Java 返回引用标识',blue)
line('M867 724H1040',954,704,'查看引用',blue)
line('M1040 781H867',954,811,'授权视图',teal)
line('M1200 705V561',1200,636,'来源 ID 与版本',teal)
end('撤回阻止后续检索和旧链接访问，不会清除已经进入全员自动记忆的内容。')
start('P1','单机部署与进程调用关系','A00–A11','蓝色为业务入口，紫色为维护入口，绿色为共用运行服务。虚线框表示部署范围。')
area(44,182,1092,652,'本机 Docker Compose   /   现有容器承载目标能力',teal,'#f4fafa')
node(72,247,270,92,'dc-web · Nginx','业务浏览器 → 18080 → 80')
node(466,247,271,92,'dc-core · Java','8080  /  本机 18081',blue)
node(852,247,255,92,'dc-postgres','业务数据与治理知识',teal)
line('M342 293H466',404,276,'API / SSE',blue)
line('M737 293H852',795,276,'JDBC',teal)
node(72,460,270,96,'dc-deerflow-admin-nginx','维护者 → 127.0.0.1:2026',violet)
node(72,681,270,106,'管理端 Next.js','dc-deerflow-admin-frontend',violet)
node(466,460,271,96,'dc-deerflow-gateway','内部 8001 · 单 worker',teal)
node(852,460,255,96,'本机挂载目录','技能 · 配置 · 共享记忆',teal)
line('M342 506H466',404,485,'管理 API',violet)
line('M204 556V681',204,618,'页面 / 登录 · 3000',violet)
line('M342 727H399V540H466',399,630,'内部 API',violet)
line('M523 339V460',523,382,'运行 / SSE',blue)
line('M682 460V339',682,421,'经 MCP 回调',teal)
line('M737 508H852',794,487,'读写',teal)
node(1180,460,222,96,'外部模型','HTTPS · 受限出口',gold)
line('M737 546H782V600H1294V556',1003,626,'脱敏请求与模型响应',gold)
node(852,681,255,106,'业务执行服务','Python MCP · Flink · MinIO',blue)
line('M721 339V364H1120V737H1107',925,394,'既有执行与文件接口',blue)
rect(462,684,283,100,'#fff6e7',10,'#c5812e','6 5')
txt(604,721,'按需启动 · 默认停止',19,gold,700);txt(604,756,'dc-kafka / dc-elasticsearch',17,mid)
txt(1290,261,'部署边界',20,gold,700)
;['一套本机环境','一个平台智能体','一个 Gateway','无额外协调进程'].forEach((s,i)=>txt(1290,300+32*i,s,17,mid))
end('业务与管理入口共用 Gateway。知识 Provider 通过 Java 受限接口访问 PostgreSQL，模型不直连业务库。')
start('P2','运行时进程协作与并发隔离','A03–A05 · A11','每列是同一轮请求的处理阶段。两个标签页可以使用同一助手，分别持有独立的对话线程。')
const cols=[247,548,849,1150]
;['01   进入','02   运行','03   回传','04   收尾'].forEach((s,i)=>txt(cols[i]+110,203,s,19,mid,700))
;[
['Vue 标签页',blue,'#f2f7fd',['提问与选区','标签页 A ≠ 标签页 B'],['绑定本次请求','助手、对象与页面版本'],['消费 SSE','按请求和序号去重'],['展示结果','旧版本只读，切换撤销确认']],
['Java 服务',teal,'#eff9f7',['核验身份与角色','用户 × 标签页 × 助手'],['取得独立线程','同键并发创建去重'],['筛查并转发','上游运行 ID 对应本次请求'],['结束请求','清空时先撤销会话可见性']],
['Gateway',violet,'#f7f4fc',['复用 admin 账号','按实际智能体名加载'],['runs/stream','按需调用模型与受限工具'],['输出运行事件','进度、证据与终态'],['保留线程状态','远端清理失败由平台重试']]
].forEach(([s,c,f,...cells],i)=>{
let y=224+i*168
rect(44,y,1352,144,f,12);txt(136,y+79,s,21,c,700)
cells.forEach(([t,b],j)=>{node(cols[j],y+26,220,92,t,b,c);if(j<3)path('M'+(cols[j]+220)+' '+(y+72)+'h81',c)})
})
path('M357 342V418',blue);path('M357 510V586',teal)
path('M959 586V510',violet,true);path('M959 418V342',teal,true)
rect(44,730,1352,99,'#fff6e7')
txt(73,768,'异常退出',21,gold,700,'start')
txt(211,768,'取消或超时 → Java 核验归属并请求终止 → 核对远端终态 → 丢弃迟到动作，显式取消后不续跑。',19,ink,500,'start')
txt(211,802,'断线后核对原运行，不重复提交。业务切页不影响会话。切换账号后，原线程事件不能写入新线程。',18,mid,500,'start')
end('同标签页刷新可续聊，复制标签页另建会话。线程仅指 DeerFlow 对话状态，平台智能体复用同一 admin 的自动记忆。')
const groups=['时序图','数据流图','进程视图']
let md='# OmniFusion × DeerFlow 数据治理助手架构图\n\n[打开离线图册](index.html) · [分阶段实施方案](../25-数据治理智能体分阶段实施方案/README.md)\n\n对应 23 号概要设计、24 号交互设计及 25 号实施范围。图示为目标架构，四个代表场景各一条，未包含其余候选场景。时序图中蓝色为调用，绿色虚线为返回，橙色表示用户决定，灰条标记条件或分支。\n\n'
let nav='',slides=''
for(const {id,title,stage,svg,sub} of pages){
if(['S1','D1','P1'].includes(id)){
let g=groups['SDP'.indexOf(id[0])]
md+='## '+g+'\n\n';nav+='<h3>'+g+'</h3>'
}
md+='### ['+id+'　'+title+']('+id+'.svg) · '+stage+'\n\n!['+title+']('+id+'.svg)\n\n'
nav+='<a href="#'+id+'"><b>'+id+'</b>'+title+'</a>'
slides+='<img id="'+id+'" alt="'+title+'。'+sub+'" src="data:image/svg+xml;base64,'+Buffer.from(svg).toString('base64')+'">'
}
save('README.md',md+'## 维护\n\n修改 [build.mjs](build.mjs) 后在本目录运行 `node build.mjs`，同步生成 SVG、离线图册和本文。无需安装依赖。\n')
save('index.html',`<!DOCTYPE html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>数据治理助手 · 架构图册</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#edf2f6;color:#132e43;font:15px system-ui,sans-serif}nav{background:white;width:296px;position:fixed;inset:0 auto 0 0;overflow:auto;padding:24px 14px}header{padding:0 10px;font-size:21px;font-weight:bold}small,h3{color:#00756e;font-size:13px;letter-spacing:1px}h3{margin:22px 10px 6px}a{display:flex;align-items:baseline;color:#29445b;padding:9px;border-radius:6px;text-decoration:none;font-size:14px}b{margin-right:10px}a:hover,button:hover{background:#ecf5fa}a.on{background:#12344b;color:white}main{margin-left:296px;padding:18px}section{display:flex;gap:8px;align-items:center;margin-bottom:15px;flex-wrap:wrap}span{margin-right:auto}button{border:1px solid #d1dde5;background:white;padding:7px 13px;border-radius:6px;cursor:pointer}article{overflow:auto}img{display:none;width:100%}img.on{display:block}.zoom img{min-width:1440px}footer{color:#49647a;font-size:13px;padding-top:16px}
@media(max-width:850px){nav{position:relative;width:auto;max-height:27vh}main{margin:0;padding:9px}}
@page{size:A4 landscape;margin:8mm}
@media print{nav,section,footer{display:none}main{margin:0;padding:0}article{overflow:visible}img,.zoom img{display:block;min-width:0;break-inside:avoid;break-after:page}img:last-child{break-after:auto}}
</style><nav><header><small>OMNIFUSION × DEERFLOW</small><br>数据治理助手 · 目标设计</header>${nav}</nav>
<main><section><span></span><button onclick="move(-1)">上一张</button><button onclick="move(1)">下一张</button><button onclick="document.body.classList.toggle('zoom')">原尺寸 / 适宽</button><button onclick="print()">打印全部</button></section><article>${slides}</article><footer>时序图中蓝色为调用，绿色虚线为返回，橙色为用户决定。使用 ← → 翻页。</footer></main>
<script>const imgs=[...document.images],links=[...document.links];let i
function show(){i=Math.max(0,imgs.findIndex(x=>'#'+x.id===location.hash));imgs.forEach((x,k)=>{x.classList.toggle('on',k===i);links[k].classList.toggle('on',k===i)});document.querySelector('span').textContent='图 '+(i+1)+' / '+imgs.length;document.querySelector('article').scrollLeft=0;links[i].parentElement.scrollTop=Math.max(0,links[i].offsetTop-links[i].parentElement.clientHeight/2)}
function move(n){location.hash=imgs[(i+n+imgs.length)%imgs.length].id}
onhashchange=show;onkeydown=e=>{if(e.key==='ArrowRight')move(1);if(e.key==='ArrowLeft')move(-1)};show()</script></html>`)
