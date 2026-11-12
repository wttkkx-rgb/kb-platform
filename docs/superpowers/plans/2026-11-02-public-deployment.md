# Public Deployment Implementation Plan

> 本文件保留 2026-11-02 的部署设计。2026-11-12 按用户后续授权完成本机交付与部署包，每次逻辑修复提交并推送，当前验收范围见 deploy/verification.md。

**Goal:** 为已有企业知识库平台提供独立、可复现的后端部署包，为后续 Sites 网站连接真实 API 做准备。

**Architecture:** Compose 编排 MySQL、Java、Python 与 nginx。生产配置使用环境变量；Java/Python 共享 /var/lib/kb/storage，AI 的 SQLite 和分片临时文件分别持久化。默认回环监听，HTTPS 与服务器配置在实际部署时接入。

**Tech Stack:** Java 21 / Spring Boot 4.0.8、现有 Maven 配置、Python 3.11+、MySQL 8.4、nginx、Docker Compose。

## Global Constraints

- 保留用户已有改动；仅新增 deploy/、相关文档和 README 入口。
- 当前交付使用本机隔离数据和已有免费 Ollama 模型，Git 提交与推送遵循用户后续授权。
- 不升级业务依赖，不将 application-local.yml、.env、SQLite、原文件、日志放入镜像。
- 模型保持 provider=none 的明确未配置状态；文档解释配置真实模型后才能检索/生成对应能力。
- 没有 Docker 时必须明确容器和端到端验证缺失。

## Task 1: 容器与生产 profile

- [x] 新建 deploy/java/Dockerfile、deploy/ai/Dockerfile、deploy/application-prod.yml 和选择性构建上下文忽略文件。
- [x] Java 多阶段构建仅打包所需源码与公共配置；运行 Java 21，安装健康检查所需工具。
- [x] Python 运行单进程 uvicorn，使用现有 requirements；共享文件卷只读、SQLite 独立可写。
- [x] 核对全部配置字段对应真实代码，生产 profile 禁止回退开发密钥。

## Task 2: Compose 与环境初始化

- [x] 新建 deploy/compose.yml、deploy/nginx.conf、deploy/.env.example、deploy/init_env.py 及其隔离测试。
- [x] 测试先覆盖：创建随机密钥、AES256 Base64、拒绝覆盖现有文件、不向输出泄露密钥；确认失败后实现初始化。
- [x] MySQL 使用非 root 业务账号；服务依赖健康探针；只向宿主回环发布 nginx 入口。
- [x] 不执行生产数据库、模型、文件的迁移或清理。

## Task 3: 文档、验证与审查

- [x] 新建 deploy/README.md 并为根 README 添加入口；列出初次启动、种子账号改密、模型接入、备份/恢复、HTTPS 和 Sites 对接步骤。
- [x] 运行初始化测试、Compose 配置校验、Java 打包、已有 Markdown 测试及 Vue 构建；逐项记录实际结果。
- [x] 审查新增文件并修复本次缺陷；明确没有服务器，因此没有公网部署链接。
