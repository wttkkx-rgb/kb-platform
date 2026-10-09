# 企业智能知识库 Agent 平台

面向企业的智能知识库系统：支持文档上传、切分、向量化、语义检索，以及基于检索结果的问答与内容生成。

## 架构

采用**双服务**设计，把「业务」与「AI 计算」彻底分开：

| 服务 | 目录 | 技术栈 | 职责 |
|---|---|---|---|
| 业务服务 | `kb-java/` | Spring Boot 4.0.x + MyBatis-Plus + MySQL | 用户、部门、知识库、文档元数据、授权关系、接口鉴权 |
| AI 服务 | `kb-ai/`（规划中） | FastAPI + LangGraph | 文档切分、向量化、向量检索、大模型调用与生成 |

**为什么拆开**：AI 侧的依赖（LangChain/LangGraph、向量库 SDK、模型客户端）迭代快、体积大、内存占用高，
塞进 Spring 进程会让发布节奏互相牵制。Java 侧只持有文档**元数据**，不持有 Embedding 模型。

```
浏览器 / 前端
     │
     ▼
 kb-java（业务 & 权限）─── 只存元数据、只做鉴权与编排
     │  HTTP（内部调用，带服务间凭据）
     ▼
 kb-ai（AI 计算）────── 切分 / 向量化 / 检索 / 生成
     │
     ▼
 向量库 + 大模型服务
```

## 目录结构

```
kb-platform/
├── kb-java/                     Java 业务服务
│   ├── pom.xml
│   ├── run-dev.cmd              本机开发启动脚本
│   └── src/
│       ├── main/java/com/itwangkai/kb/
│       │   ├── KbApplication.java
│       │   ├── common/          通用设施（与具体业务无关）
│       │   │   ├── result/      Result / PageResult / ResultCode
│       │   │   ├── exception/   BizException / GlobalExceptionHandler
│       │   │   ├── enums/       DocStatus 等
│       │   │   ├── trace/       TraceId / TraceIdFilter（请求链路标识）
│       │   │   └── config/      MybatisPlusConfig 等 @Configuration
│       │   └── modules/         按业务域纵向切分
│       │       └── health/      健康自检接口（业务模块建起来后可删）
│       ├── main/resources/
│       │   ├── application.yml                 公共配置（profile 列表、端口、日志模式）
│       │   ├── application-dev.yml             开发共享配置（连接池 / MyBatis-Plus / 日志级别，无凭据）
│       │   └── application-local.yml.example   本机私有配置的模板（真实文件不进仓库）
│       └── test/                        测试（持久层冒烟 + 分页 + 异常链路）
└── kb-ai/                        AI 服务（规划中）
```

**分层约定**：`modules/<业务域>/` 内部再按 `controller → service → mapper → entity/dto` 分层，
不跨域直接访问别人的 mapper。

## 环境要求

| 组件 | 版本 |
|---|---|
| JDK | 25（编译目标 21，LTS） |
| Maven | 3.9+ |
| MySQL | 8.0+ |

数据库：`kb_platform`（字符集 `utf8mb4`，排序规则 `utf8mb4_0900_ai_ci`）

## 快速开始（kb-java）

```bash
cd kb-java

# 1. 建库（首次）
mysql -uroot -p --default-character-set=utf8mb4 \
  -e "CREATE DATABASE IF NOT EXISTS kb_platform DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"

# 2. 生成本机私有配置（含数据库账号密码，不会进仓库）
cp src/main/resources/application-local.yml.example src/main/resources/application-local.yml
# 然后编辑 application-local.yml，把 username / password 改成你自己的

# 3. 构建并运行
mvn clean package
java -jar target/kb-java-0.0.1-SNAPSHOT.jar
```

Windows 上如果 `mvn` 在 Git Bash 里报 `plexus-classworlds` 找不到，请改用 `mvn.cmd`。

### 配置文件的划分

| 文件 | 是否提交 | 放什么 |
|---|---|---|
| `application.yml` | 是 | 公共设置、激活的 profile 列表、端口 |
| `application-dev.yml` | 是 | 开发环境共享配置（连接池调参、MyBatis-Plus、日志级别） |
| `application-local.yml` | **否** | **本机私有**：数据库账号密码 |
| `application-local.yml.example` | 是 | 上面那个的模板，占位符，无真实凭据 |
| `application-prod.yml` | 是 | 生产环境（将来加） |

`spring.profiles.active` 为 `dev,local`，加载顺序：公共 → dev → local（后者覆盖前者）。
缺少 `application-local.yml` 时会因找不到数据源而启动失败 —— 这是有意为之，
比"悄悄连上错误的库"安全。

### 验证启动成功

```bash
# 业务自检接口
curl --noproxy '*' http://127.0.0.1:8081/api/health

# 容器与数据库健康状态
curl --noproxy '*' http://127.0.0.1:8081/actuator/health
```

`/actuator/health` 必须返回 **200** 且 `status` 为 `UP`、`components.db.status` 为 `UP`。
**只看到「启动成功 + 端口能连」不算通过** —— 连接池是懒加载的，数据库配错也不会阻止应用启动。

## 已知环境注意事项

- `spring-boot-starter-web` 在 Spring Boot 4 中**已改名**为 `spring-boot-starter-webmvc`，不要照抄 Boot 3 的依赖。
- MyBatis-Plus 在 Boot 4 下必须使用专用 starter：`mybatis-plus-spring-boot4-starter`。
- JDBC URL 的 `characterEncoding` 参数要写 Java 字符集名 `UTF-8`，**不能**写 `utf8mb4`（会抛
  `UnsupportedEncodingException`，且因为连接池懒加载，启动日志看不出异常）。
- 本服务默认端口 `8081`。
