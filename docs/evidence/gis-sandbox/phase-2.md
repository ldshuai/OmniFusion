# 第二阶段验证记录

[实施方案 §3](../../29-GIS数据处理沙箱分阶段实施方案.md) · [部署与复现](../../../deploy/deerflow/GIS.md) · [固定样例](../../../deploy/deerflow/gis_runner/tests/fixture.sh)

## 环境与构建

Linux amd64，AIO 1.11.0，Ubuntu 22.04，GIS Python 3.10。基础镜像按摘要固定。198 个 Ubuntu 包及 4 个额外 Python wheel 均校验 SHA256。实际构建的 `omnifusion/gis-aio-sandbox:1.0.0` 镜像 ID 为 `sha256:9b1e421f3e0877b4b5d5548b373a1c1242b1c517352f15d8347ccff444caeeff`。保留 /opt/gem/run.sh，实际执行 UID 为 1000。

- 实测 GDAL 3.4.1、QGIS 3.22.4、GeoPandas 0.10.2、Rasterio 1.2.10、Fiona 1.8.21、Shapely 1.8.0、PyProj 3.3.0、psycopg 3.2.9、SQLAlchemy 2.0.41。
- Ubuntu 的 qgis_process 包装器会传入 CLI 不识别的 --noversioncheck。镜像使用同包的 qgis_process.bin，构建和容器内均复查 native:buffer、gdal:warpreproject。
- 验证使用本机 Gateway 与 Core 测试镜像，未替换正在运行的业务容器或用户卷。

## 复现命令

仓库根目录执行。以下本机镜像标签可替换为同版本对应镜像。

```bash
docker build -f deploy/deerflow/GisSandbox.Dockerfile -t omnifusion/gis-aio-sandbox:1.0.0 deploy/deerflow
docker build --build-context gateway=docker-image://local/omni-gateway:73779ef \
  -f deploy/deerflow/GisRunner.Dockerfile -t gis-phase2-verify:local deploy/deerflow
python3 -m unittest discover -s deploy/deerflow/gis_runner/tests
python3 -m unittest discover -s deploy/deerflow -p test_prepare.py
export GIS_RUNNER_IMAGE=gis-phase2-verify:local TEST_GATEWAY_IMAGE=local/omni-gateway:73779ef TEST_CORE_IMAGE=local/omni-core:cv28
bash deploy/deerflow/gis_runner/tests/verify-linux.sh --gis
bash deploy/deerflow/gis_runner/tests/verify-linux.sh
```

## 结果

13 项部署与工具测试、1 项既有初始化测试通过。两阶段 Linux 集成脚本均返回 0。输入 GeoJSON 字节与源分类栅格像元拼接的 SHA256 为 `00b0609cbdd70ca9ffb6690fcf00a958d673a2fad2d7404c73aa86ef83286be0`。验收比较业务指标，GPKG、PDF 等格式可能含时间戳，不要求跨轮次文件字节一致。

| 检查 | 实测结果 |
| --- | --- |
| 矢量转换 | 先生成 Shapefile 再转 GPKG，2 个 Point，EPSG:4326 → 3857。控制点 (1, 1) 转为 (111319.49079327357, 111325.1428663851)，误差小于 0.01 米 |
| 分类重投影 | 2×2 → 4×4，最近邻，范围 (0, 0, 222638.982, 222684.209)，逐像元匹配，类别 1、2、3 和 NoData 255 保留 |
| 中文制图 | QGIS 离屏渲染，校验 Noto Sans CJK SC 字形、800×600 PNG、PDF 文件头。另在相同镜像下复跑样例，人工查看 PNG 标题与站点 |
| 文件与任务隔离 | 本地 HTTP 测试下载中文嵌套路径，拒绝越界、重名、配额超限、大小不符和符号链接。清理当前任务不删除兄弟任务 |
| AIO 执行 | 真实 Provider 获取计算容器，Runner 校验 6 个结果的相对路径、大小与 SHA256，状态 succeeded。清单和临时任务目录已清理，Core 测试容器回读探针成功 |
| 异常 | 非零退出、校验不通过返回 failed，回执缺失、错任务、成果缺失或同大小内容被修改返回 unknown。内部 execution.json 未交付 |

![离屏渲染的两个合成站点](phase-2-map.png)

文件下载使用本地 HTTP 服务，数据库工具使用模拟连接参数。没有访问真实 MinIO、PostGIS 或外部模型。GIS 业务脚本负责空间语义校验，Runner 负责交付文件一致性。当前无持久化调度、业务 MCP 或会话成果发布接口。
