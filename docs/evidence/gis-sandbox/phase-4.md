# 第四阶段验证记录

[实施方案 §5](../../29-GIS数据处理沙箱分阶段实施方案.md) · [Linux 部署](../../../deploy/deerflow/GIS.md) · [集成脚本](../../../deploy/deerflow/gis_runner/tests/verify-delivery.sh) · [浏览器测试](../../../frontend-web/tests/gis-chat.cjs)

## 范围

在隔离的 Linux Docker 项目中使用 PostgreSQL 17、MinIO、Runner 与 GIS AIO。JUnit 调用注册表中四个真实 MCP 处理器并校验输入契约，通过 HTTP 提交任务及回调，使用真实签名下载、GDAL 计算、发布服务和消息归档。测试程序代替登录用户和模型选择工具，回调由测试 HTTP 服务转交 Core 控制器。会话 SSE 由 Spring MockMvc 测试。Chrome 使用构建产物和本地模拟 HTTP/SSE 响应。未切换业务卷，未调用线上模型。

## 结果

| 验收项 | 实测 |
| --- | --- |
| 样例转换 | 将两个 EPSG:4326 点生成 Shapefile，四个文件分别以 UUID 对象键上传。准备目录并执行 ogr2ogr 生成 sites.gpkg。下载后 ogrinfo 复查 2 个点、EPSG:3857。首点 (116.4, 39.9) 转换为 (12957588.728337, 4851421.175183)，误差小于 0.01 米。 |
| GIS-07 离线交付 | 不建立浏览器连接，原运行结束后后台续跑。保存一条助手消息、两个成果引用，两条 artifact 事件。移走工作目录下的原始成果、停止 Runner 并确认计算容器已回收后，从历史消息中的 artifactId 下载报告和 GPKG。 |
| GIS-08 发布恢复 | 人为让首次数据库写入失败。MinIO 已有两个对象，数据库未留下半批记录。重试发布并再次重复调用，返回相同引用，对象修改时间保持不变，计算准备只发生一次。另测发布后的消息保存中断，重复对账仅写一条带原引用的通知。 |
| 校验与隔离 | 拒绝未登记路径、绝对路径、父目录、符号链接、内容篡改、类型不符、超限文件、内部回执和不完整 Shapefile。组合文件按原层级打包。跨会话、其他管理员及会话删除后的下载均被拒绝。 |
| SSE 与界面 | 初始快照、跨任务游标、Last-Event-ID 补读、无重复事件、失效游标和删除会话关闭订阅通过。浏览器断线补读后进入续跑，待发布阶段无下载按钮。刷新可恢复下载，PNG/PDF 预览及切换会话关闭旧订阅通过。 |

本次样例 SHA-256 如下。GeoPackage 内含生成时间，复跑核对坐标、要素数及单次运行的文件哈希。

| 文件 | SHA-256 |
| --- | --- |
| sites.shp | `db43089a11d2a1621c64604cecfe77ad5c54a83a9a7b84f525584000f567c12a` |
| sites.gpkg | `eea1ccc2f6fd39b193032d18f5a284ff01967b58e287fbedca6f5c7d4ad6a65f` |
| report.json | `0792b34ccb225f70e567cdf1d2f92333ce197f9fe6dd515ac77d86cdc0bc1d0b` |

## 复现

从仓库根目录执行。需要 Linux Docker 默认 bridge、JDK 17、Maven、GDAL 命令行、Python 3、OpenSSL、curl 和已构建的 GIS 镜像。示例采用本机测试镜像标签。脚本创建独立目录、随机数据库和 MinIO 口令，完成后清理测试实例及目录。前端需要已安装项目依赖和 Chrome。

```bash
export GIS_RUNNER_IMAGE=gis-phase3-verify:local
export GIS_TEST_MINIO_IMAGE=dc-demo/minio:4f75fd76598a
bash deploy/deerflow/gis_runner/tests/verify-delivery.sh
cd frontend-web
npm run build
node tests/gis-chat.cjs
```

专项脚本 37 项全部通过，含 GIS 19 项、MCP 12 项和会话解析 6 项。前端生产构建及浏览器测试通过。单独运行后端全量测试共 168 项，147 项通过，20 项跳过，其中真实 Runner 用例通过上述专项脚本单独执行。1 项采集草稿测试报错，PageBridgeAndPlanTest 第 51 行传入空 nodes 且缺少 edges，与 DraftService 校验不符。全项目 vue-tsc 检查有 40 条错误，未指向本阶段修改的前端文件。真实模型自主选择工具与两种助手模式的贯通留至第五阶段。
