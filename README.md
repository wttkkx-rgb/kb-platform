# 企业智能知识库 Agent 平台

面向企业的知识库问答系统：把公司文档变成可检索的知识，员工用自己的账号、按部门权限提问，答案带原文引用。

**核心链路**：上传文档 → 解析切片 → 向量化 → 检索（BM25 + 向量 + RRF 融合 + 精排）→ 生成带引用的回答 → 答不出就拒答。

## 功能一览

| 模块 | 能力 |
|-|-|
| 知识库 | 建库、编辑、删除（两段式，可级联）、详情、统计；无父子层级 |
| 权限 | 库级四档可见（`PRIVATE`/`INTERNAL`/`DEPT`/`PUBLIC`）+ 授权四级（`READ`/`WRITE`/`MANAGE`），支持**授给部门（含子部门）或授给个人**；检索时按「可见库 ∩ 部门范围」过滤 |
| 文档 | 直传 + 分片上传、自动解析切片、状态轮询、下载原文件、**在线预览**（点标题在页内直接看，PDF / Word / Markdown / 纯文本）、**重建索引**（重切重向量化，旧引用作废）、**同库重复提醒**（按内容 MD5，确认后可强传） |
| 检索 | `bm25`（纯关键词）/ `vector`（余弦）/ `hybrid`（BM25+向量 RRF 融合）/ `auto`（按能力自动选择）；`enableRerank=true` 时粗排 ≥50 → **余弦精排** |
| 问答 | SSE 流式、多轮会话、引用卡片（可溯源到章节）、无依据**拒答**；会话标题取首问前 20 字 |
| 平台 | 用户/部门管理（仅 `KB_ADMIN`）、统计看板（命中率/拒答率/趋势）、管理员统一聊天模型配置（平台密钥加密入库，员工直接使用） |

## 架构

```
浏览器 ── http://localhost/           （生产：nginx 托管 dist）
      └─ http://localhost:5173/       （开发：Vite 热更新）
                │
             nginx ── 静态：kb-web/dist，/api/** 反代到 8081，透传 X-Trace-Id
                │
             kb-java（Spring Boot 4，8081）── 元数据、权限、编排、SSE 透传
                │  HTTP（服务间凭据 X-Internal-Token）
             kb-ai（FastAPI，8000）── 解析 / 切片 / 向量化 / 检索 / 生成
                │
        SQLite（切片 + 向量） + Ollama（embedding / 对话模型）
```

**为什么 Java 与 AI 拆开**：AI 侧依赖（模型客户端、向量）迭代快、体积大；Java 只持元数据、不持模型，两边可独立发布。

## 仓库结构

```
kb-platform/
├── kb-java/      后端：Spring Boot 4 + MyBatis-Plus + MySQL（8081）
├── kb-ai/        AI 服务：FastAPI（8000），解析/切片/检索/生成，回调 Java
├── kb-web/       前端：Vue 3 + Vite + Element Plus（源码 + dist/）
├── nginx/        静态托管 + /api 反代（80）
├── tools/verify/ 真机验证脚本（Python + 浏览器 CDP），见自己的 README
├── start-all.cmd 一键启动（Java + nginx）
├── 启动kb-ai.cmd 一键启动 AI 服务（Python）
└── 启动知识库平台.md  傻瓜式启动指南（推荐先看这个）
```

## 环境要求

| 组件 | 版本 | 本机实测 |
|---|---|---|
| JDK | 25（编译目标 21） | 25.0.2 |
| Maven | 3.9+ | 3.9.16 |
| MySQL | 8.0+ | 8.4.9（服务名 `MySQL84`） |
| Python | 3.11+ | 3.11（venv） |
| Node.js | 20+ | 22 |
| nginx | 1.20+ | 1.30.4 |
| Ollama | — | `qwen2.5:3b`（对话）、`qwen3-embedding:4b`（向量） |

数据库 `kb_platform`（`utf8mb4` / `utf8mb4_0900_ai_ci`），表结构由 **Flyway** 管理（V1~V8，V8 为平台聊天模型单例）。

## 快速开始

### 带日志的启动（推荐日常使用）

四个服务（Ollama / kb-ai / Java / nginx）以前各开一个黑窗口，关掉就没日志。现在用
[`tools/ops/kb-services.ps1`](tools/ops/README.md) 一条命令拉起，输出全部落到 `logs\`：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 start
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 status
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 logs -Name java -Tail 100
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 stop
```

还可以 `install-autostart` 写进当前用户的启动文件夹（登录自动起），或 `watch` 每 30 秒
巡检、掉线自动拉起。细节见 **[tools/ops/README.md](tools/ops/README.md)**。

### 一键启动（老办法，双击）

按顺序双击（都在仓库根目录）：

1. **`启动kb-ai.cmd`** —— 开一个黑窗口跑 AI 服务（**保持不关**）；
2. **`start-all.cmd`** —— 自动开 Java 窗口 + 起 nginx（`start-all.cmd dev` 则改为 Vite 5173）。

然后浏览器打开 **<http://localhost/>**，用 `admin / admin123456` 登录。
首次启动 Java 要编译，**等 20~40 秒**再刷新。

