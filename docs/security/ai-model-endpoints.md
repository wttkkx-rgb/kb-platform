# 平台模型 API 地址白名单

`/api/admin/ai-config` 的保存、测试连接以及聊天读取已保存凭据，统一使用
`AiEndpointPolicy` 校验地址。探测器在发送 HTTP 前再次执行校验，并保留禁止跟随重定向的行为。
仅平台管理员可以配置，且只能选择部署配置批准的完整模型根地址，不能借测试连接访问任意内网服务或云元数据接口。旧个人配置入口已退役。

默认地址与前端供应商预设一致：DeepSeek、OpenAI、DashScope、Moonshot、智谱、SiliconFlow；
另保留本地 Ollama 的 `http://127.0.0.1:11434/v1` 和 `http://localhost:11434/v1`。
本地地址指服务端所在主机，容器部署时应使用管理员配置的实际网关地址。

管理员通过 Spring 配置 `kb.ai.allowed-model-base-urls` 覆盖完整列表，例如：

```yaml
kb:
  ai:
    allowed-model-base-urls:
      - https://api.deepseek.com/v1
      - https://api.openai.com/v1
      - http://127.0.0.1:11434/v1
      - http://localhost:11434/v1
      - https://model-gateway.example:8443/llm/v1
```

该列表替换默认值；需要保留的供应商必须显式写入。也可通过 Spring 标准环境变量
`KB_AI_ALLOWEDMODELBASEURLS_0`、`KB_AI_ALLOWEDMODELBASEURLS_1` 等设置列表。配置更新后重启 Java 服务。
空列表拒绝所有平台模型地址，不影响无平台配置时的部署级系统模型配置。

匹配包含协议、主机、显式端口和完整路径；不使用域名后缀或路径前缀匹配。
仅允许去除首尾空白和尾斜杠；用户信息、查询串、片段、编码路径、点路径和反斜杠均拒绝。
例如批准 `/v1` 不会同时批准 `/admin`，批准 `:11434` 不会同时批准 `:8080`。
平台数据库行在实际使用时也重新验证，超出白名单的历史地址需由管理员更换或审核批准。

白名单中的域名、DNS、代理、网关路由及本地 Ollama 服务由管理员控制和信任；不要加入用户可控域名、
通用 HTTP 代理、可任意转发的网关或不可信 DNS 名称。此策略约束平台选择的模型地址，
不代替部署层的网络出站限制。Java 传递给 kb-ai 的已批准地址仍依赖 Python 内部接口鉴权；
系统级模型地址由管理员配置。

本地验证（无真实模型、无付费调用）：

```powershell
cd kb-java
mvn '-Dtest=AiEndpointPolicyTest,AiEndpointSsrfTest,PlatformAiConfigSsrfTest,PlatformAiConfigWebTest,UserAiConfigWebTest' test
```

前三类使用纯单测、Mockito 和本地 HTTP 桩；后两类使用 `kbdemo` 的 H2 内存库与随机本地 HTTP 桩，
所有夹具地址只在该测试上下文显式授权，不放宽生产策略。
