# 第一阶段验证记录

[实施方案](../../29-GIS数据处理沙箱分阶段实施方案.md) · [复现与部署说明](../../../deploy/deerflow/GIS.md)

## 实测环境

- Linux amd64，Docker Engine 29.8.1，Compose v5.5.1，工作区基线 0d8046c（含已有未提交修改）。
- 使用本机 Gateway 镜像 `local/omni-gateway:73779ef` 作为构建上下文，Core 测试镜像 `local/omni-core:cv28`。Runner 实测标签 `gis-phase1-verify:local`。未重建全部业务服务。相邻 DeerFlow 源码没有 Git 元数据，backend/uv.lock SHA256 为 `79e129fc54c1068604a3d17a7b54c50c6e31a61de97efd4eff83371cc041c614`。
- 原生 all-in-one-sandbox:1.11.0 镜像摘要 `sha256:6328d7fd2f0ff0b4c147c3d05b3df1ce331f4a482eb6e550ecd64ed1fcf906e7`。使用 Linux host-gateway 和宿主机 Docker Socket。

## 验证结果

| 项目 | 实测结果 |
| --- | --- |
| 默认 Compose、AI 和 full 配置 | 通过。默认入口不需要 GIS 配置，GIS 入口三方挂载指向同一宿主目录，只有 Runner 挂载 Docker Socket |
| 初始化与升级 | 通过。随机生成令牌，重复升级未改动已更新的测试配置 |
| 独立 Runner | 就绪检查 HTTP 200，未创建沙箱。Runner 镜像不包含测试命令模块 |
| Gateway 本地文件操作 | 用 LocalSandboxProvider 实际读取 omni-file Skill、列目录并读取样例文件，检查未出现 GIS 沙箱 |
| 迁移与回退 | 随机命名卷离线复制至独立 bind 目录。隐藏文件与 SQLite 样例在复制后和原卷回读时均一致，另验文件属主保留 |
| 计算容器 | Core 镜像内用 shell 准备测试清单，独立测试进程通过真实 Provider 获取容器、执行命令并释放，返回 GIS_PROBE_OK。Core 读回 gis-ok，测试清单目录已删除，Provider 关闭后无测试沙箱 |
| 回归 | 新增部署测试 3 项、原 test_prepare.py 1 项通过。verify-linux.sh 返回 GIS phase 1 integration passed |

首次探针确认 root 写入的 0600 文件不能由 gem 读取。改用 1000 共享组，目录 0770、清单 0640、任务输出目录 2770 后通过。AIO 交互终端删除只读文件时可能阻塞，测试仅非交互删除当前 UUID 的指定文件。

## 边界

使用临时配置、合成 SQLite 记录和独立 Docker 项目。未切换现网卷，未调用外部模型或实际登录用户会话。真实普通问答、治理 MCP 文件检索、存量用户登录和历史消息在目标部署切换前仍需回归。已验证 release 后 shutdown 回收，未等待 600 秒自然空闲回收。当前无用户执行 API、GIS 算法或会话成果发布功能。
