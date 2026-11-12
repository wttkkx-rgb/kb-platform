# 本机交付验收记录

2026-11-12 完成本机原生服务验收，使用独立 MySQL 数据库和受限账号、真实 Ollama 模型、FastAPI、Spring Boot 与 nginx。用户选择先交付本机版本和部署包，本次测试资料均为仓库中的模拟制度文档。

## 修复与交付内容

- 所有 AI 业务接口统一校验 `X-Internal-Token`，Java 出站调用携带同一服务凭据。
- SQLite 在受理成功前保存任务，处理租约支持异常退出恢复，瞬时处理故障最多尝试 3 次。
- 最终结果保存后独立重发 Java 回调，重复投递复用同一文档版本，删除会取消在途任务。
- Java 每分钟检查超过 5 分钟的在途文档，恢复投递。上传或重建确认丢失时保留文件与新版本，等待恢复。
- 管理员统一配置聊天模型，员工可直接问答，管理接口与无权限原文访问均被拒绝。
- 部署文件、普通/演示两种前端模式及固定 RAG 检索基线已整理，密钥与运行数据保存在本机私有目录。

## 实际验证

| 检查 | 实际结果 |
|---|---|
| Java 全量测试 | 596 项通过，0 失败、0 错误、0 跳过 |
| Python AI 全量测试 | 299 项通过 |
| 前端隔离浏览器与 Markdown | 普通模式 30、演示模式 20、操作列与 Markdown 15，共 65 项通过 |
| 前端普通/演示生产构建 | 两种模式构建成功，使用独立输出目录 |
| 演示生命周期及登录网关 | 22 项通过，包含真实隔离 nginx 与本地 HTTP 桩 |
| 部署环境初始化 | 11 个测试方法执行结束，结果 OK，3 个 POSIX 权限/符号链接检查在 Windows 跳过 |
| RAG 评测器 | 21 项通过，28 道固定题全部完成 |
| 本机全链路与恢复 | 23 项通过，真实 MySQL 从 V1 迁移至 V8，4 份文档 READY |
| 实际模型 | Ollama `qwen3-embedding:4b`，43 个切片均为 2560 维；共享 `qwen2.5:3b` 完成员工 SSE 问答与引用预览 |
| 受控故障 | AI 处理中被终止后恢复、Java 离线时保存回调、回调重发复用索引、上传/重建确认丢失、旧版在途文档恢复均通过 |
| Compose 配置解析 | `docker-compose.exe --env-file deploy/.env.example -f deploy/compose.yml config --quiet` 退出码 0 |
| nginx 部署配置 | nginx 1.28.0 的 `-t` 校验成功 |
| 脚本语法 | Python 106 个文件、PowerShell 服务管理器与浏览器验证脚本通过语法检查 |

本机问答使用本地模型。实测回答为“办公账号的密码每 90 天必须更换一次。[1]”，引用可读取原文。故障注入结束后服务恢复为直接连接，临时故障文档通过业务接口清理，保留 4 份模拟文档。

首次完整恢复验收对应业务提交 `97a1adf`，后续交付提交补齐演示界面与验收控制器。最终压缩包中的 `manifest.json` 记录源码提交、运行报告及构建产物哈希，详细 `report.json` 随包提供。

## 复现与使用部署包

本机复现命令及解释器、nginx 路径参数见 [验证脚本说明](../tools/verify/README.md)。控制器每次创建独立数据库，不复用业务数据。使用 `--serve` 可保留本机网页，账号保存在相应运行目录的 `runtime/access.txt`。

交付压缩包包含 Git 源码、干净源码构建的 Java JAR、Vue 静态产物、部署文件、验收报告和哈希清单。模型文件与 MySQL、Ollama、JDK、Python 等运行环境需要单独准备。普通本机启动见根目录启动指南，Linux Compose 启动见 [部署说明](README.md)。

## 待部署环境验证