> 详细步骤、自检清单、关机与常见毛病对照表见 **[启动知识库平台.md](启动知识库平台.md)**。
> MySQL84 是 Windows 服务（开机自启）；Ollama / Java / nginx 由上面的脚本拉起。

### 分步启动（排错用）

```bash
# 1. 后端（8081）
cd kb-java
#   首次：建库 + 生成本机私有配置（含数据库口令，不进仓库）
mysql -uroot -p --default-character-set=utf8mb4 \
  -e "CREATE DATABASE IF NOT EXISTS kb_platform DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
cp src/main/resources/application-local.yml.example src/main/resources/application-local.yml   # 再改账号密码
run-dev.cmd            # 等价于 mvn spring-boot:run

# 2. 前端（开发模式 5173）
cd kb-web && npm install --ignore-scripts && npm run dev

# 3. 前端（生产模式：构建产物交给 nginx）
cd kb-web && npm run build
cd ../nginx && nginx.cmd            # 启停/改端口见 nginx/README.md

# 4. AI 服务（8000）—— 用根目录的 启动kb-ai.cmd 最省事；
#    手动起则必须带齐三个环境变量，缺一个会启动失败并说明缺哪个：
#    KB_AI_INTERNAL_TOKEN（与 Java 的 kb.internal.token 逐字相同）
#    KB_AI_DATA_DIR       （切片库 SQLite 的目录）
#    KB_AI_JAVA_BASE_URL  （http://127.0.0.1:8081）
#    接了向量检索还需：KB_AI_EMBEDDING_PROVIDER=openai / MODEL=qwen3-embedding:4b / BASE_URL=http://127.0.0.1:11434/v1
```

配置划分：`application.yml`（公共）→ `application-dev.yml`（共享）→ `application-local.yml`（**本机私有，不提交**，缺了会因找不到数据源而启动失败——刻意如此）。

## 登录账号（种子数据）

| 账号 | 密码 | 角色 | 部门 |
|-|-|-|-|
| `admin` | `admin123456` | `KB_ADMIN` | 总公司 1000 |
| `zhangsan` | `admin123456` | 普通用户 | 技术部 1001 |
| `lisi` | `admin123456` | 普通用户 | 人力资源部 1002 |

## 验证启动成功

```bash
curl --noproxy '*' http://127.0.0.1:8081/api/health          # 业务存活探针
curl --noproxy '*' http://127.0.0.1:8081/actuator/health     # 容器 + DB 健康（匿名只看 status）
curl --noproxy '*' http://127.0.0.1/api/health               # 经 nginx 的生产路径
```

匿名 `/actuator/health` 必须 200 + `status: UP`；要看 `components.db` 需带 `KB_ADMIN` token（`when-authorized`）。
**"端口能连"不等于通过**——连接池懒加载，数据库配错不会阻止启动。

界面自检（30 秒）：登录 → 首页三张卡有数字 → 问「公司年假有几天？」→ 应返回三档天数 + 引用卡片。

## 测试与验证

| 层次 | 命令 | 规模 |
|-|-|-|
| Java 单测（H2，离线） | `cd kb-java && mvn test` | 500+ 条，含真容器 + 真 HTTP + 服务桩 |
| AI 单测（SQLite，离线） | `cd kb-ai && python -m pytest` | 180+ 条 |
| 前端构建 | `cd kb-web && npm run build` | — |
| CI | push 即自动跑上面三件套 | `.github/workflows/ci.yml` |
| 真机验收（需双服务在场） | `tools/verify/` 下的 Python / 浏览器脚本 | 见 [tools/verify/README.md](tools/verify/README.md) |

**分工**：CI 管"改坏了就该红"的离线测试；真机脚本管"只有两台服务都在才有的行为"（上传→解析→回调→检索→引用）。

## 已知边界（刻意不做，不是遗漏）

- **秒传 `fastUpload` 恒 false**：复用已有向量需要 kb-ai 侧的"复制切片"动作，而跨库复用 MD5 是权限事故；
- **精排是余弦重排，不是 cross-encoder**：不引入 torch/onnx 级重依赖，扩展点 `kb-ai/app/retrieval.py::_rerank`；
- **后台解析任务在同一进程**：重启丢在途任务（文档会停在 PARSING），生产前需换持久队列；
- **`/actuator` 明细仅本机可看**：nginx 已按来源收口。

平台模型管理、旧个人配置退役和部署兜底规则见 [统一聊天模型说明](docs/security/platform-chat-model.md)。

## 更多文档

| 文档 | 内容 |
|-|-|
| [启动知识库平台.md](启动知识库平台.md) | 傻瓜式启动 / 关机 / 常见毛病 |
| [LESSONS.md](LESSONS.md) | **历史踩坑存档**（改代码前先搜一遍） |
| [kb-ai/README.md](kb-ai/README.md) | AI 服务契约、embedding 接入、检索与生成细节、缺口清单 |
| [kb-web/README.md](kb-web/README.md) | 前端路由、权限显示口径、构建产物 |
| [nginx/README.md](nginx/README.md) | 反代规则、actuator 隔离、改端口 |
| [tools/verify/README.md](tools/verify/README.md) | 每个验证脚本测什么、依赖什么、怎么收尾 |