# 第三阶段验证记录

[实施方案 §4](../../29-GIS数据处理沙箱分阶段实施方案.md) · [Linux 部署](../../../deploy/deerflow/GIS.md) · [MCP 契约](../../../backend-core/src/main/resources/mcp/mcp-tools.json)

## 复现

仓库根目录执行。Java 17，Maven，独立测试用 PostgreSQL 17。GIS_TEST_JDBC_URL 指向测试库，GIS_TEST_PASSWORD 为该测试实例 postgres 用户的密码。每个数据库测试创建随机 schema，加载 V19 与 V27，结束后删除该 schema。没有设置 URL 时数据库测试自动跳过。

```bash
mvn -f backend-core/pom.xml test -Dtest='Gis*Test,GovernanceMcpControllerTest,ConversationStreamParserTest'
python3 -m unittest discover -s deploy/deerflow/gis_runner/tests
docker build --build-context gateway=docker-image://local/omni-gateway:73779ef \
  -t gis-phase3-verify:local -f deploy/deerflow/GisRunner.Dockerfile deploy/deerflow
export GIS_RUNNER_IMAGE=gis-phase3-verify:local TEST_GATEWAY_IMAGE=local/omni-gateway:73779ef TEST_CORE_IMAGE=local/omni-core:cv28
GIS_TEST_DELAY=900 bash deploy/deerflow/gis_runner/tests/verify-linux.sh --jobs
```

## 验证范围

Java 侧使用真实 PostgreSQL 行锁、事务、文件目录和 MinIO SDK 签名，模拟 Runner、身份服务和模型网关。Docker 侧使用独立目录、真实 Runner 与 AIO，回调接收端和清单由测试程序提供。没有切换业务卷、调用真实模型或写入业务数据库。

| 编号 | 结果 |
| --- | --- |
| GIS-01 | 模拟截止前成功，原运行保存一条助手消息，未创建续跑。测试调用发布替身一次。未按真实 5 秒计时。 |
| GIS-02 | 固定时钟配合 PostgreSQL 行锁，回调与超时并发。19.9 秒为 inline，20 和 20.1 秒为 pending_resume，各后台任务只有一条待续跑记录。 |
| GIS-03 | 插入另一条运行中的用户请求，调度保留事件。空闲后重复调度只建立一个新运行，沿用线程和无记忆标记，消息表仅写入助手回复。删除会话和撤销权限均抑制续跑。 |
| GIS-04、05 | 同摘要重放不重复提交，摘要冲突拒绝。并发重复终态、旧进度及终态后的 running 不覆盖结果。SQLite 并发受理只有一次成功抢占。 |
| GIS-06 | Docker 命令超时 1800 秒，静默等待 900 秒后调用 ogr2ogr --version 并生成测试成果。事件序号 1 queued、2 至 32 running、33 succeeded。修改签名刷新时点并拆出 SQLite 存储后重新构建，以 25 秒静默任务复测通过。确认退出释放，未等待自然空闲回收，也未模拟 15 分钟持续高负荷 GDAL 运算。 |
| GIS-08 | 模拟应答丢失、序号缺口、跨节点通知、原运行及续跑中断。发起运行失联超过 3 分钟后回收，续跑中断时保存一条脱敏状态通知。Runner 重启后未完成任务为 unknown，终态回调可重试。真实发布后断点恢复留到阶段 4。 |
| GIS-09 | 非零退出码和校验失败走 failed，缺少可信回执走 unknown。无自动重算，失败任务未调用发布替身。 |

Java GIS 专项 14 项通过，其中 PostgreSQL 11 项。Python 部署、计算工具及队列测试 15 项通过。覆盖空选择、根路径、目录前缀与下划线、同名目录、UUID 对象键、.gdb、Shapefile 伴随文件、跨会话、文件归属变化、符号链接、2000 与 2001 个文件、5 GiB 边界。后端全量测试 163 项中 143 项通过，19 项跳过，1 项报错。PageBridgeAndPlanTest 第 51 行构造的采集草稿缺少 edges 且 nodes 为空，被 DraftService 拒绝。

## 请求与回执样例

以下 JSON 逐行表示一次请求或返回。MCP 省略公共外层，仅展示 arguments 与 data。最后一组为第四阶段发布接口的测试替身契约，当前部署不开放该工具。

```jsonl
{"name":"sandbox_stage_inputs","arguments":{"fileIds":[17]}}
{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260","execution_state":"staged","downloadExpiresAt":"2026-12-24T07:25:00Z","files":{"totalFiles":1,"totalBytes":9,"groups":["sample"]}}
{"name":"sandbox_execute","arguments":{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260","script":"echo '{\"validationPassed\":true}' > results/report.json","timeoutSeconds":900}}
{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260","execution_state":"running","delivery_state":"pending_resume","stage":"starting"}
{"name":"sandbox_job_status","arguments":{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260"}}
{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260","execution_state":"succeeded","delivery_state":"resuming","outputs":[{"path":"report.json","size":26,"sha256":"0379c104da25039fa079113728e9916f13d35a65a70e3fa2793a3ef54b369e23"}]}
{"name":"sandbox_publish_outputs","arguments":{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260","paths":["report.json"]}}
{"artifacts":[{"artifactId":"5b9762b4-3a7d-48bb-98bf-d94d5b93dc4e","name":"report.json","mimeType":"application/json","sizeBytes":26,"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260"}]}
```

内部 HTTP 使用 Bearer 鉴权。POST /jobs 的请求和 202 响应如下。相同任务不同摘要返回 409。容器就绪后 Runner 向 Core 的 POST /internal/gis/jobs/{jobId}/prepare 发送空对象，成功返回 200 后才启动下载。

```jsonl
{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260","ownerId":1,"userId":"b8df0faf-ec5c-4f73-892b-f33a018e22ef","threadId":"omni-1","script":"echo '{\"validationPassed\":true}' > results/report.json","timeoutSeconds":900}
{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260","eventId":"921c38f7-98a5-4636-87e7-a0e8ed981b50","sequence":1,"state":"queued"}
```

第一行是沙箱内 execution.json，第二行是校验后的 GET /jobs/{jobId} 快照，也是 POST /internal/gis/jobs/{jobId}/events 的请求体。Core 提交事务后返回 200，重试沿用相同的 eventId 与 sequence。

```jsonl
{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260","success":true,"exitCode":0,"durationMs":320,"validationPassed":true,"outputs":[{"path":"report.json","size":26,"sha256":"0379c104da25039fa079113728e9916f13d35a65a70e3fa2793a3ef54b369e23"}]}
{"jobId":"b2bd6ace-1097-42a9-a961-6c39ec91c260","eventId":"ecbf9375-460a-4730-93a2-6e95661ab086","sequence":3,"state":"succeeded","error":null,"outputs":[{"path":"report.json","size":26,"sha256":"0379c104da25039fa079113728e9916f13d35a65a70e3fa2793a3ef54b369e23"}]}
```