本机没有 Docker Engine，因此尚未执行 Linux 镜像构建、容器共享卷与非 root 用户运行验收。服务器 HTTPS、域名、防火墙、Linux 文件权限和备份恢复演练也需要在目标部署环境执行。

当前 RAG 报告覆盖 4 份固定语料和 28 道题的 BM25 检索基线。Recall@5 为 100%，越范围召回为 0，无答案题存在召回为 4/4。回答忠实度、引用语义正确率、实际拒答率和端到端性能仍需要扩大固定模型评测集。

---

# 2026-11-02 部署准备历史记录

日期：2026-11-02。当前机器为 Windows，无 Docker Engine / Docker Desktop。没有执行云端部署、模型调用、数据库迁移或服务重启。

## 已执行

| 检查 | 命令/方法 | 实际结果 |
|---|---|---|
| 前端生产构建 | `npm.cmd run build -- --outDir D:\Codex\2026-11-02\sites-plugin-sites-openai-curated-remote\outputs\kb-web-build`（在 kb-web） | 退出码 0；产物置于隔离目录，未覆盖原 dist |
| 既有 Markdown 测试 | `node --test src/components/chat/answerMarkdown.test.mjs`（在 kb-web） | 3 项通过 |
| Java 打包 | `mvn.cmd -B -DskipTests package`（在 kb-java） | BUILD SUCCESS；本次跳过 Java 测试，不代表 Java 单测已通过 |
| 环境初始化测试 | `python -B -m unittest discover -s deploy -p test_init_env.py -v` | 运行 11 个测试方法，结果 OK (skipped=3)：POSIX 权限检查及两个无符号链接权限的子场景未执行 |
| Compose 解析 | 官方 Compose v5.6.1，`--env-file deploy/.env.example -f deploy/compose.yml config --quiet` | 退出码 0；CLI 下载后与发布方 SHA256 校验一致，未安装系统服务 |
| nginx 配置语法 | 官方 nginx 1.28.0 Windows portable，临时 http wrapper 引入 `deploy/nginx.conf` 后执行 `nginx.exe -t` | syntax is ok / test is successful；未启动服务，不代表 Linux 容器网络已验证 |
| 生产配置拓扑 | PyYAML 读取 Compose/prod，核对 prod profile、服务地址、共享路径、只读挂载、数据库健康依赖和端口发布 | 通过；不是容器运行测试 |
| 密钥与备份忽略 | `git check-ignore deploy/.env deploy/backups/test.sql` | 两者均被忽略 |
| 格式检查 | `git diff --check` | 未报告空白错误；存在原仓库 Windows 换行提示 |

环境初始化测试没有生成真实部署 `.env`。Dockerfile 使用白名单构建上下文，容器内 JAR 应由 Dockerfile 从所选源码重新构建，不应使用本机 `target` 产物；本机 JAR 仅用于验证现有源码能够打包。

独立审查发现原始 nginx 静态 DNS 解析在 Java 容器换 IP 后可能持续请求旧地址，已改为 Docker DNS + upstream `resolve`，并通过上述 nginx 语法校验。容器重建后的真实连通性仍需部署环境复测。

审查者复核修订后，当前没有未解决的本次新增缺陷。这个结论限定于静态审查范围，不替代下面的运行验证。

## 尚未验证

- 三个镜像在 Linux Docker 中的构建、系统包安装和非 root 运行。
- MySQL 首次初始化、Flyway 迁移、容器健康探针及重启后的持久化。
- Java/Python 共享卷、上传→解析→回调→READY 的真实链路。
- 真实模型连接、检索质量、端到端 SSE、权限隔离与并发。
- Linux 0600 文件权限和符号链接场景（Windows 对应检查跳过）。
- 服务器 HTTPS、域名、防火墙和 Sites 代理/发布。

以上需在实际部署环境继续验证。缺少云服务器和可验证后端 HTTPS 地址，因此当前没有公网网站链接。
