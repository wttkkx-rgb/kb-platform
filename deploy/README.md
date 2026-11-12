# 部署准备与 Sites 对接

本目录提供现有平台的单机 Linux Docker Compose 部署方案。保留 Vue、Java、Python、MySQL 与 SQLite，不迁移本机数据库，也不读取本机私有配置。

当前交付包含本机验收及 Linux 部署文件。容器运行需要在具备 Docker 的环境验收，公网入口还需要服务器、HTTPS 和模型服务。部署包从 Git 源码构建，已有本机 `.env`、`application-local.yml`、上传文档和 SQLite 保留在私有运行目录。

## 结构与边界

```text
浏览器 → HTTPS入口 → web:8080（Vue + nginx）→ java:8081
                                              ↓        ↓
                                           ai:8000   mysql:3306
                                              ↓
                                 SQLite + 配置的模型 HTTP 服务
```

服务只向宿主发布 `127.0.0.1:18080`。MySQL、Java 和 AI 没有宿主端口；`/internal`、`/actuator` 在 web 网关返回 404。流式问答单独关闭代理缓冲。未来 Sites 托管前端时，通过同源服务端代理访问这里的 HTTPS `/api/`。

nginx 使用 Docker DNS 动态解析 Java 服务，避免 Java 容器更新换 IP 后一直访问旧地址；依赖 nginx 1.27.3+ 的开源 `resolve` 支持，本镜像使用 1.28。依据：[nginx upstream 文档](https://nginx.org/en/docs/http/ngx_http_upstream_module.html#server)、[Compose 更新网络行为](https://docs.docker.com/compose/how-tos/networking/#updating-containers-on-the-network)。

生产 profile 使用独立文件，不激活 `dev,local`；SQL 日志不输出参数。Java/Python 用同一个 UID，原文件卷在两侧都是 `/var/lib/kb/storage`，Python 只读。MySQL、原文件、上传分片、AI SQLite 四类数据使用独立命名卷。`volume-init` 只负责初始化专用卷根目录属主；健康探针决定启动顺序。

镜像构建上下文使用各 Dockerfile 的专用忽略文件，不包含本机密钥、数据库或日志。镜像依赖沿用现有项目；Python requirements 仍是范围版本，生产发布时应记录并固定通过验收的镜像 digest，不能把不同时间重新构建视为完全相同产物。

## 1. 准备运行环境

在目标 Linux 服务器安装 Docker Engine 和 Compose 插件，按 [Docker 官方安装说明](https://docs.docker.com/engine/install/) 操作。需要 Python 3 生成部署密钥。上传项目源码时排除本机 `.env`、`application-local.*`、`.data/`、`kb-ai/data/`、日志、虚拟环境与构建产物；新环境的数据卷从空库开始。

本方案不默认安装 Ollama、不下载模型、不调用收费模型。若要在服务器本地跑模型，还需单独评估模型所需内存/显存；如果使用已有 HTTPS 模型接口，则服务器只承担应用和数据库。

在仓库根目录执行：

```bash
python3 deploy/init_env.py
docker compose --env-file deploy/.env -f deploy/compose.yml config --quiet
docker compose --env-file deploy/.env -f deploy/compose.yml up -d --build
docker compose --env-file deploy/.env -f deploy/compose.yml ps
curl --fail http://127.0.0.1:18080/api/health
```

初始化只创建 `deploy/.env`，已有文件会拒绝覆盖，不打印密钥。Linux 文件权限为 0600；Windows 需同时依靠目录 ACL。`.env` 已被仓库忽略，不要手动加入 Git。模板 `deploy/.env.example` 中的 `CHANGE_ME` 不能用于实际运行。不要在共享终端执行不带 `--quiet` 的 `compose config`，它会展示展开后的环境值。

`up -d` 返回并不代表业务通过：检查 `ps` 的 health，并实测登录和业务链路。MySQL 的账号和密码只在首次初始化空数据卷时应用，之后修改 `.env` 不会修改已有数据库账号。

## 2. 首次登录与账号处理

Flyway 会创建仓库原有的三个种子用户，初始密码见根 README。先保持回环监听，通过 SSH 转发操作：

```bash
ssh -L 18081:127.0.0.1:18080 你的服务器用户@服务器地址
```

在自己的浏览器打开 `http://127.0.0.1:18081`：

1. 用管理员账号登录，在账号菜单修改密码；退出并用新密码重新登录验证。
2. 在用户管理中禁用不需要的 `zhangsan`、`lisi`；需要保留则分别改密。对外创建独立的普通测试账号，不共享管理员账号。
3. 在导入真实企业文档前检查库可见范围和部门/个人授权，跨账号验证不可见库和文档无法读取。

**先完成改密和账号处理，再配置任何公开入口。** 随机服务密钥不等于用户密码已经改变。

## 3. 配置模型

编辑服务器上的 `deploy/.env`，使用现有受信任的 OpenAI 兼容模型服务：

```dotenv
KB_AI_EMBEDDING_PROVIDER=openai
KB_AI_EMBEDDING_MODEL=你的向量模型名称
KB_AI_EMBEDDING_BASE_URL=https://你的向量服务地址/v1
KB_AI_EMBEDDING_API_KEY=你的向量服务密钥
KB_AI_LLM_PROVIDER=openai
KB_AI_LLM_MODEL=你的对话模型名称
KB_AI_LLM_BASE_URL=https://你的对话服务地址/v1
KB_AI_LLM_API_KEY=你的对话服务密钥
```

以上是占位符，请替换实际值。外部调用可能产生费用，按你的服务商额度和授权使用。管理员在平台模型设置中维护共享聊天模型，员工直接使用。部署级聊天配置用于平台配置为空时的兜底，embedding 由 AI 服务统一配置。

```bash
docker compose --env-file deploy/.env -f deploy/compose.yml up -d
docker compose --env-file deploy/.env -f deploy/compose.yml logs --tail=100 ai java
```

默认 provider 为 `none`：不会调用模型，关键词检索可以使用；向量/混合检索需要 embedding，真实生成需要对话模型。服务 health 为 UP 只代表服务存活，不证明模型可用。

容器中的 `127.0.0.1` 指容器本身，不能照抄本机 Ollama 的地址。若模型在宿主机，需要明确可达的网络地址、模型监听范围和防火墙；不要把模型端口开放给公网。这里未自动安装或配置宿主模型。

## 4. 验收与 HTTPS

先通过 SSH 转发验证：

- 登录、改密、退出；普通账号不能访问管理接口。
- 创建测试知识库、上传非敏感文档，确认状态由 PARSING 进入 READY；不是只看上传请求成功。
- 知识库检索、真实问答逐步输出、引用预览、下载；验证另一个无权限账号读不到相应资料。
- 重启容器后检查账号、文档、切片和历史仍在；模型配置失效时有明确错误提示。

公开前在宿主机或云网关配置 HTTPS，反代到 `127.0.0.1:18080`，保持 SSE 关闭缓冲和足够的读取超时。绑定域名、证书与云防火墙需根据实际服务器配置。**不需要把 `KB_BIND_ADDRESS` 改为 `0.0.0.0` 来使用宿主反代**。当前不提供经过验证的公网 HTTPS 地址。

公网试用还需明确以下两项服务端边界：

1. 用户模型地址现在由管理员配置的精确白名单限制，保存、测试连接和历史凭据使用时均校验；默认保留受信任供应商与本地 Ollama。容器网关地址须由管理员明确批准，详见 [模型地址白名单](../docs/security/ai-model-endpoints.md)。
2. Java 当前只信任回环代理的真实 IP 头。Docker nginx 的 IP 不在信任范围，来源仍按容器聚合；目前明确按共享登录入口处理：nginx 使用固定服务键（不使用客户端 Host/IP 头）限速 1 请求/秒、burst=5，最多 5 个在途登录请求，超额返回 HTTP 429；Java 保持账号 5 次失败/300 秒，将共享来源失败窗口缩短为 20 次/1 秒，避免轮换用户名触发 5 分钟全站来源锁。`application-prod.yml` 与 `nginx.conf` 必须配套发布，并重启 Java、重建 web 镜像；仅缩短窗口会削弱保护，仅更新 nginx 仍保留旧来源锁。持续攻击仍可占满共享配额造成短时拒绝，单一账号仍可因 5 次失败锁住；这不提供逐访客公平限流。不能直接信任任意 `X-Forwarded-For`：nginx 清空 `X-Forwarded-For` / `Forwarded` 并覆盖 `X-Real-IP`。大规模试用前应先验证可信代理边界。

AI 在应答受理成功前将任务写入持久 SQLite。进程异常退出后，租约到期可重新领取，瞬时故障最多处理 3 次。最终结果保存后单独重试 Java 回调，避免回调失败触发重复向量化。`KB_AI_INGEST_LEASE_SECONDS` 默认为 60 秒，正常处理期间持续续租。Java 每分钟检查超过 5 分钟的在途文档，重投相同索引版本。更新时保留 MySQL、源文件卷和 AI SQLite，恢复流程依赖这些持久数据。

## 5. 与 Sites 连接

Sites 能托管 Vue 构建产物及支持的 Worker 服务端，不能直接运行此项目的 JVM、普通 Python 服务和 MySQL。建议后端按本目录部署，Sites 保留现有 Vue 界面，并增加薄的同源 `/api/` HTTPS 代理。

前端当前普通请求和 SSE 都使用相对路径；Java 关闭 CORS，因此只填写一个前端环境变量还不能完成跨域部署。`kb-web/.env.example` 的 `VITE_API_BASE` 目前没有被请求代码使用。

接入时需验证：Vue history 路由刷新兜底、JWT/trace 头转发、上传请求大小、SSE 首帧和持续输出、取消与超时、下载响应、上游异常。代理只转发业务 `/api/`，不可开放 `/internal/`；模型密钥和服务内部 token 不放入浏览器。

Sites 新站点默认私有，实际分享时再设置对应访问范围。**拿到并验证后端 HTTPS 地址后，才能完成 Sites 发布和真实端到端验收。** 此阶段没有创建空站点或发布只有登录界面的不可用站点。

## 6. 运维与备份

```bash
# 看运行状态和最近日志
docker compose --env-file deploy/.env -f deploy/compose.yml ps
docker compose --env-file deploy/.env -f deploy/compose.yml logs --tail=100 java ai web
# 更新源码后重新构建
docker compose --env-file deploy/.env -f deploy/compose.yml up -d --build
# 停止，保留数据卷
docker compose --env-file deploy/.env -f deploy/compose.yml down
```

`down` 不带 `--volumes`。不要删除数据卷来解决连接问题。

备份必须同时包含 MySQL、原文件、AI SQLite 与 `deploy/.env`（包含 API Key 加密主密钥，应加密保存）。以下在服务器仓库根目录执行，会暂停应用以获得一致的文件快照，不停 MySQL：

```bash
mkdir -p deploy/backups
chmod 700 deploy/backups
docker compose --env-file deploy/.env -f deploy/compose.yml stop web java ai
docker compose --env-file deploy/.env -f deploy/compose.yml exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --single-transaction --no-tablespaces kb_platform' > deploy/backups/mysql.sql
docker run --rm -v kb-platform_documents:/data/storage:ro -v kb-platform_uploads:/data/uploads:ro -v kb-platform_ai-data:/data/ai:ro -v "$PWD/deploy/backups:/backup" alpine:3.22 tar czf /backup/files.tgz -C /data .
chmod 600 deploy/backups/mysql.sql deploy/backups/files.tgz
docker compose --env-file deploy/.env -f deploy/compose.yml up -d
```

仅在备份命令退出码为 0 时认为文件生成成功；确认数据库 dump 非空并将文件拷贝到受保护的异机位置。不要提交备份或上传到公开网盘。另行加密备份 `.env`。若自定义了 Compose 项目名，卷名也随之变化，应先用 `docker volume ls` 核实。

恢复先在隔离的新实例演练：停止应用、导入同一时点 MySQL dump、还原三个文件卷并恢复 UID/GID 10001 的属主、使用匹配的加密主密钥，再启动并逐项验收；不要覆盖仍有写入的实例。此处没有执行备份或恢复。

## 验证记录

本轮本机验收见 [交付验收记录](verification.md)，历史演示记录见 [免费演示验收记录](free-demo-verification.md)。Docker Compose 的依赖等待语义参考 [官方启动顺序文档](https://docs.docker.com/compose/how-tos/startup-order/)。本机故障恢复验收使用 Windows 原生进程与真实 MySQL、Ollama，Linux 容器运行需在部署环境继续验收。
